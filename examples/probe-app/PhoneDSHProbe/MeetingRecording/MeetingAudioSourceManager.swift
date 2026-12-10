// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Universal meeting audio source discovery & capture:
// - System OS inputs (iPhone built-in mic, Bluetooth HFP/AirPods/headset, USB-C/wired mic)
//   strictly mediated through PhoneAudioSessionLease (P08).
// - open-device-audio-v1 LAN HTTPS stream (`GET /audio/stream` with SPKI pin verification).
// - open-device-audio-v1 Omi BLE Audio GATT (`19B10000-...`).

import AVFoundation
import Foundation
import PhoneDSH
import PhoneDSHBLE
import PhoneDSHLAN
import ProbeKit

// MARK: - Fail-Closed TLS URLSessionDelegate for open-device-audio-v1 LAN streams

/// Fail-closed `URLSessionTaskDelegate` for LAN `GET /audio/stream` (`lan-mcp.md`):
/// enforces OS-trust TLS 1.2+ server trust matching the canonical LAN endpoint host `H`
/// (no self-signed bypass, no partial pin path) and refuses all HTTP redirects so Bearer
/// credentials are never forwarded across origins.
final class PinnedLANAudioSessionDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    struct Diagnostic: RawRepresentable, Equatable, Sendable {
        let rawValue: String
    }

    private let expectedEndpoint: LANEndpoint?
    private let lock = NSLock()
    private var _lastDiagnostic: Diagnostic?

    var lastDiagnostic: Diagnostic? {
        lock.lock()
        defer { lock.unlock() }
        return _lastDiagnostic
    }

    init(expectedEndpoint: LANEndpoint?) {
        self.expectedEndpoint = expectedEndpoint
        super.init()
    }

    static func makeSessionConfiguration(requestTimeout: TimeInterval,
                                         resourceTimeout: TimeInterval) -> URLSessionConfiguration {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = requestTimeout
        cfg.timeoutIntervalForResource = resourceTimeout
        cfg.tlsMinimumSupportedProtocolVersion = .TLSv12
        cfg.httpShouldSetCookies = false
        cfg.urlCache = nil
        return cfg
    }

    func urlSession(_ session: URLSession,
                    task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession,
                    task: URLSessionTask,
                    didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            completionHandler(.performDefaultHandling, nil)
            return
        }
        guard let expected = expectedEndpoint,
              challenge.protectionSpace.host.caseInsensitiveCompare(expected.host) == .orderedSame,
              challenge.protectionSpace.port == expected.port,
              let trust = challenge.protectionSpace.serverTrust else {
            setDiagnostic("tls_name_mismatch")
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        let policy = SecPolicyCreateSSL(true, expected.host as CFString)
        SecTrustSetPolicies(trust, policy)
        var cfError: CFError?
        if SecTrustEvaluateWithError(trust, &cfError) {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            setDiagnostic("tls_trust_failed")
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    private func setDiagnostic(_ code: String) {
        lock.lock()
        _lastDiagnostic = Diagnostic(rawValue: code)
        lock.unlock()
    }
}

// MARK: - System Microphone & Bluetooth/USB Route Capture (P08 Lease-Compliant)

/// Captures 16 kHz mono audio from any iOS-routed microphone (built-in iPhone mic,
/// AirPods / Bluetooth HFP mic, wired/USB-C mic), encoding 20 ms Opus packets + PCM16 LE
/// for the unified meeting recorder and live caption stream.
///
/// Strictly obeys `spec/platform/ios-audio-session.md` (P08):
/// never calls `AVAudioSession.setCategory` or `setActive` directly; acquires and
/// releases microphone ownership exclusively through `PhoneAudioSessionLease`.
@MainActor
final class SystemMicrophoneCapture {
    private var microphoneToken: PhoneAudioSessionLease.MicrophoneToken?
    private var engine: AVAudioEngine?
    private var opusEncoder: MeetingRealtimeOpusEncoder?
    private var preferredPortUID: String?
    private var isPausedFlag = false
    private var isActiveFlag = false
    private var startGeneration: UInt64 = 0
    private var routeObserver: NSObjectProtocol?
    private var interruptionObserver: NSObjectProtocol?

    private var onAudio: ((OpenDeviceLANAudioStreamClient.AudioDelivery) -> Void)?
    private var onRouteChanged: (() -> Void)?
    private var onInterruption: ((Bool) -> Void)?

    var isCapturing: Bool { isActiveFlag }

    /// Enumerates all iOS-visible microphone inputs (built-in, Bluetooth HFP/AirPods, USB-C/wired).
    static func enumerateSystemSources() -> [MeetingAudioSourceDescriptor] {
        let session = AVAudioSession.sharedInstance()
        var sources: [MeetingAudioSourceDescriptor] = []
        let inputs = session.availableInputs ?? []

        if inputs.isEmpty {
            // Even before `.playAndRecord` is first activated, iPhone always has its built-in mic.
            sources.append(MeetingAudioSourceDescriptor(
                id: "system:builtin-default",
                kind: .systemBuiltIn,
                name: "手机内置麦克风",
                detail: "本机默认麦克风",
                portUID: nil,
                isAvailable: true
            ))
            return sources
        }

        // Put Bluetooth / external mics ahead of built-in or alongside with clear labels.
        var seenIDs: Set<String> = []
        for port in inputs {
            let kind: MeetingAudioSourceKind
            let detail: String
            switch port.portType {
            case .builtInMic:
                kind = .systemBuiltIn
                detail = "本机内置麦克风"
            case .bluetoothHFP, .bluetoothLE:
                kind = .systemBluetooth
                detail = "蓝牙麦克风（系统路由）"
            case .headsetMic, .usbAudio, .lineIn, .carAudio:
                kind = .systemWiredOrUSB
                detail = "外接有线 / USB 麦克风"
            default:
                kind = .systemWiredOrUSB
                detail = port.portType.rawValue
            }
            let id = "system:\(port.uid)"
            guard seenIDs.insert(id).inserted else { continue }
            let displayName = (kind == .systemBuiltIn) ? "手机内置麦克风" : port.portName
            sources.append(MeetingAudioSourceDescriptor(
                id: id,
                kind: kind,
                name: displayName,
                detail: detail,
                portUID: port.uid,
                isAvailable: true
            ))
        }

        // Ensure built-in mic is always present as a selectable fallback.
        if !sources.contains(where: { $0.kind == .systemBuiltIn }) {
            sources.append(MeetingAudioSourceDescriptor(
                id: "system:builtin-default",
                kind: .systemBuiltIn,
                name: "手机内置麦克风",
                detail: "本机内置麦克风",
                portUID: nil,
                isAvailable: true
            ))
        }
        return sources
    }

    func start(preferredPortUID: String?,
               onAudio: @escaping (OpenDeviceLANAudioStreamClient.AudioDelivery) -> Void,
               onRouteChanged: @escaping () -> Void = {},
               onInterruption: @escaping (Bool) -> Void = { _ in }) async throws {
        stop()
        startGeneration &+= 1
        let generation = startGeneration

        let granted = await withCheckedContinuation { continuation in
            AVAudioSession.sharedInstance().requestRecordPermission { ok in
                continuation.resume(returning: ok)
            }
        }
        guard generation == startGeneration, !Task.isCancelled else {
            throw CancellationError()
        }
        guard granted else {
            throw NSError(
                domain: "SystemMicrophoneCapture",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "请在系统设置中允许 phoneDSH 使用麦克风。"]
            )
        }

        guard let encoder = MeetingRealtimeOpusEncoder(bitRate: 32_000) else {
            throw OpenDeviceAudioError.encoderUnavailable
        }

        let token = try PhoneAudioSessionLease.acquireMicrophoneUser()
        self.microphoneToken = token
        self.opusEncoder = encoder
        self.preferredPortUID = preferredPortUID
        self.onAudio = onAudio
        self.onRouteChanged = onRouteChanged
        self.onInterruption = onInterruption
        self.isPausedFlag = false

        applyPreferredInput(uid: preferredPortUID)
        do {
            try startAudioEngine()
        } catch {
            stop()
            throw error
        }

        isActiveFlag = true
        installObservers()
    }

    func setPaused(_ paused: Bool) {
        isPausedFlag = paused
    }

    func stop() {
        startGeneration &+= 1
        isActiveFlag = false
        isPausedFlag = false
        removeObservers()
        if let engine {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
        }
        engine = nil
        opusEncoder = nil
        onAudio = nil
        onRouteChanged = nil
        onInterruption = nil
        if let token = microphoneToken {
            microphoneToken = nil
            PhoneAudioSessionLease.releaseMicrophoneUser(token)
        }
    }

    private func applyPreferredInput(uid: String?) {
        let session = AVAudioSession.sharedInstance()
        guard let uid, !uid.isEmpty,
              let match = session.availableInputs?.first(where: { $0.uid == uid }) else {
            try? session.setPreferredInput(nil)
            return
        }
        try? session.setPreferredInput(match)
    }

    private func startAudioEngine() throws {
        if let existing = engine {
            existing.inputNode.removeTap(onBus: 0)
            existing.stop()
        }
        let eng = AVAudioEngine()
        let input = eng.inputNode
        let hwFormat = input.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0, hwFormat.channelCount > 0 else {
            throw NSError(
                domain: "SystemMicrophoneCapture",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "当前音频输入通道不可用，请检查麦克风连接。"]
            )
        }

        guard let targetFormat = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: 16_000,
            channels: 1,
            interleaved: false
        ), let resampler = AVAudioConverter(from: hwFormat, to: targetFormat) else {
            throw OpenDeviceAudioError.encoderUnavailable
        }

        let encoder = self.opusEncoder
        let delivery = self.onAudio
        let lock = NSLock()

        input.installTap(onBus: 0, bufferSize: 1_024, format: hwFormat) { [weak self] buffer, _ in
            guard let self else { return }
            let sampleRatio = 16_000.0 / hwFormat.sampleRate
            let outCapacity = max(320, AVAudioFrameCount(ceil(Double(buffer.frameLength) * sampleRatio)) + 64)
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: outCapacity) else { return }

            var fed = false
            var convErr: NSError?
            _ = resampler.convert(to: outBuf, error: &convErr) { _, status in
                if fed {
                    status.pointee = .noDataNow
                    return nil
                }
                fed = true
                status.pointee = .haveData
                return buffer
            }
            guard convErr == nil,
                  outBuf.frameLength > 0,
                  let ch = outBuf.floatChannelData?[0] else {
                return
            }

            let samples = Array(UnsafeBufferPointer(start: ch, count: Int(outBuf.frameLength)))
            let pcm16 = MeetingPCMConverter.floatToPCM16LE(samples)
            lock.lock()
            let packets = encoder?.encode(samples: samples) ?? []
            lock.unlock()

            Task { @MainActor [weak self] in
                guard let self, self.isActiveFlag, !self.isPausedFlag else { return }
                if !packets.isEmpty || !pcm16.isEmpty {
                    delivery?(OpenDeviceLANAudioStreamClient.AudioDelivery(opusPackets: packets, pcm16LE: pcm16))
                }
            }
        }

        eng.prepare()
        try eng.start()
        self.engine = eng
    }

    private func installObservers() {
        removeObservers()
        let nc = NotificationCenter.default
        routeObserver = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, self.isActiveFlag else { return }
                self.onRouteChanged?()
                // Hardware input format may change (e.g. 48 kHz built-in <-> 16 kHz BT HFP);
                // cleanly rebuild the tap so capture continues seamlessly.
                try? self.startAudioEngine()
            }
        }
        interruptionObserver = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] note in
            let rawType = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
            Task { @MainActor [weak self] in
                guard let self, self.isActiveFlag else { return }
                if rawType == AVAudioSession.InterruptionType.began.rawValue {
                    self.isPausedFlag = true
                    self.onInterruption?(true)
                } else if rawType == AVAudioSession.InterruptionType.ended.rawValue {
                    self.isPausedFlag = false
                    try? self.startAudioEngine()
                    self.onInterruption?(false)
                }
            }
        }
    }

    private func removeObservers() {
        let nc = NotificationCenter.default
        if let routeObserver { nc.removeObserver(routeObserver) }
        if let interruptionObserver { nc.removeObserver(interruptionObserver) }
        routeObserver = nil
        interruptionObserver = nil
    }
}

// MARK: - Enrolled open-device-audio-v1 LAN Source Discovery

enum OpenDeviceLANAudioEnumerator {
    /// Lists authorized LAN MCP devices (`https://{host}[:port]/mcp`) from `PhoneMCPAccessSettings`
    /// that can expose `GET /audio/stream`.
    static func enumerateEnrolledLANSources() -> [MeetingAudioSourceDescriptor] {
        guard let mcpSnapshot = try? PhoneMCPAccessSettings.shared.load(),
              !mcpSnapshot.grants.isEmpty else {
            return []
        }

        var result: [MeetingAudioSourceDescriptor] = []
        for grant in mcpSnapshot.grants {
            guard let endpoint = LANGrantTrigger.endpoint(forURL: grant.url),
                  let mcpURL = URL(string: grant.url),
                  let streamURL = OpenDeviceLANAudioStreamClient.audioStreamURL(fromMCPURL: mcpURL) else {
                continue
            }
            var bearerToken: String?
            if let secrets = PhoneMCPAccessSettings.shared.secretValues(for: grant.serverName) {
                for (k, v) in secrets where k.lowercased() == "authorization" {
                    if v.lowercased().hasPrefix("bearer ") {
                        bearerToken = String(v.dropFirst(7)).trimmingCharacters(in: .whitespacesAndNewlines)
                    } else {
                        bearerToken = v.trimmingCharacters(in: .whitespacesAndNewlines)
                    }
                }
            }
            let displayName = grant.serverName.isEmpty ? endpoint.host : grant.serverName
            result.append(MeetingAudioSourceDescriptor(
                id: "open_lan:\(endpoint.host):\(endpoint.port)",
                kind: .openDeviceLAN,
                name: displayName,
                detail: "局域网开放硬件（HTTPS /audio/stream）",
                streamURL: streamURL,
                bearerToken: bearerToken,
                isAvailable: true
            ))
        }
        return result
    }

    /// Creates a fresh per-recording fail-closed `URLSession` bound to the stream URL's exact
    /// `(host, port)` so TLS session tickets and sockets are never shared across recordings or leaked.
    static func makePinnedStreamSession(for streamURL: URL) -> (session: URLSession, delegate: PinnedLANAudioSessionDelegate) {
        let expectedEndpoint: LANEndpoint? = {
            guard var comps = URLComponents(url: streamURL, resolvingAgainstBaseURL: false) else {
                return nil
            }
            comps.path = "/mcp"
            comps.query = nil
            comps.fragment = nil
            guard let mcpString = comps.url?.absoluteString else { return nil }
            return LANGrantTrigger.endpoint(forURL: mcpString)
        }()
        let delegate = PinnedLANAudioSessionDelegate(expectedEndpoint: expectedEndpoint)
        let cfg = PinnedLANAudioSessionDelegate.makeSessionConfiguration(
            requestTimeout: 30,
            resourceTimeout: 12 * 60 * 60
        )
        let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        return (session, delegate)
    }

    /// Redacts any Bearer token material from LAN audio stream error descriptions.
    static func scrubError(_ message: String, token: String?) -> String {
        guard let token, !token.isEmpty else { return message }
        return message.replacingOccurrences(of: token, with: "<redacted>")
    }
}
