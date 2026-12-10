// SPDX-License-Identifier: MIT
import CoreMotion
import Foundation
import Network
import Observation
import PhoneDSHADB
import UIKit

/// Thread-safe state shared between the 100 Hz CoreMotion callback queue and the MainActor UI.
final class TVMotionWireState: @unchecked Sendable {
    private let lock = NSLock()
    private var udpConn: NWConnection?
    private var dsuPacketNo: UInt32 = 0
    private var dsuGamepad = TVMotionProtocol.DsuGamepadState()
    private var sampleCountInWindow: Int = 0
    private var latestSample: TVMotionProtocol.Sample = TVMotionProtocol.Sample(
        axG: 0, ayG: 0, azG: 1, gxDPS: 0, gyDPS: 0, gzDPS: 0, timestampMs: 0
    )
    private var peakGyroInWindow: Double = 0
    private var lastSwingHapticUptime: TimeInterval = 0

    func setUDPConnection(_ conn: NWConnection?) {
        lock.lock()
        let previous = udpConn
        udpConn = conn
        lock.unlock()
        previous?.cancel()
    }

    func sendUDP(_ data: Data) {
        lock.lock()
        let conn = udpConn
        lock.unlock()
        conn?.send(content: data, completion: .idempotent)
    }

    func sendFinalAndCancelUDP(_ data: Data) {
        lock.lock()
        let conn = udpConn
        udpConn = nil
        lock.unlock()
        conn?.send(content: data, completion: .contentProcessed { _ in
            conn?.cancel()
        })
    }

    func cancelUDP() {
        lock.lock()
        let conn = udpConn
        udpConn = nil
        lock.unlock()
        conn?.cancel()
    }

    func nextDsuPacketNumber() -> UInt32 {
        lock.lock()
        defer { lock.unlock() }
        let current = dsuPacketNo
        dsuPacketNo &+= 1
        return current
    }

    func currentDsuState() -> (gamepad: TVMotionProtocol.DsuGamepadState, sample: TVMotionProtocol.Sample) {
        lock.lock()
        defer { lock.unlock() }
        return (dsuGamepad, latestSample)
    }

    func setSlot(_ slot: UInt8) {
        lock.lock()
        defer { lock.unlock() }
        dsuGamepad.slot = min(slot, 3)
    }

    func setDsuButton(_ button: TVMotionProtocol.DsuButton, pressed: Bool) -> (gamepad: TVMotionProtocol.DsuGamepadState, sample: TVMotionProtocol.Sample) {
        lock.lock()
        defer { lock.unlock() }
        dsuGamepad.setButton(button, pressed: pressed)
        return (dsuGamepad, latestSample)
    }

    func releaseAllButtons() -> (gamepad: TVMotionProtocol.DsuGamepadState, sample: TVMotionProtocol.Sample) {
        lock.lock()
        defer { lock.unlock() }
        dsuGamepad.releaseAll()
        return (dsuGamepad, latestSample)
    }

    func recordSample(_ sample: TVMotionProtocol.Sample, nowUptime: TimeInterval) -> (hitSwing: Bool, gamepad: TVMotionProtocol.DsuGamepadState) {
        lock.lock()
        defer { lock.unlock() }
        sampleCountInWindow += 1
        latestSample = sample
        let mag = sample.gyroMagnitudeDPS
        if mag > peakGyroInWindow {
            peakGyroInWindow = mag
        }
        let hit: Bool
        if mag >= TVMotionProtocol.swingJoinThresholdDPS, nowUptime - lastSwingHapticUptime >= 0.45 {
            lastSwingHapticUptime = nowUptime
            hit = true
        } else {
            hit = false
        }
        return (hit, dsuGamepad)
    }

    func drainMetrics() -> (count: Int, latest: TVMotionProtocol.Sample, peakGyro: Double) {
        lock.lock()
        defer { lock.unlock() }
        let snapshot = (sampleCountInWindow, latestSample, peakGyroInWindow)
        sampleCountInWindow = 0
        peakGyroInWindow = 0
        return snapshot
    }

    func reset(slot: UInt8) {
        lock.lock()
        defer { lock.unlock() }
        dsuPacketNo = 0
        dsuGamepad = TVMotionProtocol.DsuGamepadState(slot: min(slot, 3), connected: true)
        sampleCountInWindow = 0
        peakGyroInWindow = 0
    }
}

/// 100 Hz Cemuhook DSU v1001 (UDP 26760) PlayOnTV motion & W3C gamepad sender.
@MainActor
@Observable
final class TVMotionControllerModel {
    private static let uuidKey = "pdsh.tv.motion.deviceUUID"
    private static let nameKey = "pdsh.tv.motion.deviceName"

    var tvHost: String
    var deviceName: String {
        didSet {
            UserDefaults.standard.set(deviceName, forKey: Self.nameKey)
        }
    }
    let deviceUUID: UUID

    private(set) var isStreaming = false
    private(set) var wsConnected = false
    private(set) var assignedRole: TVMotionProtocol.AssignedRole?
    private(set) var roleLabel: String = NativeText("未连接", "Disconnected")
    private(set) var slot: UInt8 = 0
    private(set) var dsuGamepad = TVMotionProtocol.DsuGamepadState()
    private(set) var currentHz: Int = 0
    private(set) var latestAccel: (Double, Double, Double) = (0, 1, 0)
    private(set) var latestGyroDPS: Double = 0
    private(set) var recentPeakGyroDPS: Double = 0
    private(set) var swingFlashActive = false
    private(set) var primaryPressed = false
    private(set) var secondaryPressed = false
    private(set) var statusNote: String = ""
    private(set) var errorText: String = ""

    @ObservationIgnored private let motionManager = CMMotionManager()
    @ObservationIgnored private let motionQueue: OperationQueue = {
        let q = OperationQueue()
        q.name = "com.phonedsh.tv.motion"
        q.qualityOfService = .userInteractive
        q.maxConcurrentOperationCount = 1
        return q
    }()
    @ObservationIgnored private let udpQueue = DispatchQueue(label: "com.phonedsh.tv.motion.udp", qos: .userInteractive)
    @ObservationIgnored private let wire = TVMotionWireState()

    @ObservationIgnored private var activeUDPPort: UInt16 = TVMotionProtocol.dsuDefaultPort
    @ObservationIgnored private var lastDsuAckUptime: TimeInterval = 0
    @ObservationIgnored private var metricsTask: Task<Void, Never>?
    @ObservationIgnored private var swingFlashTask: Task<Void, Never>?
    @ObservationIgnored private let impactLight = UIImpactFeedbackGenerator(style: .light)
    @ObservationIgnored private let impactMedium = UIImpactFeedbackGenerator(style: .medium)

    init(initialHost: String? = nil) {
        if let saved = UserDefaults.standard.string(forKey: Self.uuidKey),
           let parsed = UUID(uuidString: saved) {
            self.deviceUUID = parsed
        } else {
            let fresh = UUID()
            UserDefaults.standard.set(fresh.uuidString.uppercased(), forKey: Self.uuidKey)
            self.deviceUUID = fresh
        }

        let savedName = UserDefaults.standard.string(forKey: Self.nameKey)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !savedName.isEmpty {
            self.deviceName = savedName
        } else {
            let fallback = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
            self.deviceName = fallback.isEmpty ? "iPhone-1P" : fallback
        }

        let explicit = initialHost?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !explicit.isEmpty {
            self.tvHost = explicit
        } else {
            let adb = ADBSettings.shared.load()
            if !adb.host.isEmpty {
                self.tvHost = adb.host
            } else if let last = TVDeviceDirectory.shared.lastEndpoint() {
                self.tvHost = last.host
            } else {
                self.tvHost = ""
            }
        }
    }

    var normalizedHost: String {
        let raw = tvHost.trimmingCharacters(in: .whitespacesAndNewlines)
        if let colon = raw.lastIndex(of: ":"), !raw.contains("]") {
            return String(raw[..<colon])
        }
        return raw
    }

    func updateSlot(_ nextSlot: UInt8) {
        let clamped = min(nextSlot, 3)
        slot = clamped
        dsuGamepad.slot = clamped
        wire.setSlot(clamped)
        if isStreaming {
            if wsConnected {
                roleLabel = NativeText("\(Int(clamped) + 1)P在线", "P\(Int(clamped) + 1) Online")
            }
            let snap = wire.currentDsuState()
            let pktNo = wire.nextDsuPacketNumber()
            let tsUs = UInt64(max(0, ProcessInfo.processInfo.systemUptime * 1_000_000.0))
            let packet = TVMotionProtocol.packDsuDataPacket(
                serverId: TVMotionProtocol.dsuServerId(from: deviceUUID),
                packetNumber: pktNo,
                mac6Bytes: TVMotionProtocol.dsuMacBytes(from: deviceUUID),
                gamepad: snap.gamepad,
                sample: snap.sample,
                timestampUs: tsUs
            )
            wire.sendUDP(packet)
        }
    }

    func start() {
        let host = normalizedHost
        guard !host.isEmpty else {
            errorText = NativeText("请先填写电视局域网 IP 地址", "Enter the TV LAN IP address first")
            return
        }
        guard motionManager.isDeviceMotionAvailable else {
            errorText = NativeText("当前设备不支持 6 轴体感传感器（需真机运行）", "6-axis motion sensor unavailable on this device")
            return
        }

        let targetSlot = min(slot, 3)
        stop()
        errorText = ""
        slot = targetSlot
        dsuGamepad = TVMotionProtocol.DsuGamepadState(slot: targetSlot, connected: true)
        wsConnected = false
        assignedRole = nil
        lastDsuAckUptime = 0
        statusNote = NativeText("等待电视响应…", "Waiting for TV…")
        roleLabel = NativeText("连接中…", "Connecting…")
        isStreaming = true
        activeUDPPort = TVMotionProtocol.dsuDefaultPort
        wire.reset(slot: targetSlot)
        UIApplication.shared.isIdleTimerDisabled = true
        impactLight.prepare()
        impactMedium.prepare()

        #if DEBUG
        ADBTelemetry.record("tv_motion.dsu_start", fields: [
            "host": host,
            "dsu_port": Int(activeUDPPort),
            "slot": Int(targetSlot),
            "device_id": deviceUUID.uuidString.uppercased(),
            "name": deviceName,
        ])
        #endif

        openUDP(host: host, port: activeUDPPort)
        startMotionUpdates()
        startMetricsTimer()
    }

    func stop() {
        let wasStreaming = isStreaming
        motionManager.stopDeviceMotionUpdates()
        if wasStreaming {
            var released = dsuGamepad
            released.releaseAll()
            released.connected = false
            let snap = wire.currentDsuState()
            let pktNo = wire.nextDsuPacketNumber()
            let tsUs = UInt64(max(0, ProcessInfo.processInfo.systemUptime * 1_000_000.0))
            let finalPkt = TVMotionProtocol.packDsuDataPacket(
                serverId: TVMotionProtocol.dsuServerId(from: deviceUUID),
                packetNumber: pktNo,
                mac6Bytes: TVMotionProtocol.dsuMacBytes(from: deviceUUID),
                gamepad: released,
                sample: snap.sample,
                timestampUs: tsUs
            )
            wire.sendFinalAndCancelUDP(finalPkt)
        } else {
            wire.cancelUDP()
        }

        isStreaming = false
        wsConnected = false
        assignedRole = nil
        lastDsuAckUptime = 0
        roleLabel = NativeText("未连接", "Disconnected")
        currentHz = 0
        primaryPressed = false
        secondaryPressed = false
        dsuGamepad.releaseAll()
        statusNote = ""

        metricsTask?.cancel(); metricsTask = nil
        swingFlashTask?.cancel(); swingFlashTask = nil
        UIApplication.shared.isIdleTimerDisabled = false

        if wasStreaming {
            #if DEBUG
            ADBTelemetry.record("tv_motion.stop", fields: [
                "device_id": deviceUUID.uuidString.uppercased(),
            ])
            #endif
        }
    }

    func setButton(_ button: TVMotionProtocol.Button, pressed: Bool) {
        let dsuBtn: TVMotionProtocol.DsuButton = (button == .primary) ? .a : .b
        setDsuButton(dsuBtn, pressed: pressed)
    }

    func setDsuButton(_ button: TVMotionProtocol.DsuButton, pressed: Bool) {
        if dsuGamepad.isPressed(button) == pressed { return }
        dsuGamepad.setButton(button, pressed: pressed)
        primaryPressed = dsuGamepad.isPressed(.a)
        secondaryPressed = dsuGamepad.isPressed(.b)
        if pressed {
            impactMedium.impactOccurred()
        }
        let state = wire.setDsuButton(button, pressed: pressed)
        guard isStreaming else { return }

        let pktNo = wire.nextDsuPacketNumber()
        let tsUs = UInt64(max(0, ProcessInfo.processInfo.systemUptime * 1_000_000.0))
        let packet = TVMotionProtocol.packDsuDataPacket(
            serverId: TVMotionProtocol.dsuServerId(from: deviceUUID),
            packetNumber: pktNo,
            mac6Bytes: TVMotionProtocol.dsuMacBytes(from: deviceUUID),
            gamepad: state.gamepad,
            sample: state.sample,
            timestampUs: tsUs
        )
        wire.sendUDP(packet)
    }

    func releaseAllButtons() {
        dsuGamepad.releaseAll()
        primaryPressed = false
        secondaryPressed = false
        let state = wire.releaseAllButtons()
        guard isStreaming else { return }
        let pktNo = wire.nextDsuPacketNumber()
        let tsUs = UInt64(max(0, ProcessInfo.processInfo.systemUptime * 1_000_000.0))
        let packet = TVMotionProtocol.packDsuDataPacket(
            serverId: TVMotionProtocol.dsuServerId(from: deviceUUID),
            packetNumber: pktNo,
            mac6Bytes: TVMotionProtocol.dsuMacBytes(from: deviceUUID),
            gamepad: state.gamepad,
            sample: state.sample,
            timestampUs: tsUs
        )
        wire.sendUDP(packet)
    }

    // MARK: - Transport

    private func openUDP(host: String, port: UInt16) {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            wire.cancelUDP()
            return
        }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: .udp)
        wire.setUDPConnection(conn)
        conn.start(queue: udpQueue)
        receiveDsuAckLoop(on: conn)
    }

    private func receiveDsuAckLoop(on conn: NWConnection) {
        conn.receiveMessage { [weak self] content, _, _, error in
            if let data = content, !data.isEmpty,
               let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               (json["type"] as? String) == "dsu_ack" {
                let rawSlot = (json["slot"] as? Int) ?? 0
                let ackSlot = max(0, min(3, rawSlot))
                let now = ProcessInfo.processInfo.systemUptime
                Task { @MainActor [weak self] in
                    guard let self, self.isStreaming else { return }
                    self.lastDsuAckUptime = now
                    self.wsConnected = true
                    self.assignedRole = .racket
                    self.statusNote = ""
                    self.roleLabel = NativeText("\(ackSlot + 1)P在线", "P\(ackSlot + 1) Online")
                }
            }
            if error == nil {
                self?.receiveDsuAckLoop(on: conn)
            }
        }
    }

    // MARK: - 100 Hz CoreMotion + Metrics

    private func startMotionUpdates() {
        motionManager.deviceMotionUpdateInterval = 1.0 / Double(TVMotionProtocol.defaultSampleRateHz)
        let serverId = TVMotionProtocol.dsuServerId(from: deviceUUID)
        let macBytes = TVMotionProtocol.dsuMacBytes(from: deviceUUID)
        let wire = self.wire
        motionManager.startDeviceMotionUpdates(to: motionQueue) { [weak self] data, _ in
            guard let m = data else { return }
            let sample = TVMotionProtocol.Sample.fromCoreMotion(
                gravityX: m.gravity.x, gravityY: m.gravity.y, gravityZ: m.gravity.z,
                userAccelX: m.userAcceleration.x, userAccelY: m.userAcceleration.y, userAccelZ: m.userAcceleration.z,
                rotationRateXRadS: m.rotationRate.x, rotationRateYRadS: m.rotationRate.y, rotationRateZRadS: m.rotationRate.z,
                timestampSeconds: m.timestamp
            )
            let recorded = wire.recordSample(sample, nowUptime: ProcessInfo.processInfo.systemUptime)
            let pktNo = wire.nextDsuPacketNumber()
            let tsUs = UInt64(max(0, m.timestamp * 1_000_000.0))
            let frame = TVMotionProtocol.packDsuDataPacket(
                serverId: serverId,
                packetNumber: pktNo,
                mac6Bytes: macBytes,
                gamepad: recorded.gamepad,
                sample: sample,
                timestampUs: tsUs
            )
            wire.sendUDP(frame)

            if recorded.hitSwing {
                Task { @MainActor [weak self] in
                    self?.triggerSwingFeedback()
                }
            }
        }
    }

    private func triggerSwingFeedback() {
        impactLight.impactOccurred()
        swingFlashActive = true
        swingFlashTask?.cancel()
        swingFlashTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(350))
            self?.swingFlashActive = false
        }
    }

    private func startMetricsTimer() {
        metricsTask?.cancel()
        metricsTask = Task { @MainActor [weak self] in
            // Poll at 4 Hz so tilt/Hz UI stays smooth with negligible overhead.
            var sampleBuckets: [Int] = []
            while let self, self.isStreaming, !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(250))
                let drained = self.wire.drainMetrics()
                sampleBuckets.append(drained.count)
                if sampleBuckets.count > 4 { sampleBuckets.removeFirst() }
                self.currentHz = sampleBuckets.reduce(0, +)
                let s = drained.latest
                self.latestAccel = (s.axG, s.ayG, s.azG)
                self.latestGyroDPS = s.gyroMagnitudeDPS
                self.recentPeakGyroDPS = max(drained.peakGyro, self.recentPeakGyroDPS * 0.65)
                if self.wsConnected && self.lastDsuAckUptime > 0 {
                    let silence = ProcessInfo.processInfo.systemUptime - self.lastDsuAckUptime
                    if silence > 3.5 {
                        self.wsConnected = false
                        self.assignedRole = nil
                        self.statusNote = NativeText("等待电视响应…", "Waiting for TV…")
                        self.roleLabel = NativeText("等待电视响应…", "Waiting for TV…")
                    }
                }
            }
        }
    }
}
