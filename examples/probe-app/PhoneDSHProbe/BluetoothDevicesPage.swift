// SPDX-License-Identifier: MIT
import SwiftUI
import PhoneDSHBLE
import PhoneDSHBot

/// Two-level Bluetooth device management page following HomeSpec:
/// - Level 1 (`BluetoothDevicesPage`): top-right navigation bar scan/stop action,
///   grouped「我的设备」/「发现的设备」/ collapsible「其他附近设备」, and collapsed
///   support/diagnostics disclosures.
/// - Level 2 (`BluetoothDeviceDetailPage`): per-device controls, panel entry,
///   Agent capability/tool grants, quick GATT read/alert tests, and collapsed
///   advanced diagnostics (UUID, Link ID, raw events, identity fingerprint).
@MainActor
struct BluetoothDevicesPage: View {
    @State private var store: BLEDeviceStore
    @State private var showOtherDevices = false
    @State private var showSupportInfo = false
    @State private var showAdvancedTools = false
    @State private var legacyInspection = LegacyTaskInspectionModel()
    #if PDSH_ENABLE_DEVICE_TASKS
    @State private var taskManager = DeviceTaskManager.shared
    #endif

    init() {
        _store = State(initialValue: .shared)
    }

    init(store: BLEDeviceStore) {
        _store = State(initialValue: store)
    }

    /// A device is shown by default when it is connecting/connected, has a known
    /// standard or Link capability, or is one of our own PDSH / PhoneAgent /
    /// TonoLink peripherals. Unconnected nearby devices with nothing known are
    /// collapsed.
    static func isVisible(_ device: BLEDeviceStore.Device) -> Bool {
        Self.isDefaultVisible(device)
    }

    var body: some View {
        let partition = Self.partitionForDisplay(store.devices, query: "")
        List {
            if let alertMessage = Self.statusAlertMessage(store.status) {
                Section(NativeText("蓝牙状态", "Bluetooth status")) {
                    Label(alertMessage, systemImage: "exclamationmark.triangle.fill")
                        .font(.subheadline)
                        .foregroundStyle(NativeParityTokens.warning)
                        .accessibilityIdentifier("ble.status.alert")
                }
            }
            if !partition.myDevices.isEmpty {
                Section("我的设备") {
                    ForEach(partition.myDevices) { device in
                        myDeviceRow(device)
                    }
                }
            }
            if !partition.discovered.isEmpty {
                Section("发现的设备") {
                    ForEach(partition.discovered) { device in
                        discoveredDeviceRow(device)
                    }
                }
            } else if partition.myDevices.isEmpty {
                emptyDiscoverySection
            }
            if !partition.other.isEmpty {
                Section {
                    DisclosureGroup(isExpanded: $showOtherDevices) {
                        ForEach(partition.other) { device in
                            discoveredDeviceRow(device)
                        }
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: "dot.radiowaves.left.and.right")
                                .font(.system(size: 15, weight: .medium))
                                .foregroundStyle(HomeSpec.textTertiary)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("其他附近设备（\(partition.other.count)）")
                                    .font(.system(size: 15, weight: .medium))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                Text("未识别到已知设备能力")
                                    .font(.caption)
                                    .foregroundStyle(HomeSpec.textSecondary)
                            }
                        }
                        .padding(.vertical, 2)
                    }
                    .accessibilityIdentifier("ble.other.disclosure")
                }
            }
            supportAndDiagnosticsSection
        }
        .homeGroupedList()
        .navigationTitle("蓝牙设备")
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                scanToolbarButton
            }
        }
        .onDisappear { legacyInspection.cancelAndClear(); store.stopScan() }
        .trackDebugPage("bluetooth_devices_page")
    }

    // MARK: - Top Bar Scan Action

    private var scanToolbarButton: some View {
        Button {
            if store.scanning {
                DebugTelemetry.action("ble", "scan_stop", fields: ["devices": store.devices.count])
                store.stopScan()
            } else {
                DebugTelemetry.action("ble", "scan_start")
                store.scan()
            }
        } label: {
            HStack(spacing: 5) {
                if store.scanning {
                    ProgressView()
                        .controlSize(.mini)
                }
                Text(store.scanning ? "停止" : "扫描")
                    .font(.subheadline.weight(.semibold))
            }
        }
        .accessibilityLabel(store.scanning ? "停止扫描" : "扫描附近 BLE 设备")
        .accessibilityIdentifier("ble.scan.toggle")
    }

    // MARK: - Device Rows (Level 1)

    @ViewBuilder
    private func myDeviceRow(_ device: BLEDeviceStore.Device) -> some View {
        if Self.isUnavailableState(device.state) {
            HStack(spacing: 12) {
                deviceBadge(for: device, tint: NativeParityTokens.warning)
                VStack(alignment: .leading, spacing: 3) {
                    Text(device.name)
                        .font(.system(size: HomeSpec.bodySize, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    Text(device.state)
                        .font(.footnote)
                        .foregroundStyle(NativeParityTokens.warning)
                        .accessibilityIdentifier("ble-device-unavailable-\(device.id.uuidString)")
                    if let signal = Self.signalLabel(rssi: device.rssi) {
                        Text(signal)
                            .font(.caption)
                            .foregroundStyle(HomeSpec.textTertiary)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.vertical, 2)
        } else {
            NavigationLink {
                BluetoothDeviceDetailPage(deviceID: device.id, store: store) { read, alert in
                    userGrant(device, read: read, alert: alert)
                }
            } label: {
                HStack(spacing: 12) {
                    deviceBadge(for: device, tint: device.state == "已连接" ? HomeSpec.success : NativeParityTokens.warning)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(device.name)
                            .font(.system(size: HomeSpec.bodySize, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)
                        Text(Self.connectedSummary(for: device))
                            .font(.footnote)
                            .foregroundStyle(HomeSpec.textSecondary)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 8)
                    if !device.linkTools.isEmpty {
                        HomeTag(text: DeviceAppsPageModel.isDeviceAppTarget(tools: device.linkTools) ? "设备应用" : "设备面板")
                    }
                }
                .padding(.vertical, 2)
            }
            .accessibilityIdentifier("ble-device-row-\(device.id.uuidString)")
        }
    }

    private func discoveredDeviceRow(_ device: BLEDeviceStore.Device) -> some View {
        HStack(spacing: 12) {
            deviceBadge(for: device, tint: Self.isPriorityBoardName(device.name) ? HomeSpec.textPrimary : HomeSpec.textSecondary)
            VStack(alignment: .leading, spacing: 2) {
                Text(device.name)
                    .font(.system(size: HomeSpec.bodySize, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                HStack(spacing: 5) {
                    Image(systemName: Self.signalSymbol(rssi: device.rssi))
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(HomeSpec.textTertiary)
                    Text(Self.discoveredSubtitle(for: device))
                        .font(.caption)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .lineLimit(1)
                }
            }
            Spacer(minLength: 8)
            Button {
                DebugTelemetry.action("ble", "connect_tap", fields: [
                    "name_provided": !device.name.isEmpty,
                    "rssi": device.rssi,
                ])
                store.connect(device.id)
            } label: {
                Text("连接")
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 14)
                    .frame(height: 32)
                    .background(HomeSpec.userBubble, in: Capsule())
                    .foregroundStyle(HomeSpec.textPrimary)
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityLabel("连接 \(device.name)")
            .accessibilityIdentifier("ble-device-connect-\(device.id.uuidString)")
        }
        .padding(.vertical, 2)
    }

    private func deviceBadge(for device: BLEDeviceStore.Device, tint: Color) -> some View {
        HardwareAvatarView(
            spec: .forDevice(name: device.name, deviceKey: device.linkDeviceID.isEmpty ? nil : device.linkDeviceID),
            size: 34,
            circular: false
        )
    }

    // MARK: - Empty States & Disclosures

    private var emptyDiscoverySection: some View {
        Section {
            if store.scanning {
                Text("正在寻找附近的蓝牙设备…")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .padding(.vertical, 4)
            } else {
                Text("暂未发现可连接的硬件")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .padding(.vertical, 4)
                Button("开始扫描") {
                    DebugTelemetry.action("ble", "scan_start", fields: ["source": "empty_state"])
                    store.scan()
                }
            }
        }
    }

    private var supportAndDiagnosticsSection: some View {
        Group {
            #if PDSH_ENABLE_DEVICE_TASKS
            if let error = taskManager.error {
                Section { Text(error).foregroundStyle(.red) }
            }
            #endif
            Section {
                DisclosureGroup("高级与遗留检查", isExpanded: $showAdvancedTools) {
                    LegacyTaskInspectionSection(model: legacyInspection, language: NativeChatPreferences.shared.language)
                    #if PDSH_ENABLE_DEVICE_TASKS
                    SecureEnrollmentSection()
                    #endif
                }
            }
        }
    }

    // MARK: - Display Partitioning (UI-local, decoupled from PhoneDSHBLE)

    private struct DisplayPartition {
        let myDevices: [BLEDeviceStore.Device]
        let discovered: [BLEDeviceStore.Device]
        let other: [BLEDeviceStore.Device]
        let isSearching: Bool
        var visible: [BLEDeviceStore.Device] { myDevices + discovered }
        var isEmpty: Bool { myDevices.isEmpty && discovered.isEmpty && other.isEmpty }
    }

    private static func isPriorityBoardName(_ name: String) -> Bool {
        let lower = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return lower.hasPrefix("pdsh")
            || lower.hasPrefix("phoneagent")
            || lower.hasPrefix("tonolink")
    }

    private static func isDefaultVisible(_ device: BLEDeviceStore.Device) -> Bool {
        device.state != "未连接"
            || !device.profiles.isEmpty
            || !device.linkTools.isEmpty
            || isPriorityBoardName(device.name)
    }

    private static func matchesSearch(_ device: BLEDeviceStore.Device, query: String) -> Bool {
        let tokens = query
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .split(whereSeparator: \.isWhitespace)
            .map { $0.lowercased() }
        guard !tokens.isEmpty else { return true }
        let haystacks = [
            device.name.lowercased(),
            device.id.uuidString.lowercased(),
            device.linkIdentity.lowercased(),
            device.linkDeviceID.lowercased(),
            device.state.lowercased(),
            device.linkState.lowercased(),
        ]
        return tokens.allSatisfy { token in
            haystacks.contains { $0.contains(token) }
        }
    }

    private static func partitionForDisplay(_ devices: [BLEDeviceStore.Device], query: String) -> DisplayPartition {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            let myDevices = devices
                .filter { $0.state != "未连接" }
                .sorted(by: compareDisplayOrder)
            let discovered = devices
                .filter { $0.state == "未连接" && isDefaultVisible($0) }
                .sorted(by: compareDisplayOrder)
            let other = devices
                .filter { $0.state == "未连接" && !isDefaultVisible($0) }
                .sorted { rssiSortValue($0.rssi) > rssiSortValue($1.rssi) }
            return DisplayPartition(myDevices: myDevices, discovered: discovered, other: other, isSearching: false)
        }
        let matched = devices.filter { matchesSearch($0, query: trimmed) }
        let myDevices = matched
            .filter { $0.state != "未连接" }
            .sorted(by: compareDisplayOrder)
        let discovered = matched
            .filter { $0.state == "未连接" }
            .sorted(by: compareDisplayOrder)
        return DisplayPartition(myDevices: myDevices, discovered: discovered, other: [], isSearching: true)
    }

    private static func compareDisplayOrder(_ lhs: BLEDeviceStore.Device, _ rhs: BLEDeviceStore.Device) -> Bool {
        let leftRank = displayRank(lhs)
        let rightRank = displayRank(rhs)
        if leftRank != rightRank { return leftRank < rightRank }
        let leftRSSI = rssiSortValue(lhs.rssi)
        let rightRSSI = rssiSortValue(rhs.rssi)
        if leftRSSI != rightRSSI { return leftRSSI > rightRSSI }
        return lhs.name.localizedCaseInsensitiveCompare(rhs.name) == .orderedAscending
    }

    private static func displayRank(_ device: BLEDeviceStore.Device) -> Int {
        if device.state != "未连接" { return 0 }
        if isPriorityBoardName(device.name) { return 1 }
        if !device.profiles.isEmpty || !device.linkTools.isEmpty { return 2 }
        return 3
    }

    private static func rssiSortValue(_ rssi: Int) -> Int {
        rssi == 127 ? -999 : rssi
    }

    // MARK: - Helpers

    /// device-bot-v1 §4: only an explicit off-to-on toggle here can create a standard GATT Bot.
    private func userGrant(_ device: BLEDeviceStore.Device, read: Bool? = nil, alert: Bool? = nil) {
        #if PDSH_PROBE_HOSTLESS_TESTS
        // The hostless test targets compile neither the TonoLink section nor the Bot registry.
        store.grant(device.id, read: read, alert: alert)
        #else
        let isBoard = TonoLinkPhoneControlSection.applies(to: device.name)
        guard let trigger = store.userGrant(device.id, read: read, alert: alert, isBoard: isBoard) else { return }
        DeviceBotRegistry.shared.gattGrantTurnedOn(peripheralUUID: trigger.peripheralUUID,
                                                   name: trigger.name, profiles: trigger.profiles)
        #endif
    }

    /// Surfaces actionable Bluetooth warnings/errors (bluetooth off, missing
    /// permission, unavailable, connection failure/timeout) while suppressing
    /// routine idle/ready/scanning status lines from the main list.
    static func statusAlertMessage(_ status: String) -> String? {
        let trimmed = status.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if trimmed == "点击扫描以请求蓝牙权限"
            || trimmed == "正在初始化蓝牙"
            || trimmed == "蓝牙已就绪，请点击扫描"
            || trimmed.hasPrefix("正在扫描") {
            return nil
        }
        return trimmed
    }

    static func isUnavailableState(_ state: String) -> Bool {
        state == "正在等待系统断开，暂不可重连" || state == "连接状态无法确认，暂不可用"
    }

    static func connectedSummary(for device: BLEDeviceStore.Device) -> String {
        var parts = [device.state]
        let capabilityCount = device.profiles.count + device.linkTools.count
        if capabilityCount > 0 {
            parts.append("\(capabilityCount) 项能力")
        } else if device.state == "已连接" {
            parts.append("点按查看详情与授权")
        }
        return parts.joined(separator: " · ")
    }

    static func discoveredSubtitle(for device: BLEDeviceStore.Device) -> String {
        var parts: [String] = []
        if Self.isPriorityBoardName(device.name) {
            parts.append("Link 硬件")
        } else if !device.profiles.isEmpty || !device.linkTools.isEmpty {
            parts.append("\(device.profiles.count + device.linkTools.count) 项能力")
        }
        if let signal = signalLabel(rssi: device.rssi) {
            parts.append(signal)
        } else if parts.isEmpty {
            parts.append("未连接")
        }
        return parts.joined(separator: " · ")
    }

    static func signalLabel(rssi: Int) -> String? {
        guard rssi != 0, rssi != 127 else { return nil }
        let strength: String
        if rssi >= -60 { strength = "信号强" }
        else if rssi >= -78 { strength = "信号中" }
        else { strength = "信号弱" }
        return "\(strength) (\(rssi) dBm)"
    }

    static func signalSymbol(rssi: Int) -> String {
        guard rssi != 0, rssi != 127 else { return "antenna.radiowaves.left.and.right" }
        if rssi >= -60 { return "wifi" }
        if rssi >= -78 { return "dot.radiowaves.left.and.right" }
        return "wifi.exclamationmark"
    }
}

// MARK: - Level 2: Device Detail & Authorization

@MainActor
private struct BluetoothDeviceDetailPage: View {
    let deviceID: UUID
    let store: BLEDeviceStore
    let onGrant: (_ read: Bool?, _ alert: Bool?) -> Void

    @State private var message = ""
    @State private var showDiagnostics = false
    #if PDSH_ENABLE_DEVICE_TASKS
    @State private var taskManager = DeviceTaskManager.shared
    #endif

    private var device: BLEDeviceStore.Device? {
        store.devices.first(where: { $0.id == deviceID })
    }

    var body: some View {
        List {
            if let device {
                if BluetoothDevicesPage.isUnavailableState(device.state) {
                    unavailableSection(device)
                } else if device.state == "未连接" {
                    disconnectedSection(device)
                } else {
                    overviewSection(device)
                    if !message.isEmpty {
                        Section("操作结果") {
                            Text(message)
                                .font(.footnote)
                                .foregroundStyle(HomeSpec.textPrimary)
                                .textSelection(.enabled)
                        }
                    }
                    authorizationSection(device)
                    if !device.profiles.isEmpty {
                        quickTestSection(device)
                    }
                    diagnosticsSection(device)
                    disconnectSection(device)
                }
            } else {
                Section {
                    Text("该设备已不在当前列表中，请返回蓝牙设备页重新扫描。")
                        .font(.footnote)
                        .foregroundStyle(HomeSpec.textSecondary)
                }
            }
        }
        .homeGroupedList()
        .navigationTitle(device?.name ?? "设备详情")
        .navigationBarTitleDisplayMode(.inline)
        .trackDebugPage("bluetooth_device_detail_page")
    }

    private func unavailableSection(_ device: BLEDeviceStore.Device) -> some View {
        Section("当前状态") {
            Text(device.state)
                .foregroundStyle(NativeParityTokens.warning)
                .accessibilityIdentifier("ble-device-unavailable-\(device.id.uuidString)")
            Text("RSSI \(device.rssi)")
                .font(.footnote)
                .foregroundStyle(HomeSpec.textSecondary)
        }
    }

    private func disconnectedSection(_ device: BLEDeviceStore.Device) -> some View {
        Section("当前状态") {
            HStack {
                Text("状态")
                Spacer()
                Text(device.state).foregroundStyle(HomeSpec.textSecondary)
            }
            if let signal = BluetoothDevicesPage.signalLabel(rssi: device.rssi) {
                HStack {
                    Text("信号")
                    Spacer()
                    Text(signal).foregroundStyle(HomeSpec.textSecondary)
                }
            }
            Button("连接并发现设备能力") {
                store.connect(device.id)
            }
            .accessibilityIdentifier("ble-device-connect-\(device.id.uuidString)")
        }
    }

    private func overviewSection(_ device: BLEDeviceStore.Device) -> some View {
        Section {
            HStack(spacing: 12) {
                Circle()
                    .fill(device.state == "已连接" ? HomeSpec.success : NativeParityTokens.warning)
                    .frame(width: 10, height: 10)
                VStack(alignment: .leading, spacing: 2) {
                    Text(device.state)
                        .font(.system(size: HomeSpec.bodySize, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    if let signal = BluetoothDevicesPage.signalLabel(rssi: device.rssi) {
                        Text(signal)
                            .font(.caption)
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                }
                Spacer(minLength: 0)
            }
            // device-panel.md §1: a device that did not negotiate PDSH
            // Tools v1 has no panel. There is no placeholder page either.
            if !device.linkTools.isEmpty {
                NavigationLink {
                    DeviceEntryPage(device: device, store: store)
                } label: {
                    Label(DeviceAppsPageModel.isDeviceAppTarget(tools: device.linkTools) ? "打开设备应用" : "打开设备面板",
                          systemImage: "slider.horizontal.3")
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                }
                .accessibilityIdentifier("ble-device-panel-\(device.id.uuidString)")
            }
        }
    }

    private func authorizationSection(_ device: BLEDeviceStore.Device) -> some View {
        Section {
            Toggle("允许读取标准数据", isOn: Binding(get: {
                store.devices.first(where: { $0.id == device.id })?.allowRead ?? false
            }, set: { onGrant($0, nil) }))
            .accessibilityIdentifier("ble-device-grant-read-\(device.id.uuidString)")

            if device.profiles.contains(.alert) {
                Toggle("允许提醒控制（蜂鸣 / 震动）", isOn: Binding(get: {
                    store.devices.first(where: { $0.id == device.id })?.allowAlert ?? false
                }, set: { onGrant(nil, $0) }))
                .accessibilityIdentifier("ble-device-grant-alert-\(device.id.uuidString)")
            }

            ForEach(device.linkTools, id: \.self) { name in
                Toggle("允许工具：\(name)", isOn: Binding(get: {
                    store.devices.first(where: { $0.id == device.id })?.grantedTools.contains(name) ?? false
                }, set: { store.grantLinkTool(device.id, name: name, enabled: $0) }))
                .accessibilityIdentifier("ble-device-link-\(name)-\(device.id.uuidString)")
            }

            if device.linkTools.contains("home.http") {
                VStack(alignment: .leading, spacing: 6) {
                    TextField("允许的家居地址：http://192.168.1.50:8123", text: Binding(get: {
                        store.devices.first(where: { $0.id == device.id })?.homeOrigins ?? ""
                    }, set: { store.setHomeOrigins(device.id, text: $0) }))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    Text("只允许填写明确的私网 IP 与端口，多个地址用空格分隔。设备固件也必须允许该地址。HTTP 不跟随跳转。")
                        .font(.caption)
                        .foregroundStyle(HomeSpec.textSecondary)
                }
            }

            if device.profiles.isEmpty && device.linkTools.isEmpty {
                Text("尚未发现可用标准能力；厂商私有服务需要专用适配器。")
                    .font(.footnote)
                    .foregroundStyle(HomeSpec.textSecondary)
            }
        } header: {
            Text("Agent 能力与工具授权")
        } footer: {
            VStack(alignment: .leading, spacing: 4) {
                Text("你连接的设备默认允许 Agent 使用全部能力；关闭某个开关即撤销并记住，断开连接后不再自动重连。")
                    .accessibilityIdentifier("ble-device-reauthorize-\(device.id.uuidString)")
                Text("只在此页主动扫描。选择设备后发现标准服务；每次连接需单独授权 Agent 读取或提醒控制。设备名称和系统标识不代表已验证身份。")
            }
        }
    }

    private func quickTestSection(_ device: BLEDeviceStore.Device) -> some View {
        Section("快捷读取与提醒测试") {
            ForEach(device.profiles.filter { $0 != .alert }, id: \.self) { profile in
                VStack(alignment: .leading, spacing: 4) {
                    Button("读取 \(profile.rawValue)") {
                        Task {
                            do { message = try await store.read(device.id, profile: profile) }
                            catch { message = error.localizedDescription }
                        }
                    }
                    .disabled(!device.allowRead)
                    .accessibilityIdentifier("ble-device-read-\(profile.rawValue)-\(device.id.uuidString)")
                    if let value = device.readings[profile.rawValue] {
                        Text(value)
                            .font(.caption)
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                }
            }
            if device.profiles.contains(.alert) {
                ForEach(0...2, id: \.self) { level in
                    Button(["停止提醒", "轻度提醒", "高度提醒"][level]) {
                        do { message = try store.alert(device.id, level: level) }
                        catch { message = error.localizedDescription }
                    }
                    .disabled(!device.allowAlert)
                    .accessibilityIdentifier("ble-device-alert-\(level)-\(device.id.uuidString)")
                }
            }
        }
    }

    private func diagnosticsSection(_ device: BLEDeviceStore.Device) -> some View {
        Section {
            #if PDSH_ENABLE_DEVICE_TASKS
            if !device.identityError.isEmpty {
                Text(device.identityError)
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("ble-device-identity-error-\(device.id.uuidString)")
            }
            #endif
            DisclosureGroup("高级与诊断", isExpanded: $showDiagnostics) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("外设 UUID")
                        .font(.caption)
                        .foregroundStyle(HomeSpec.textTertiary)
                    Text(device.id.uuidString)
                        .font(.caption.monospaced())
                        .foregroundStyle(HomeSpec.textSecondary)
                        .textSelection(.enabled)
                }
                if !device.linkIdentity.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("设备 ID")
                            .font(.caption)
                            .foregroundStyle(HomeSpec.textTertiary)
                        Text(device.linkIdentity)
                            .font(.caption.monospaced())
                            .foregroundStyle(HomeSpec.textSecondary)
                            .textSelection(.enabled)
                    }
                }
                HStack {
                    Text("Link 状态")
                        .font(.footnote)
                    Spacer()
                    Text(device.linkState)
                        .font(.footnote)
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                #if PDSH_ENABLE_DEVICE_TASKS
                if !device.pendingIdentity.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("实验性身份指纹：记录指纹不会开启设备派任务；蓝牙任务授权目前不可用。")
                            .font(.footnote)
                            .foregroundStyle(HomeSpec.textSecondary)
                        Text(device.pendingIdentity)
                            .font(.caption.monospaced())
                            .textSelection(.enabled)
                        Button("记录此实验性指纹") { store.trustPendingIdentity(device.id) }
                    }
                }
                SecureDeviceControls(device: device)
                if device.supportsDeviceTasks {
                    let key = DeviceTaskManager.bleKey(device.id)
                    Toggle("允许设备向手机派任务", isOn: Binding(get: { taskManager.isActive(key) }, set: { enabled in
                        Task { if enabled { await taskManager.startBLE(device.id) } else { await taskManager.stop(key) } }
                    }))
                    Text("仅当前连接和前台有效，设备只能提交文字任务并接收最终答复。")
                        .font(.footnote)
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                #endif
                if !device.events.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("连接日志")
                            .font(.caption)
                            .foregroundStyle(HomeSpec.textTertiary)
                        ForEach(Array(device.events.enumerated()), id: \.offset) { _, event in
                            Text(event)
                                .font(.caption.monospaced())
                                .foregroundStyle(HomeSpec.textSecondary)
                                .textSelection(.enabled)
                        }
                    }
                }
            }
            .accessibilityIdentifier("ble-device-diagnostics-\(device.id.uuidString)")
        }
    }

    private func disconnectSection(_ device: BLEDeviceStore.Device) -> some View {
        Section {
            Button("断开连接", role: .destructive) {
                store.forgetAndDisconnect(device.id)
            }
            .accessibilityIdentifier("ble-device-disconnect-\(device.id.uuidString)")
        }
    }
}
