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

    @State private var showManualAdd = false
    @State private var pendingDelete: TVCandidate?
    /// The manual sheet's one field: `IP`, `IP:port`, or a pasted `adb connect IP:port`.
    @State private var manualAddress = ""

    var body: some View {
        List {
            Section {
                ForEach(primaryCandidates) { candidate in
                    candidateRow(candidate)
                }
                if primaryCandidates.isEmpty {
                    Text(scanning
                         ? NativeText("正在找附近的设备…", "Looking for nearby devices…")
                         : NativeText("附近没有找到设备，下拉可以重新找", "No devices nearby. Pull down to search again."))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                if !otherCandidates.isEmpty {
                    DisclosureGroup(isExpanded: $showOtherCandidates) {
                        ForEach(otherCandidates) { candidate in
                            candidateRow(candidate)
                        }
                    } label: {
                        Text(NativeText("其他设备（\(otherCandidates.count)）", "Other devices (\(otherCandidates.count))"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }
            } footer: {
                if scanning && !primaryCandidates.isEmpty {
                    HStack(spacing: 6) {
                        ProgressView().controlSize(.mini)
                        Text(NativeText("正在找附近的设备…", "Looking for nearby devices…"))
                    }
                }
            }
            Section {
                Button {
                    manualAddress = host.isEmpty ? "" : "\(host):\(port)"
                    failed = false; status = ""
                    showManualAdd = true
                } label: {
                    Text(NativeText("没找到？输入 IP 添加", "Not listed? Add by IP"))
                        .frame(maxWidth: .infinity)
                }
                .disabled(connectingID != nil)
            }
            .listRowBackground(Color.clear)
        }
        .refreshable { scan(trigger: "pull") }
        .sheet(isPresented: $showManualAdd) { manualAddSheet }
        .alert(
            NativeText("删除 \(pendingDelete.map(displayName) ?? "")？", "Delete \(pendingDelete.map(displayName) ?? "")?"),
            isPresented: Binding(get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } })
        ) {
            Button(NativeText("取消", "Cancel"), role: .cancel) { pendingDelete = nil }
            Button(NativeText("删除", "Delete"), role: .destructive) {
                if let candidate = pendingDelete {
                    pendingDelete = nil
                    Task { await delete(candidate) }
                }
            }
        } message: {
            Text(NativeText("会断开这台设备，并删除它专属的 Bot。其他设备不受影响。",
                            "This disconnects the device and deletes its dedicated Bot. Other devices are not affected."))
        }
        .fullScreenCover(isPresented: $showTVMotionController) {
            TVMotionControllerView(initialHost: host, initialPort: Int(port))
        }
        .navigationTitle(NativeText("电视", "TV"))
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            let saved = ADBSettings.shared.load()
            enabled = saved.enabled; host = saved.host; port = String(saved.port)
            // With no manually saved target, start from the last endpoint this
            // iPhone actually controlled instead of an empty form.
            if saved.host.isEmpty, let last = TVDeviceDirectory.shared.lastEndpoint() {
                host = last.host; port = String(last.port)
            }
            if candidates.isEmpty { candidates = rememberedCandidates() }
            // Control is on by default; connecting is the consent. The old
            // separate "允许控制 Android" switch is gone from this page.
            if saved.host.isEmpty { enabled = true }
            // Opening the page starts one foreground scan (and triggers iOS's
            // one-time local-network prompt); pull to refresh scans again.
            if !scanning, connectingID == nil { scan(trigger: "appear") }
        }
        .onDisappear { cancelTasks() }
        .trackDebugPage("android_adb_settings_page")
    }

    // MARK: - Rows

    private func isBound(_ candidate: TVCandidate) -> Bool {
        let deviceID = DeviceBotRegistry.shared.androidTVDeviceID(host: candidate.host, port: candidate.port)
        return DeviceBotRegistry.shared.androidTVBotID(forDeviceID: deviceID) != nil
            || DeviceBotRegistry.shared.androidTVBotID(forDeviceID: "\(candidate.host):\(candidate.port)") != nil
    }

    /// Answered this scan (port or Bonjour), not just remembered.
    private func isOnline(_ candidate: TVCandidate) -> Bool {
        candidate.evidence.contains { evidence in
            if case .remembered = evidence { return false }
            return true
        }
    }

    /// One line under the name: the connection phase while connecting,
    /// otherwise 已连接 / 离线 / 在附近.
    private func subtitle(_ candidate: TVCandidate, bound: Bool) -> (String, Color) {
        if let phase = connectionPhases[candidate.id] {
            switch phase {
            case .probing:
                return (NativeText("正在连接…", "Connecting…"), .secondary)
            case .awaitingAuthorization:
                return (NativeText("请在设备屏幕上点「允许」", "Tap Allow on the device's screen"), .primary)
            case .connected:
                return (NativeText("已连接", "Connected"), HomeSpec.success)
            case .failed(_, let message):
                return (message, .red)
            case .idle:
                break
            }
        }
        if bound {
            return isOnline(candidate) || scanning
                ? (NativeText("● 已连接", "● Connected"), HomeSpec.success)
                : (NativeText("离线", "Offline"), .secondary)
        }
        return (NativeText("在附近", "Nearby"), .secondary)
    }

    /// `adb-<serial>` is the raw `_adb._tcp` service name; say what it is.
    private func displayName(_ candidate: TVCandidate) -> String {
        DeviceDiscoveryCoordinator.friendlyAndroidName(candidate.displayName)
    }

    @ViewBuilder
    private func candidateRow(_ candidate: TVCandidate) -> some View {
        let bound = isBound(candidate)
        let inProgress = isConnectionInProgress(candidate)
        let line = subtitle(candidate, bound: bound)
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(displayName(candidate))
                    .font(.body.weight(.semibold))
                    .lineLimit(1)
                Text(line.0)
                    .font(.footnote)
                    .foregroundStyle(line.1)
                    .lineLimit(2)
            }
            Spacer(minLength: 8)
            if inProgress {
                Button(NativeText("取消", "Cancel")) { cancelConnection() }
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
            } else if bound {
                Image(systemName: "chevron.right")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(.tertiary)
            } else {
                Button(NativeText("连接", "Connect")) { connect(candidate) }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.small)
                    .tint(HomeSpec.textPrimary)
                    .disabled(busy || connectingID != nil)
            }
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
        .onTapGesture {
            // A connected TV opens its Bot chat; others connect on the button.
            guard bound, !inProgress, connectingID == nil else { return }
            Task { await openTVBot(targetHost: candidate.host, targetPort: candidate.port, autoDismiss: true) }
        }
        .contextMenu {
            if bound {
                Button {
                    host = candidate.host; port = String(candidate.port)
                    showTVMotionController = true
                } label: {
                    Label(NativeText("遥控器", "Remote"), systemImage: "appletvremote.gen4.fill")
                }
                Button {
                    connect(candidate)
                } label: {
                    Label(NativeText("重新连接", "Reconnect"), systemImage: "arrow.clockwise")
                }
                .disabled(busy || connectingID != nil)
                Button(role: .destructive) {
                    pendingDelete = candidate
                } label: {
                    Label(NativeText("删除设备", "Delete device"), systemImage: "trash")
                }
                .disabled(busy || connectingID != nil)
            }
        }
    }

    private func boundBotID(_ candidate: TVCandidate) -> String? {
        let registry = DeviceBotRegistry.shared
        let deviceID = registry.androidTVDeviceID(host: candidate.host, port: candidate.port)
        return registry.androidTVBotID(forDeviceID: deviceID)
            ?? registry.androidTVBotID(forDeviceID: "\(candidate.host):\(candidate.port)")
    }

    /// Removes this device, its dedicated Bot and its remembered record; the
    /// saved ADB target moves to another bound device or is cleared.
    private func delete(_ candidate: TVCandidate) async {
        let registry = DeviceBotRegistry.shared
        if let botID = boundBotID(candidate) {
            await registry.unbindAndDeleteBot(botID)
        }
        for record in TVDeviceDirectory.shared.records()
        where record.host == candidate.host && record.port == candidate.port && !record.serial.isEmpty {
            TVDeviceDirectory.shared.forget(serial: record.serial)
        }
        let saved = ADBSettings.shared.load()
        if saved.host == candidate.host && saved.port == candidate.port {
            let next: ADBConfiguration
            if let nextBot = registry.allAndroidTVBotIDs().first,
               let endpoint = registry.androidTVEndpoint(forBot: nextBot) {
                next = ADBConfiguration(enabled: true, host: endpoint.host, port: endpoint.port)
            } else {
                next = ADBConfiguration(enabled: false, host: "", port: 5555)
            }
            try? ADBSettings.shared.save(next)
            enabled = next.enabled; host = next.host; port = String(next.port)
        }
        candidates.removeAll { $0.id == candidate.id }
        connectionPhases[candidate.id] = nil
    }

    // MARK: - Manual add

    private var manualAddSheet: some View {
        NavigationStack {
            Form {
                Section {
                    TextField(NativeText("IP:端口，例如 192.168.1.5:5555", "IP:port, e.g. 192.168.1.5:5555"), text: $manualAddress)
                        .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                        .submitLabel(.go)
                        .onSubmit { if !busy { check() } }
                } footer: {
                    Text(NativeText("可直接粘贴。不写端口就用 5555，有的设备是 4555。",
                                    "Paste it as is. Without a port, 5555 is used; some devices use 4555."))
                }
                if !status.isEmpty && (busy || failed) {
                    Section {
                        Text(status)
                            .font(.footnote)
                            .foregroundStyle(failed ? .red : .secondary)
                            .textSelection(.enabled)
                    }
                }
                Section {
                    Button {
                        check()
                    } label: {
                        HStack {
                            Spacer()
                            if busy { ProgressView().padding(.trailing, 6) }
                            Text(busy ? NativeText("正在连接…", "Connecting…") : NativeText("连接", "Connect"))
                                .fontWeight(.semibold)
                            Spacer()
                        }
                    }
                    .disabled(busy || manualAddress.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
            .navigationTitle(NativeText("输入 IP 添加", "Add by IP"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(NativeText("取消", "Cancel")) {
                        if busy { Task { await ADBMCPServer.shared.cancel() } }
                        showManualAdd = false
                    }
                }
            }
        }
        .presentationDetents([.medium])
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

    /// Reads the manual field into host/port. Accepts `IP`, `IP:port`, a full-width
    /// colon, and pasted text around it such as `adb connect 192.168.1.5:5555`.
    nonisolated static func parseManualAddress(_ raw: String) -> (host: String, port: String) {
        let cleaned = raw.replacingOccurrences(of: "：", with: ":")
        let token = cleaned
            .split(whereSeparator: { $0.isWhitespace || $0 == "," || $0 == "，" })
            .map(String.init)
            .last(where: { $0.contains(".") || $0.contains(":") }) ?? cleaned.trimmingCharacters(in: .whitespacesAndNewlines)
        var text = token
        if let scheme = text.range(of: "://") { text = String(text[scheme.upperBound...]) }
        text = text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if let colon = text.lastIndex(of: ":"), text.firstIndex(of: ":") == colon {
            return (String(text[..<colon]), String(text[text.index(after: colon)...]))
        }
        return (text, "5555")
    }

    private func check() {
        if showManualAdd {
            let parsed = Self.parseManualAddress(manualAddress)
            host = parsed.host; port = parsed.port
        }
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
                showManualAdd = false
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
