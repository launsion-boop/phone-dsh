// SPDX-License-Identifier: MIT
import SwiftUI
import PhoneDSHADB
import PhoneDSHBot

struct AndroidADBSettingsPage: View {
    var onConnectedToBot: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    @State private var enabled = false
    @State private var host = ""
    @State private var port = "5555"
    @State private var status = ""
    @State private var busy = false
    @State private var failed = false

    // Discovery state. One foreground scan and one connection attempt at a time
    // keep the disabled-button rules and the per-row progress unambiguous.
    @State private var candidates: [TVCandidate] = []
    @State private var scanning = false
    @State private var showOtherCandidates = false
    @State private var scanTask: Task<Void, Never>?
    @State private var scanGeneration = 0
    @State private var connectionPhases: [String: TVConnectPhase] = [:]
    @State private var connectingID: String?
    @State private var connectionTask: Task<Void, Never>?
    @State private var connectionGeneration = 0
    @State private var showTVMotionController = false

    var body: some View {
        Form {
            Section {
                Button(NativeText("扫描局域网", "Scan local network")) { scan(trigger: "button") }
                    .disabled(scanning || busy || connectingID != nil)
                if scanning {
                    Text(NativeText("正在查找局域网里的电视…", "Looking for TVs on your local network…"))
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if !scanning && primaryCandidates.isEmpty {
                    Text(
                        otherCandidates.isEmpty
                            ? NativeText("尚未发现电视", "No TVs discovered")
                            : NativeText("尚未发现可连接的 Android 电视", "No connectable Android TVs discovered")
                    )
                        .font(.footnote).foregroundStyle(.secondary)
                }
                ForEach(primaryCandidates) { candidate in
                    candidateRow(candidate)
                }
                if !otherCandidates.isEmpty {
                    DisclosureGroup(isExpanded: $showOtherCandidates) {
                        ForEach(otherCandidates) { candidate in
                            candidateRow(candidate)
                        }
                    } label: {
                        Text(
                            NativeText(
                                "其他设备（\(otherCandidates.count)）",
                                "Other devices (\(otherCandidates.count))"
                            )
                        )
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    }
                }
            } header: {
                Text(NativeText("发现的电视", "Discovered TVs"))
            }
            Section {
                Toggle(NativeText("允许控制 Android", "Allow Android control"), isOn: $enabled)
                TextField(NativeText("Android IP 地址或主机名", "Android IP address or hostname"), text: $host)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                TextField(NativeText("ADB 端口", "ADB port"), text: $port).keyboardType(.numberPad)
                Button(busy ? NativeText("正在连接…", "Connecting…") : NativeText("测试连接", "Test connection")) { check() }
                    .disabled(busy || connectingID != nil || host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                Button(NativeText("停止当前 Android 操作", "Stop Android operation"), role: .cancel) {
                    // Same scope as the Android host: the label means the whole
                    // Android operation, including a discovery connection or scan.
                    cancelTasks()
                    Task { await ADBMCPServer.shared.cancel() }
                }
            } header: {
                Text(NativeText("手动添加（高级）", "Manual setup (advanced)"))
            }
            if !status.isEmpty {
                Section(NativeText("连接状态", "Connection status")) {
                    Text(status).foregroundStyle(failed ? .red : .primary).textSelection(.enabled)
                }
            }
            if (enabled && !host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                || !DeviceBotRegistry.shared.allAndroidTVBotIDs().isEmpty {
                Section(NativeText("电视遥控", "TV Remote")) {
                    Button(NativeText("打开当前电视对话", "Open active Android TV chat")) {
                        let parsedPort = UInt16(port.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 5555
                        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
                        Task {
                            await openTVBot(
                                targetHost: trimmedHost.isEmpty ? nil : trimmedHost,
                                targetPort: parsedPort,
                                autoDismiss: true
                            )
                        }
                    }
                    .disabled(busy || connectingID != nil)
                    Button {
                        showTVMotionController = true
                    } label: {
                        Label(
                            NativeText("电视遥控", "TV Remote"),
                            systemImage: "appletvremote.gen4.fill"
                        )
                    }
                }
            }
        }
        .fullScreenCover(isPresented: $showTVMotionController) {
            TVMotionControllerView(initialHost: host, initialPort: Int(port))
        }
        .navigationTitle("Android ADB")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button { save() } label: {
                    Image(systemName: "checkmark")
                }
                .disabled(busy || connectingID != nil)
                .accessibilityLabel(NativeText("保存", "Save"))
            }
        }
        .onAppear {
            let saved = ADBSettings.shared.load()
            enabled = saved.enabled; host = saved.host; port = String(saved.port)
            // With no manually saved target, start from the last endpoint this
            // iPhone actually controlled instead of an empty form.
            if saved.host.isEmpty, let last = TVDeviceDirectory.shared.lastEndpoint() {
                host = last.host; port = String(last.port)
            }
            if candidates.isEmpty { candidates = rememberedCandidates() }
            // Foolproof default: a fresh install starts with control enabled.
            // A saved target (non-empty host) keeps the person's explicit
            // on/off choice; nothing is granted until 保存 / a successful
            // connection, so this only removes one tap from the draft.
            if saved.host.isEmpty { enabled = true }
            // Foolproof default: opening the page starts one foreground scan
            // (and triggers iOS's one-time local-network prompt) instead of
            // waiting for another tap. The button remains for a manual
            // refresh; scan() itself refuses while a scan/connection runs.
            if !scanning, connectingID == nil { scan(trigger: "appear") }
        }
        .onDisappear { cancelTasks() }
        .trackDebugPage("android_adb_settings_page")
    }

    // MARK: - Discovery

    @ViewBuilder
    private func candidateRow(_ candidate: TVCandidate) -> some View {
        let candidateDeviceID = DeviceBotRegistry.shared.androidTVDeviceID(host: candidate.host, port: candidate.port)
        let isAlreadyBound = DeviceBotRegistry.shared.androidTVBotID(forDeviceID: candidateDeviceID) != nil
            || DeviceBotRegistry.shared.androidTVBotID(forDeviceID: "\(candidate.host):\(candidate.port)") != nil
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Text(candidate.displayName).font(.headline)
                if isAlreadyBound {
                    Text(NativeText("已绑定 Bot", "Bot bound"))
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(HomeSpec.success)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(HomeSpec.success.opacity(0.12), in: Capsule())
                }
            }
            // Show endpoint only when not already included in displayName;
            // no redundant `Android TV · 可尝试连接` / `可能不是电视` tags.
            if !candidate.displayName.contains(candidate.host) {
                Text(verbatim: "\(candidate.host):\(candidate.port)")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if let phase = connectionPhases[candidate.id] {
                if case .probing = phase {
                    Text(NativeText("正在连接…", "Connecting…")).font(.footnote)
                } else if case .awaitingAuthorization(let elapsed) = phase {
                    Text(NativeText("请在电视上点“允许”…（已等待 \(tvElapsedSeconds(elapsed)) 秒）", "Tap “Allow” on the TV… (waiting \(tvElapsedSeconds(elapsed)) s)"))
                        .font(.footnote)
                } else if case .connected(let model) = phase {
                    Text(NativeText("已连接：\(model)", "Connected: \(model)")).font(.footnote)
                } else if case .failed(_, let message) = phase {
                    Text(message).font(.footnote).foregroundStyle(.red)
                }
            }
            HStack {
                Button(isAlreadyBound ? NativeText("重新连接", "Reconnect") : NativeText("连接", "Connect")) {
                    connect(candidate)
                }
                .disabled(scanning || busy || connectingID != nil)
                if isConnectionInProgress(candidate) {
                    Button(NativeText("取消", "Cancel"), role: .cancel) { cancelConnection() }
                }
            }
        }
    }

    private var primaryCandidates: [TVCandidate] {
        sortedCandidates.filter(isLikelyAndroidTV)
    }

    private var otherCandidates: [TVCandidate] {
        sortedCandidates.filter { !isLikelyAndroidTV($0) }
    }

    private func isLikelyAndroidTV(_ candidate: TVCandidate) -> Bool {
        if candidate.authorization == .granted || candidate.authorization == .required {
            return true
        }
        if candidate.score >= 80 || isRemembered(candidate) {
            return true
        }
        return candidate.kind == .androidTV
    }

    private func isRemembered(_ candidate: TVCandidate) -> Bool {
        candidate.evidence.contains { evidence in
            if case .remembered = evidence { return true }
            return false
        }
    }

    private var sortedCandidates: [TVCandidate] {
        candidates.sorted { lhs, rhs in
            if lhs.score != rhs.score { return lhs.score > rhs.score }
            if lhs.displayName != rhs.displayName { return lhs.displayName < rhs.displayName }
            return lhs.host < rhs.host
        }
    }

    private func rememberedCandidates() -> [TVCandidate] {
        TVDeviceDirectory.shared.records().map { record in
            let model = record.model.trimmingCharacters(in: .whitespacesAndNewlines)
            return TVCandidate(id: "\(record.host):\(record.port)",
                               host: record.host,
                               port: record.port,
                               displayName: model.isEmpty ? "Android TV · \(record.host)" : model,
                               kind: .androidTV,
                               evidence: [.remembered(record.serial)],
                               score: 70,
                               authorization: .granted)
        }
    }

    private func scan(trigger: String = "manual") {
        guard !scanning, !busy, connectingID == nil else { return }
        let known = rememberedCandidates()
        #if DEBUG
        ADBTelemetry.record("adb.ui.scan", fields: [
            "stage": "start",
            "trigger": trigger,
            "remembered_count": known.count,
        ])
        #endif
        scanning = true
        if candidates.isEmpty { candidates = known }
        scanGeneration += 1
        let generation = scanGeneration
        scanTask?.cancel()
        scanTask = Task { @MainActor in
            let engine = TVDiscoveryEngine()
            var found = await engine.scan(hosts: tvLocalSubnetHosts(), remembered: known)
            // A newer scan or a disappearing page owns the state now.
            guard !Task.isCancelled, scanGeneration == generation else {
                if scanGeneration == generation {
                    scanning = false; scanTask = nil
                }
                return
            }
            found.sort { lhs, rhs in
                if lhs.score != rhs.score { return lhs.score > rhs.score }
                if lhs.displayName != rhs.displayName { return lhs.displayName < rhs.displayName }
                return lhs.host < rhs.host
            }
            candidates = found
            scanning = false
            scanTask = nil
            #if DEBUG
            ADBTelemetry.record("adb.ui.scan", fields: [
                "stage": "done",
                "trigger": trigger,
                "candidate_count": found.count,
                "primary_count": primaryCandidates.count,
                "other_count": otherCandidates.count,
            ])
            #endif
        }
    }

    private func tvElapsedSeconds(_ duration: Duration) -> Int {
        let components = duration.components
        let roundedUp = components.seconds + (components.attoseconds > 0 ? 1 : 0)
        return max(0, Int(roundedUp))
    }

    // MARK: - Connection

    private func connect(_ candidate: TVCandidate) {
        guard !scanning, !busy, connectingID == nil else { return }
        #if DEBUG
        ADBTelemetry.record("adb.ui.connect_tap", fields: [
            "endpoint": "\(candidate.host):\(candidate.port)",
            "kind": candidate.kind.rawValue,
            "score": candidate.score,
            "display_name": ADBTelemetry.preview(candidate.displayName, maxChars: 120),
        ])
        #endif
        connectingID = candidate.id
        connectionPhases[candidate.id] = .probing
        connectionGeneration += 1
        let generation = connectionGeneration
        connectionTask?.cancel()
        connectionTask = Task { @MainActor in
            let stream = TVConnector().connect(host: candidate.host, port: candidate.port)
            for await phase in stream {
                guard connectionGeneration == generation else { break }
                connectionPhases[candidate.id] = phase
                if case .connected(let model) = phase {
                    await save(candidate: candidate, model: model)
                } else if case .failed(kind: .unauthorized, _) = phase {
                    markAuthorizationRequired(candidate)
                }
                if isTerminalPhase(phase) { break }
            }
            // The stream can end without a terminal phase when the underlying
            // attempt is cancelled; never leave the row stuck on "connecting".
            guard connectionGeneration == generation else { return }
            if connectingID == candidate.id {
                if let phase = connectionPhases[candidate.id], !isTerminalPhase(phase) {
                    connectionPhases[candidate.id] = nil
                }
                connectingID = nil
            }
            connectionTask = nil
        }
    }

    private func save(candidate: TVCandidate, model: String) async {
        do {
            // Use the same active-slot guard as 保存 / 测试连接: a model turn or a
            // manual check in flight must not be redirected by a discovery
            // connection that finished meanwhile.
            try await ADBMCPServer.shared.configure(ADBConfiguration(enabled: true, host: candidate.host, port: candidate.port))
            enabled = true
            host = candidate.host
            port = String(candidate.port)
            failed = false
            markAuthorization(candidate, .granted)
            await openTVBot(
                targetHost: candidate.host,
                targetPort: candidate.port,
                connectedModel: model.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? candidate.displayName : model,
                autoDismiss: true
            )
        } catch {
            status = error.localizedDescription
            failed = true
            connectionPhases[candidate.id] = .failed(kind: .device, message: error.localizedDescription)
        }
    }

    private func markAuthorizationRequired(_ candidate: TVCandidate) {
        markAuthorization(candidate, .required)
    }

    private func markAuthorization(_ candidate: TVCandidate, _ authorization: TVCandidate.Authorization) {
        if let index = candidates.firstIndex(where: { $0.id == candidate.id }) {
            candidates[index].authorization = authorization
        }
    }

    private func isConnectionInProgress(_ candidate: TVCandidate) -> Bool {
        guard connectingID == candidate.id, let phase = connectionPhases[candidate.id] else { return false }
        switch phase {
        case .probing, .awaitingAuthorization: return true
        case .idle, .connected, .failed: return false
        }
    }

    private func isTerminalPhase(_ phase: TVConnectPhase) -> Bool {
        switch phase {
        case .connected, .failed: return true
        case .idle, .probing, .awaitingAuthorization: return false
        }
    }

    private func cancelConnection() {
        connectionGeneration += 1
        connectionTask?.cancel()
        connectionTask = nil
        if let id = connectingID { connectionPhases[id] = nil }
        connectingID = nil
    }

    private func cancelTasks() {
        scanGeneration += 1
        connectionGeneration += 1
        scanTask?.cancel()
        connectionTask?.cancel()
        scanTask = nil
        connectionTask = nil
        scanning = false
        connectingID = nil
        connectionPhases = [:]
    }

    // MARK: - Manual form

    private func parsedHostAndPort() throws -> (host: String, port: UInt16) {
        var rawHost = host
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "：", with: ":")
        var rawPort = port.trimmingCharacters(in: .whitespacesAndNewlines)
        // Support pasting `192.0.2.25:4555` directly into the IP/host field.
        if let colon = rawHost.lastIndex(of: ":"),
           !rawHost.contains("]"),
           rawHost.firstIndex(of: ":") == colon {
            let suffix = String(rawHost[rawHost.index(after: colon)...]).trimmingCharacters(in: .whitespacesAndNewlines)
            if let parsed = UInt16(suffix), parsed > 0 {
                rawHost = String(rawHost[..<colon]).trimmingCharacters(in: .whitespacesAndNewlines)
                rawPort = String(parsed)
                host = rawHost
                port = rawPort
            }
        }
        guard !rawHost.isEmpty else {
            throw ADBFailure(NativeText("请输入电视或 Android 设备的 IP 地址。", "Enter the IP address of your TV or Android device."))
        }
        guard let number = UInt16(rawPort), number > 0 else {
            throw ADBFailure(NativeText("端口必须是 1–65535", "Port must be between 1 and 65535"))
        }
        return (rawHost, number)
    }

    private func configuration(forceEnabled: Bool = false) throws -> ADBConfiguration {
        let endpoint = try parsedHostAndPort()
        return ADBConfiguration(enabled: forceEnabled || enabled, host: endpoint.host, port: endpoint.port)
    }

    private func save() {
        busy = true
        Task {
            defer { busy = false }
            do { try await ADBMCPServer.shared.configure(configuration()); status = NativeText("已保存。", "Saved."); failed = false }
            catch { status = error.localizedDescription; failed = true }
        }
    }

    private func check() {
        // Stop any in-flight LAN scan so the manual test does not contend for sockets.
        if scanning {
            scanGeneration += 1
            scanTask?.cancel()
            scanTask = nil
            scanning = false
        }
        #if DEBUG
        ADBTelemetry.record("adb.ui.manual_check", fields: [
            "stage": "start",
            "host": ADBTelemetry.preview(host, maxChars: 120),
            "port": ADBTelemetry.preview(port, maxChars: 20),
        ])
        #endif
        enabled = true
        busy = true; failed = false; status = NativeText("正在连接…请留意电视/Android 上的调试授权提示。", "Connecting… check your TV/Android screen for the debugging prompt.")
        Task {
            defer { busy = false }
            do {
                let config = try configuration(forceEnabled: true)
                let output = try await ADBMCPServer.shared.checkConnection(config)
                try await ADBMCPServer.shared.configure(config)
                let summary = output.trimmingCharacters(in: .whitespacesAndNewlines)
                let firstLine = summary.split(whereSeparator: \.isNewline).first.map(String.init)
                failed = false
                #if DEBUG
                ADBTelemetry.record("adb.ui.manual_check", fields: [
                    "stage": "done",
                    "ok": true,
                    "endpoint": "\(config.host):\(config.port)",
                    "model": ADBTelemetry.preview(firstLine ?? "", maxChars: 120),
                ])
                #endif
                await openTVBot(
                    targetHost: config.host,
                    targetPort: config.port,
                    connectedModel: firstLine,
                    detailSummary: summary,
                    autoDismiss: true
                )
            } catch {
                #if DEBUG
                ADBTelemetry.record("adb.ui.manual_check", fields: [
                    "stage": "done",
                    "ok": false,
                    "error": ADBTelemetry.preview(error.localizedDescription),
                ])
                #endif
                status = friendlyManualError(error)
                failed = true
            }
        }
    }

    private func openTVBot(
        targetHost: String? = nil,
        targetPort: UInt16? = nil,
        connectedModel: String? = nil,
        detailSummary: String? = nil,
        autoDismiss: Bool = false
    ) async {
        let resolvedHost = (targetHost ?? host).trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedPort = targetPort ?? UInt16(port.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 5555
        let cleanModel = connectedModel?.trimmingCharacters(in: .whitespacesAndNewlines)
        let botLabel: String? = (cleanModel?.isEmpty == false) ? cleanModel : (resolvedHost.isEmpty ? nil : resolvedHost)
        let botID: String?
        if !resolvedHost.isEmpty {
            let deviceID = DeviceBotRegistry.shared.androidTVDeviceID(host: resolvedHost, port: resolvedPort)
            botID = await DeviceBotRegistry.shared.ensureAndroidTVBot(deviceID: deviceID, label: botLabel)
        } else {
            botID = await DeviceBotRegistry.shared.ensureAndroidTVBot()
        }
        #if DEBUG
        ADBTelemetry.record("adb.ui.tv_bot_open", fields: [
            "ok": botID != nil,
            "bot_id": botID ?? "",
            "model": ADBTelemetry.preview(connectedModel ?? "", maxChars: 120),
            "auto_dismiss": autoDismiss,
        ])
        #endif
        if let botID {
            try? await ChatModel.shared.botRuntime?.select(botID)
            let botName = DeviceBotText.androidTVName(deviceLabel: botLabel)
            let prefix: String
            if let model = cleanModel, !model.isEmpty {
                prefix = NativeText("已连接 \(model) 并切换到「\(botName)」Bot。", "Connected to \(model) and switched to \(botName) Bot.")
            } else {
                prefix = NativeText("已就绪并切换到「\(botName)」Bot。", "\(botName) Bot is ready and selected.")
            }
            if let detail = detailSummary, !detail.isEmpty {
                status = "\(prefix)\n\(detail)"
            } else {
                status = prefix
            }
            if autoDismiss {
                if let onConnectedToBot {
                    onConnectedToBot()
                } else {
                    dismiss()
                }
            }
        } else {
            let fallback: String
            if let model = cleanModel, !model.isEmpty {
                fallback = NativeText("已连接 \(model) 并保存（Bot 运行时尚未就绪，请返回聊天页）。", "Connected to \(model) and saved (Bot runtime not ready yet).")
            } else {
                fallback = NativeText("Bot 运行时尚未就绪，请先回到主聊天页等待初始化完成。", "Bot runtime is not ready yet; return to chat to finish startup.")
            }
            status = fallback
        }
    }

    private func friendlyManualError(_ error: Error) -> String {
        let raw = error.localizedDescription
        let lower = raw.lowercased()
        if lower.contains("tls") {
            return NativeText(
                "\(raw)\n提示：Android 11+「无线调试」里的随机端口走 TLS，需改用传统 TCP/IP ADB 端口（如 5555 或电视网络 ADB 端口）。",
                "\(raw)\nTip: Android 11+ Wireless Debugging uses TLS on random ports. Use classic TCP/IP ADB port (e.g. 5555)."
            )
        }
        if lower.contains("timed out") || lower.contains("host is down") || lower.contains("unreachable") || lower.contains("refused") {
            return NativeText(
                "\(raw)\n提示：请确认电视未休眠、与 iPhone 在同一 Wi-Fi、已允许「本地网络」权限，且端口已开放。",
                "\(raw)\nTip: Make sure your TV is awake, on the same Wi-Fi, Local Network permission is allowed, and the ADB port is open."
            )
        }
        return raw
    }
}
