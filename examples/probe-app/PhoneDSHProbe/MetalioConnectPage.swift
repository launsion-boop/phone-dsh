// SPDX-License-Identifier: MIT
// Metalio E-Ink LAN connection, pairing, and device management SwiftUI views.
import Foundation
import PhoneDSHBot
import PhoneDSHLAN
import SwiftUI
import UIKit

/// Minimalist Metalio E-Ink hardware glyph matching the v2 connection design.
struct MetalioHardwareGlyph: View {
    var connected: Bool = false
    var size: CGFloat = 38

    var body: some View {
        let corner = size * 0.29
        let bodyW = size * 0.44
        let bodyH = size * 0.58
        let screenW = bodyW * 0.66
        let screenH = bodyH * 0.58
        ZStack {
            RoundedRectangle(cornerRadius: corner, style: .continuous)
                .fill(HomeSpec.page)
            RoundedRectangle(cornerRadius: corner, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 1)
            ZStack {
                RoundedRectangle(cornerRadius: 3.5, style: .continuous)
                    .strokeBorder(HomeSpec.textPrimary, lineWidth: 1.5)
                    .frame(width: bodyW, height: bodyH)
                VStack(spacing: 2.5) {
                    RoundedRectangle(cornerRadius: 1.5, style: .continuous)
                        .strokeBorder(HomeSpec.textPrimary.opacity(0.6), lineWidth: 1.1)
                        .frame(width: screenW, height: screenH)
                    HStack(spacing: 3) {
                        Circle()
                            .fill(connected ? HomeSpec.success : NativeParityTokens.warning)
                            .frame(width: 3, height: 3)
                        Capsule()
                            .fill(HomeSpec.textPrimary.opacity(0.5))
                            .frame(width: screenW * 0.45, height: 1.4)
                    }
                }
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

/// Discover-tab entry row pushing `MetalioConnectPage` (`ConnectorsPage.swift`).
@MainActor
struct MetalioDiscoverShortcut: View {
    var includeSection: Bool = true
    @State private var model = MetalioTransferModel.shared

    var body: some View {
        if includeSection {
            Section {
                rowLink
            } header: {
                Text(NativeText("智能硬件", "Smart hardware"))
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .textCase(nil)
            }
        } else {
            rowLink
        }
    }

    private var rowLink: some View {
        NavigationLink {
            MetalioConnectPage()
        } label: {
            HStack(spacing: 12) {
                MetalioHardwareGlyph(connected: isOnline, size: 34)
                VStack(alignment: .leading, spacing: 2) {
                    Text(NativeText("Metalio 墨水屏", "Metalio E-Ink"))
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(subtitle)
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                HStack(spacing: 6) {
                    if isOnline {
                        Circle()
                            .fill(HomeSpec.success)
                            .frame(width: 7, height: 7)
                    }
                    Text(statusText)
                        .font(.system(size: 13, weight: isOnline ? .medium : .regular))
                        .foregroundStyle(isOnline ? HomeSpec.textSecondary : HomeSpec.textPlaceholder)
                }
            }
            .padding(.vertical, 6)
        }
        .accessibilityIdentifier("discover-metalio-connect")
    }

    private var isOnline: Bool {
        if let host = model.activeHost, !host.isEmpty { return true }
        return false
    }

    private var subtitle: String {
        if let host = model.activeHost, !host.isEmpty {
            return host
        }
        if let entry = model.enrolledOpenDeviceEntries.first {
            return entry.host
        }
        return NativeText("局域网免扫码配对与原生应用", "Zero-QR LAN pairing & native apps")
    }

    private var statusText: String {
        if isOnline {
            return NativeText("已连接", "Connected")
        }
        if !model.enrolledOpenDeviceEntries.isEmpty {
            return NativeText("已配对", "Paired")
        }
        return NativeText("去连接", "Connect")
    }
}

typealias MetalioConnectView = MetalioConnectPage

/// The manual LAN address entry — the one screen for "auto-discovery cannot see
/// my Metalio".
///
/// It is presented **in place**: the Discover guide page shows it as its own
/// sheet instead of pushing a second page (`用户：为什么要进到一个新的页面？它在当前页面拉起就可以了`),
/// and `MetalioConnectPage`'s toolbar menu shows the same view. One input, one
/// validation, one pairing turn, one success path — everywhere.
@MainActor
struct MetalioManualAddressSheet: View {
    /// Pre-filled address, e.g. `metalio-000001.local` or `host:port`.
    var initialAddress: String = ""
    /// Called once pairing enrolled the device and selected its dedicated Bot.
    /// The presenting page closes its own sheet here.
    var onConnectedToBot: (() -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var model = MetalioTransferModel.shared
    @State private var addressInput = ""
    @State private var addressError = ""
    @State private var phase: Phase = .idle
    @State private var target: Target?
    @State private var startedAt = Date()

    private struct Target: Equatable {
        let name: String
        let host: String
        let port: Int
    }

    private enum Phase: Equatable {
        case idle
        case pairing
        case approved
        case failed(String)
    }

    var body: some View {
        VStack(spacing: 14) {
            VStack(spacing: 4) {
                Text(NativeText("手动输入地址", "Enter LAN Address"))
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(NativeText("当局域网无法自动发现设备时使用", "Use when LAN auto-discovery cannot find Metalio"))
                    .font(.system(size: 13))
                    .foregroundStyle(HomeSpec.textPlaceholder)
            }
            .padding(.top, 8)

            switch phase {
            case .idle, .failed:
                editor
            case .pairing, .approved:
                progress
            }

            Spacer(minLength: 4)
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 14)
        .background(HomeSpec.surface.ignoresSafeArea())
        .accessibilityIdentifier("metalio.manual.sheet")
        .onAppear {
            if addressInput.isEmpty {
                addressInput = initialAddress.isEmpty
                    ? (model.lastHost.isEmpty ? "metalio-" : model.lastHost)
                    : initialAddress
            }
            DebugTelemetry.action("metalio_lan", "manual_sheet_open", fields: [
                "prefilled": addressInput.isEmpty ? "false" : "true",
                "input": DebugTelemetry.text(addressInput, maxChars: 60),
            ])
        }
        .onDisappear {
            // A swipe-down mid-turn must not leave the polling loop running.
            if phase != .approved { model.cancelLanPairing() }
        }
        .trackDebugPage("metalio_manual_address_sheet")
    }

    // MARK: - Editor

    private var editor: some View {
        VStack(spacing: 12) {
            TextField("metalio-000001.local", text: $addressInput)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled(true)
                .font(.system(size: 14.5, design: .monospaced))
                .padding(.horizontal, 14)
                .frame(height: 44)
                .background(HomeSpec.page, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .strokeBorder(HomeSpec.borderList, lineWidth: 1)
                )
                .submitLabel(.go)
                .onSubmit { submit() }
                .accessibilityIdentifier("metalio.connect.manualAddressField")

            if case .failed(let message) = phase {
                errorText(message)
            } else if !addressError.isEmpty {
                errorText(addressError)
            }

            HStack(spacing: 10) {
                Button {
                    model.cancelLanPairing()
                    DebugTelemetry.action("metalio_lan", "manual_cancel", fields: ["phase": "editor"])
                    dismiss()
                } label: {
                    Text(NativeText("取消", "Cancel"))
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("metalio.connect.manualCancel")

                Button {
                    submit()
                } label: {
                    Text(NativeText("发起配对", "Start Pairing"))
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(trimmedInput.isEmpty)
                .accessibilityIdentifier("metalio.connect.manualSubmit")
            }
        }
    }

    private func errorText(_ message: String) -> some View {
        Text(message)
            .font(.system(size: 12.5))
            .foregroundStyle(NativeParityTokens.error)
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
    }

    // MARK: - Pairing turn (confirmed on the device itself)

    @ViewBuilder
    private var progress: some View {
        if phase == .approved {
            VStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(HomeSpec.success.opacity(0.14))
                        .frame(width: 48, height: 48)
                    Image(systemName: "checkmark")
                        .font(.system(size: 22, weight: .bold))
                        .foregroundStyle(HomeSpec.success)
                }
                Text(NativeText("配对成功", "Paired"))
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(NativeText("正在进入墨水屏对话…", "Opening the Metalio chat…"))
                    .font(.system(size: 13))
                    .foregroundStyle(HomeSpec.textPlaceholder)
            }
            .padding(.vertical, 12)
            .frame(maxWidth: .infinity)
        } else {
            VStack(spacing: 12) {
                VStack(spacing: 6) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .fill(Color(.secondarySystemBackground))
                            .frame(width: 44, height: 44)
                        Image(systemName: "checkmark.shield")
                            .font(.system(size: 20, weight: .semibold))
                            .foregroundStyle(Color.accentColor)
                    }
                    Text(NativeText("在墨水屏上允许", "Approve on Metalio"))
                        .font(.system(size: 17, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    if let target {
                        Text("\(target.host):\(target.port)")
                            .font(.system(size: 12.5, design: .monospaced))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                            .lineLimit(1)
                    }
                }

                Text(NativeText(
                    "墨水屏会显示这台手机的名称与来源 IP，请在设备上点「允许」",
                    "Metalio shows this phone's name and source IP; tap \"Allow\" on the device"
                ))
                .font(.system(size: 14))
                .foregroundStyle(HomeSpec.textPrimary)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                .accessibilityIdentifier("metalio.connect.lanPairingWaiting")

                HStack(spacing: 7) {
                    ProgressView().controlSize(.small)
                    Text(model.pairingStatusText.isEmpty
                         ? NativeText("正在发起配对…", "Starting pairing…")
                         : model.pairingStatusText)
                        .font(.system(size: 12.5))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Button {
                    model.cancelLanPairing()
                    target = nil
                    phase = .idle
                    DebugTelemetry.action("metalio_lan", "manual_cancel", fields: ["phase": "pairing"])
                } label: {
                    Text(NativeText("取消", "Cancel"))
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("metalio.connect.lanPairingCancel")
            }
        }
    }

    // MARK: - Actions

    private var trimmedInput: String {
        addressInput.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func submit() {
        guard let parsed = MetalioTransferModel.parseManualAddress(addressInput) else {
            addressError = NativeText(
                "请输入有效的局域网主机名（如 metalio-000001.local）",
                "Enter a valid LAN hostname (e.g. metalio-000001.local)"
            )
            DebugTelemetry.result("metalio_lan", "manual_submit", ok: false, error: "parse",
                                  fields: ["input": DebugTelemetry.text(addressInput, maxChars: 60)])
            return
        }
        addressError = ""
        let next = Target(name: MetalioTransferModel.defaultDeviceName,
                          host: parsed.host, port: parsed.port)
        target = next
        phase = .pairing
        startedAt = Date()
        DebugTelemetry.action("metalio_lan", "manual_submit", fields: [
            "host": next.host,
            "port": next.port,
        ])
        Task { @MainActor in
            let ok = await model.startLanPairing(host: next.host, port: next.port)
            let elapsed = DebugTelemetry.ms(since: startedAt)
            guard target == next else { return }
            if ok {
                phase = .approved
                DebugTelemetry.result("metalio_lan", "manual_pair", ok: true, durationMs: elapsed,
                                      fields: ["host": next.host, "port": next.port])
                try? await Task.sleep(for: .milliseconds(700))
                finish()
            } else {
                let reason = model.errorText.isEmpty
                    ? NativeText("未能完成配对，请重试", "Pairing did not complete. Please try again.")
                    : model.errorText
                phase = .failed(reason)
                DebugTelemetry.result("metalio_lan", "manual_pair", ok: false, durationMs: elapsed,
                                      error: reason, fields: ["host": next.host, "port": next.port])
            }
        }
    }

    private func finish() {
        onConnectedToBot?()
        dismiss()
    }
}

/// Clean v2 connection & device management page for Metalio E-Ink:
/// - "我的墨水屏" (bound devices, hidden when empty): `[ⓘ] [去对话 / 连接]`
/// - "附近的设备" (auto LAN discovery, excludes bound devices): `[配对]`
/// - Focused bottom sheets for on-device tap pairing, device details (`ⓘ`), and manual LAN address (`···`).
@MainActor
struct MetalioConnectPage: View {
    var autoLaunchQRScanner: Bool = false
    var onConnectedToBot: (() -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var model = MetalioTransferModel.shared
    @State private var lanDiscovery = LANDeviceDiscovery()

    @State private var pairingTarget: MetalioPairingTarget?
    @State private var pairingPhase: MetalioPairingSheetPhase = .starting
    @State private var detailDevice: MetalioBoundDeviceItem?
    @State private var showManualSheet = false
    @State private var showHelpAlert = false
    @State private var manualAddressInput: String = ""
    @State private var connectingDeviceID: String?
    @State private var pageErrorText: String = ""

    private struct MetalioBoundDeviceItem: Identifiable, Equatable {
        let id: String
        let url: String?
        let host: String
        let port: Int
        let name: String
        let isOnline: Bool
        let isStock: Bool
    }

    private struct MetalioPairingTarget: Identifiable, Equatable {
        let id = UUID()
        let name: String
        let host: String
        let port: Int
    }

    private enum MetalioPairingSheetPhase: Equatable {
        case starting
        case waiting
        case approved
        case failed(String)
    }

    var body: some View {
        List {
            if !boundDevices.isEmpty {
                myDevicesSection
            }
            nearbyDevicesSection
        }
        .homeGroupedList()
        .listSectionSpacing(18)
        .navigationTitle(NativeText("Metalio 墨水屏", "Metalio E-Ink"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button {
                        if manualAddressInput.isEmpty {
                            manualAddressInput = model.lastHost.isEmpty ? "metalio-" : model.lastHost
                        }
                        showManualSheet = true
                        DebugTelemetry.action("metalio_connect", "menu_manual_address")
                    } label: {
                        Label(
                            NativeText("手动输入局域网地址", "Enter LAN address"),
                            systemImage: "keyboard"
                        )
                    }
                    .accessibilityIdentifier("metalio.connect.menu.manual")

                    Button {
                        showHelpAlert = true
                    } label: {
                        Label(
                            NativeText("连接说明", "Connection help"),
                            systemImage: "info.circle"
                        )
                    }
                    .accessibilityIdentifier("metalio.connect.menu.help")
                } label: {
                    Image(systemName: "ellipsis.circle")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                .accessibilityIdentifier("metalio.connect.moreMenu")
            }
        }
        .alert(NativeText("连接说明", "Connection Help"), isPresented: $showHelpAlert) {
            Button(NativeText("知道了", "Got it"), role: .cancel) {}
        } message: {
            Text(NativeText(
                "确保墨水屏已开机并与手机连接同一 Wi-Fi，无需打开墨水屏的传输页面，本页会自动发现附近的设备。",
                "Make sure Metalio is powered on and on the same Wi-Fi network as your phone — no need to open its transfer screen."
            ))
        }
        .sheet(item: $pairingTarget, onDismiss: {
            if pairingPhase != .approved {
                model.cancelLanPairing()
            }
            pairingPhase = .starting
        }) { target in
            pairingSheetContent(target: target)
                .presentationDetents([.medium])
                .presentationDragIndicator(.visible)
        }
        .sheet(item: $detailDevice) { item in
            MetalioDeviceDetailSheet(
                name: item.name,
                host: item.host,
                isOnline: item.isOnline,
                isStock: item.isStock,
                firmwareLabel: firmwareLabel(for: item),
                snapshot: snapshot(for: item),
                onConnect: {
                    detailDevice = nil
                    Task { await reconnectBoundDevice(item) }
                },
                onDisconnect: {
                    model.disconnect(clearingSavedHost: false)
                    detailDevice = nil
                },
                onForget: {
                    if let url = item.url {
                        model.forgetOpenDevice(urlString: url)
                    } else {
                        model.disconnect(clearingSavedHost: true)
                    }
                    detailDevice = nil
                }
            )
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
        .sheet(isPresented: $showManualSheet) {
            MetalioManualAddressSheet(
                initialAddress: manualAddressInput,
                onConnectedToBot: {
                    pageErrorText = ""
                    navigateToBotChat()
                }
            )
            .presentationDetents([.height(280), .medium])
            .presentationDragIndicator(.visible)
        }
        .onAppear {
            if !lanDiscovery.scanning {
                lanDiscovery.start()
            }
        }
        .onDisappear {
            lanDiscovery.stop()
            model.cancelLanPairing()
        }
        .trackDebugPage("metalio_connect_page")
    }

    // MARK: - Bound & Nearby Data Sources (Zero Duplication)

    private var boundDevices: [MetalioBoundDeviceItem] {
        let activeURL = model.activeOpenDeviceURL
        let activeEndpoint = activeURL.flatMap { LANGrantTrigger.endpoint(forURL: $0) }
        var items: [MetalioBoundDeviceItem] = model.enrolledOpenDeviceEntries.map { entry in
            let online = (entry.url == activeURL) || (activeEndpoint != nil && entry.endpoint == activeEndpoint)
            let displayName: String = {
                if online, let title = model.openDeviceMeta?.title.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty {
                    return title
                }
                if let discovered = lanDiscovery.candidates.first(where: {
                    ($0.url.host?.lowercased() ?? "") == entry.host.lowercased()
                }) {
                    return discovered.name
                }
                return MetalioTransferModel.defaultDeviceName
            }()
            return MetalioBoundDeviceItem(
                id: "od:\(entry.host.lowercased()):\(entry.port)",
                url: entry.url,
                host: entry.host,
                port: entry.port,
                name: displayName,
                isOnline: online,
                isStock: false
            )
        }
        if case .stock(let stockHost) = model.activeMode {
            items.insert(
                MetalioBoundDeviceItem(
                    id: "stock:\(stockHost.lowercased())",
                    url: nil,
                    host: stockHost,
                    port: 80,
                    name: MetalioTransferModel.defaultDeviceName,
                    isOnline: true,
                    isStock: true
                ),
                at: 0
            )
        }
        return items
    }

    private var nearbyUnboundCandidates: [LANDeviceCandidate] {
        let boundHosts = Set(boundDevices.map { $0.host.lowercased() })
        return lanDiscovery.candidates
            .filter { candidate in
                guard Self.looksLikeMetalio(candidate) else { return false }
                let host = (candidate.url.host ?? "").lowercased()
                guard !host.isEmpty else { return false }
                if boundHosts.contains(host) { return false }
                if model.hasEnrolledCredentials(forURL: candidate.url.absoluteString) { return false }
                return true
            }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    private static func looksLikeMetalio(_ candidate: LANDeviceCandidate) -> Bool {
        let host = candidate.url.host?.lowercased() ?? ""
        let name = candidate.name.lowercased()
        return host.hasPrefix("metalio-") || host.contains("metalio") || name.contains("metalio")
    }

    private static func displayEndpoint(_ url: URL) -> String {
        let host = url.host ?? url.absoluteString
        if let port = url.port, port != 443 {
            return "\(host):\(port)"
        }
        return host
    }

    private func firmwareLabel(for item: MetalioBoundDeviceItem) -> String? {
        guard item.isOnline, let meta = model.openDeviceMeta else { return nil }
        if meta.fwVersion.isEmpty { return meta.chip }
        return "\(meta.chip) · v\(meta.fwVersion)"
    }

    private func snapshot(for item: MetalioBoundDeviceItem) -> MetalioDeviceSnapshot? {
        guard item.isOnline else { return nil }
        return model.snapshot
    }

    // MARK: - Section 1: My Bound Metalio Devices

    private var myDevicesSection: some View {
        Section {
            ForEach(boundDevices) { item in
                HStack(spacing: 12) {
                    MetalioHardwareGlyph(connected: item.isOnline, size: 38)

                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.name)
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)

                        HStack(spacing: 5) {
                            if item.isOnline {
                                Circle()
                                    .fill(HomeSpec.success)
                                    .frame(width: 7, height: 7)
                                Text(NativeText("已连接", "Connected"))
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(HomeSpec.textSecondary)
                            } else {
                                Text(NativeText("未连接", "Disconnected"))
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(HomeSpec.textPlaceholder)
                            }
                        }
                    }

                    Spacer(minLength: 8)

                    HStack(spacing: 6) {
                        Button {
                            detailDevice = item
                        } label: {
                            Image(systemName: "info.circle")
                                .font(.system(size: 17, weight: .regular))
                                .foregroundStyle(HomeSpec.textPlaceholder)
                                .frame(width: 30, height: 30)
                                .contentShape(Circle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(NativeText("设备详情", "Device details"))
                        .accessibilityIdentifier("metalio.connect.info.\(item.host)")

                        if item.isOnline {
                            Button {
                                Task { await openBotChat(for: item) }
                            } label: {
                                Text(NativeText("去对话", "Chat"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                    .padding(.horizontal, 13)
                                    .frame(height: 31)
                                    .background(HomeSpec.userBubble, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("metalio.connect.chat.\(item.host)")
                        } else if connectingDeviceID == item.id {
                            ProgressView()
                                .tint(HomeSpec.primaryButtonInk)
                                .controlSize(.small)
                                .padding(.horizontal, 13)
                                .frame(height: 31)
                                .background(HomeSpec.primaryButton, in: Capsule())
                                .accessibilityIdentifier("metalio.connect.reconnect.\(item.host)")
                        } else {
                            Button {
                                Task { await reconnectBoundDevice(item) }
                            } label: {
                                Text(NativeText("连接", "Connect"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(HomeSpec.primaryButtonInk)
                                    .padding(.horizontal, 13)
                                    .frame(height: 31)
                                    .background(HomeSpec.primaryButton, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .disabled(connectingDeviceID != nil || model.isPairing)
                            .accessibilityIdentifier("metalio.connect.reconnect.\(item.host)")
                        }
                    }
                }
                .padding(.vertical, 4)
            }
        } header: {
            Text(NativeText("我的墨水屏", "My Metalio"))
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(HomeSpec.textPlaceholder)
                .textCase(nil)
        }
    }

    // MARK: - Section 2: Nearby Unbound Devices

    private var nearbyDevicesSection: some View {
        Section {
            if nearbyUnboundCandidates.isEmpty {
                VStack(spacing: 6) {
                    HStack(spacing: 8) {
                        if lanDiscovery.scanning {
                            ProgressView()
                                .controlSize(.small)
                            Text(NativeText("正在搜索局域网内的墨水屏…", "Searching for Metalio on Wi-Fi…"))
                                .font(.system(size: 14, weight: .medium))
                                .foregroundStyle(HomeSpec.textSecondary)
                        } else {
                            Text(NativeText("未发现附近的墨水屏", "No nearby Metalio found"))
                                .font(.system(size: 14, weight: .medium))
                                .foregroundStyle(HomeSpec.textSecondary)
                        }
                    }
                    Text(NativeText(
                        "请确保墨水屏已开机，并与手机连接同一 Wi-Fi",
                        "Make sure Metalio is powered on and on the same Wi-Fi network"
                    ))
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
            } else {
                ForEach(nearbyUnboundCandidates) { candidate in
                    let host = candidate.url.host ?? ""
                    let port = candidate.url.port ?? 443
                    HStack(spacing: 12) {
                        MetalioHardwareGlyph(connected: false, size: 38)

                        VStack(alignment: .leading, spacing: 2) {
                            Text(candidate.name)
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .lineLimit(1)
                            Text(Self.displayEndpoint(candidate.url))
                                .font(.system(size: 12, design: .monospaced))
                                .foregroundStyle(HomeSpec.textPlaceholder)
                                .lineLimit(1)
                        }

                        Spacer(minLength: 8)

                        Button {
                            beginPairing(name: candidate.name, host: host, port: port)
                        } label: {
                            Text(NativeText("配对", "Pair"))
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(HomeSpec.primaryButtonInk)
                                .padding(.horizontal, 14)
                                .frame(height: 31)
                                .background(HomeSpec.primaryButton, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .disabled(host.isEmpty || model.isPairing || connectingDeviceID != nil)
                        .accessibilityIdentifier("metalio.connect.pair.\(host)")
                    }
                    .padding(.vertical, 4)
                }
            }

            if !pageErrorText.isEmpty {
                Text(pageErrorText)
                    .font(.system(size: 13))
                    .foregroundStyle(NativeParityTokens.error)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.vertical, 2)
            }
        } header: {
            HStack {
                Text(NativeText("附近的设备", "Nearby devices"))
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .textCase(nil)
                Spacer()
                if lanDiscovery.scanning {
                    HStack(spacing: 5) {
                        ProgressView()
                            .controlSize(.mini)
                        Text(NativeText("扫描中", "Scanning"))
                            .font(.system(size: 12.5, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .textCase(nil)
                    }
                } else {
                    Button {
                        pageErrorText = ""
                        lanDiscovery.start()
                    } label: {
                        Text(NativeText("重新扫描", "Rescan"))
                            .font(.system(size: 12.5, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .textCase(nil)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.rescan")
                }
            }
        }
    }

    // MARK: - Sheet 1: Focused 6-Digit Pairing Sheet

    @ViewBuilder
    private func pairingSheetContent(target: MetalioPairingTarget) -> some View {
        VStack(spacing: 16) {
            Spacer(minLength: 4)

            if pairingPhase == .approved {
                VStack(spacing: 10) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .fill(HomeSpec.success.opacity(0.14))
                            .frame(width: 48, height: 48)
                        Image(systemName: "checkmark")
                            .font(.system(size: 22, weight: .bold))
                            .foregroundStyle(HomeSpec.success)
                    }
                    Text(NativeText("配对成功", "Paired"))
                        .font(.system(size: 18, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(NativeText("正在进入 \(target.name) 对话…", "Opening \(target.name) chat…"))
                        .font(.system(size: 13.5))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                }
                .padding(.vertical, 20)
            } else if case .failed(let message) = pairingPhase {
                VStack(spacing: 12) {
                    Text(NativeText("未完成配对", "Pairing Failed"))
                        .font(.system(size: 18, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(target.name)
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textPlaceholder)

                    Text(message)
                        .font(.system(size: 13.5))
                        .foregroundStyle(NativeParityTokens.error)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: .infinity)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 12)
                        .background(NativeParityTokens.error.opacity(0.08), in: RoundedRectangle(cornerRadius: 12, style: .continuous))

                    HStack(spacing: 10) {
                        Button {
                            pairingTarget = nil
                        } label: {
                            Text(NativeText("关闭", "Close"))
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(height: 44)
                                .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        }
                        .buttonStyle(.plain)

                        Button {
                            runPairing(for: target)
                        } label: {
                            Text(NativeText("重新配对", "Retry"))
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(HomeSpec.primaryButtonInk)
                                .frame(maxWidth: .infinity)
                                .frame(height: 44)
                                .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        }
                        .buttonStyle(.plain)
                    }
                    .padding(.top, 4)
                }
            } else {
                VStack(spacing: 14) {
                    VStack(spacing: 6) {
                        ZStack {
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .fill(Color(.secondarySystemBackground))
                                .frame(width: 44, height: 44)
                            Image(systemName: "checkmark.shield")
                                .font(.system(size: 20, weight: .semibold))
                                .foregroundStyle(Color.accentColor)
                        }
                        Text(NativeText("在墨水屏上允许", "Approve on Metalio"))
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(HomeSpec.textPrimary)
                        Text("\(target.name) · \(target.host)")
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                            .lineLimit(1)
                    }

                    if model.activePairing != nil {
                        Text(NativeText(
                            "墨水屏会显示这台手机的名称与来源 IP，请在设备上点「允许」",
                            "Metalio shows this phone's name and source IP; tap \"Allow\" on the device"
                        ))
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 16)
                        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .accessibilityIdentifier("metalio.connect.lanPairingWaiting")

                        HStack(spacing: 7) {
                            ProgressView()
                                .controlSize(.small)
                            Text(NativeText("等待墨水屏确认…", "Waiting for Metalio confirmation…"))
                                .font(.system(size: 12.5))
                                .foregroundStyle(HomeSpec.textPlaceholder)
                        }
                    } else {
                        VStack(spacing: 10) {
                            ProgressView()
                            Text(NativeText("正在发起配对…", "Starting pairing…"))
                                .font(.system(size: 13.5))
                                .foregroundStyle(HomeSpec.textSecondary)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 26)
                    }

                    Button {
                        model.cancelLanPairing()
                        pairingTarget = nil
                    } label: {
                        Text(NativeText("取消", "Cancel"))
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.lanPairingCancel")
                }
            }

            Spacer(minLength: 4)
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 16)
        .background(HomeSpec.surface.ignoresSafeArea())
        .accessibilityIdentifier("metalio.connect.lanPairingCard")
    }

    // MARK: - Actions

    private func beginPairing(name: String, host: String, port: Int) {
        pageErrorText = ""
        let target = MetalioPairingTarget(name: name, host: host, port: port)
        pairingTarget = target
        runPairing(for: target)
    }

    private func runPairing(for target: MetalioPairingTarget) {
        pairingPhase = .starting
        Task { @MainActor in
            let ok = await model.startLanPairing(host: target.host, port: target.port)
            guard pairingTarget?.id == target.id else { return }
            if ok {
                pairingPhase = .approved
                try? await Task.sleep(for: .milliseconds(700))
                pairingTarget = nil
                navigateToBotChat()
            } else {
                let reason = model.errorText.isEmpty
                    ? NativeText("未能完成配对，请重试", "Pairing did not complete. Please try again.")
                    : model.errorText
                pairingPhase = .failed(reason)
            }
        }
    }

    private func reconnectBoundDevice(_ item: MetalioBoundDeviceItem) async {
        pageErrorText = ""
        connectingDeviceID = item.id
        defer { connectingDeviceID = nil }
        do {
            let snap: MetalioDeviceSnapshot
            if let url = item.url {
                snap = try await model.connectEnrolledOpenDevice(urlString: url)
            } else {
                let outcome = await model.connect(host: item.host)
                switch outcome {
                case .success(let s): snap = s
                case .failure(let err): throw err
                }
            }
            let label = model.openDeviceMeta?.title
            let deviceID = model.openDeviceMeta?.deviceId
            if let botID = await DeviceBotRegistry.shared.ensureMetalioBot(
                host: snap.host,
                deviceID: deviceID,
                label: label
            ) {
                await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                navigateToBotChat()
            } else {
                pageErrorText = NativeText(
                    "无法打开设备对话，请稍后再试",
                    "Couldn't open the device chat. Please try again."
                )
            }
        } catch {
            pageErrorText = error.localizedDescription
        }
    }

    private func openBotChat(for item: MetalioBoundDeviceItem) async {
        let label = model.openDeviceMeta?.title ?? item.name
        let deviceID = model.openDeviceMeta?.deviceId
        if let botID = await DeviceBotRegistry.shared.ensureMetalioBot(
            host: item.host,
            deviceID: deviceID,
            label: label
        ) {
            await ChatModel.shared.botRuntime?.rosterModel.select(botID)
            navigateToBotChat()
        } else {
            pageErrorText = NativeText(
                "无法打开设备对话，请稍后再试",
                "Couldn't open the device chat. Please try again."
            )
        }
    }

    private func navigateToBotChat() {
        if let onConnectedToBot {
            onConnectedToBot()
            return
        }
        if let presented = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .flatMap(\.windows)
            .first(where: \.isKeyWindow)?
            .rootViewController?
            .presentedViewController {
            presented.dismiss(animated: true)
            return
        }
        dismiss()
    }
}

// MARK: - Sheet 2: Device Details (`ⓘ`)

private struct MetalioDeviceDetailSheet: View {
    let name: String
    let host: String
    let isOnline: Bool
    let isStock: Bool
    let firmwareLabel: String?
    let snapshot: MetalioDeviceSnapshot?
    let onConnect: () -> Void
    let onDisconnect: () -> Void
    let onForget: () -> Void

    @State private var confirmForget = false

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                VStack(spacing: 4) {
                    Text(name)
                        .font(.system(size: 18, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    HStack(spacing: 5) {
                        if isOnline {
                            Circle()
                                .fill(HomeSpec.success)
                                .frame(width: 7, height: 7)
                        }
                        Text(statusSummary)
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                    }
                }
                .padding(.top, 8)

                VStack(spacing: 0) {
                    detailRow(
                        label: NativeText("局域网地址", "LAN address"),
                        value: host,
                        monospaced: true
                    )

                    if let firmwareLabel {
                        Divider().padding(.leading, 14)
                        detailRow(
                            label: NativeText("固件版本", "Firmware"),
                            value: firmwareLabel,
                            monospaced: true
                        )
                    }

                    if let snapshot {
                        Divider().padding(.leading, 14)
                        detailRow(
                            label: NativeText("SD 卡剩余空间", "SD free space"),
                            value: snapshot.sdMounted
                                ? ByteCountFormatter.string(fromByteCount: Int64(snapshot.freeBytes), countStyle: .file)
                                : NativeText("未挂载", "Not mounted"),
                            monospaced: false
                        )

                        Divider().padding(.leading, 14)
                        VStack(alignment: .leading, spacing: 8) {
                            Text(String(
                                format: NativeText("已装应用（%d）", "Installed apps (%d)"),
                                snapshot.apps.count
                            ))
                            .font(.system(size: 13.5))
                            .foregroundStyle(HomeSpec.textSecondary)

                            if snapshot.apps.isEmpty {
                                Text(NativeText("暂无已安装应用", "No apps installed"))
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(HomeSpec.textPlaceholder)
                            } else {
                                MetalioAppChipGrid(names: snapshot.apps.map(\.name))
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(14)
                    }
                }
                .background(HomeSpec.page, in: RoundedRectangle(cornerRadius: 14, style: .continuous))

                if isOnline {
                    Button(action: onDisconnect) {
                        Text(NativeText("断开连接", "Disconnect"))
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.disconnect")
                } else {
                    Button(action: onConnect) {
                        Text(NativeText("立即连接", "Connect Now"))
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(HomeSpec.primaryButtonInk)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.detailConnect")
                }

                if confirmForget {
                    Button {
                        onForget()
                    } label: {
                        Text(NativeText("再次点击确认忘记此设备", "Tap again to forget this device"))
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(NativeParityTokens.error)
                            .frame(maxWidth: .infinity)
                            .frame(height: 38)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.forget")
                } else {
                    Button {
                        withAnimation(.easeInOut(duration: 0.15)) {
                            confirmForget = true
                        }
                    } label: {
                        Text(NativeText("忘记此设备", "Forget This Device"))
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(NativeParityTokens.error)
                            .frame(maxWidth: .infinity)
                            .frame(height: 38)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("metalio.connect.forget")
                }
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 14)
        }
        .background(HomeSpec.surface.ignoresSafeArea())
        .trackDebugPage("metalio_device_detail_sheet")
    }

    private var statusSummary: String {
        let state = isOnline ? NativeText("已连接", "Connected") : NativeText("未连接", "Disconnected")
        let link = isStock
            ? NativeText("无线传输", "Wi-Fi Transfer")
            : NativeText("本地加密通道", "Encrypted LAN")
        return "\(state) · \(link)"
    }

    private func detailRow(label: String, value: String, monospaced: Bool) -> some View {
        HStack(spacing: 12) {
            Text(label)
                .font(.system(size: 13.5))
                .foregroundStyle(HomeSpec.textSecondary)
            Spacer(minLength: 8)
            Text(verbatim: value)
                .font(monospaced ? .system(size: 12.5, design: .monospaced) : .system(size: 13.5, weight: .medium))
                .foregroundStyle(HomeSpec.textPrimary)
                .lineLimit(1)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 11)
    }
}

private struct MetalioAppChipGrid: View {
    let names: [String]
    private let columns = [GridItem(.adaptive(minimum: 74), spacing: 6, alignment: .leading)]

    var body: some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: 6) {
            ForEach(names, id: \.self) { appName in
                Text(appName)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .strokeBorder(HomeSpec.borderList, lineWidth: 1)
                    )
            }
        }
    }
}
