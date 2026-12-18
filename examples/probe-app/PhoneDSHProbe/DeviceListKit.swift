// SPDX-License-Identifier: MIT
// The device list pieces every device page shares: 发现 (hub and category
// pages), the TV page and Bot 信息. One row, one rescan button, one empty row.

import SwiftUI

/// Brand icon of a device kind (the same artwork as 发现's category rows).
struct DiscoverDeviceIcon: View {
    let device: DiscoverDevice
    let size: CGFloat

    var body: some View {
        HardwareAvatarView(spec: .forDiscoverDevice(device), size: size, circular: false)
            .accessibilityHidden(true)
    }
}

/// The trailing button of a [DiscoverDeviceRow].
enum DiscoverRowAction {
    /// 连接: black capsule. `busy` keeps the capsule's width and puts a spinner in it.
    case connect(busy: Bool, enabled: Bool, id: String, run: () -> Void)
    /// 对话: grey capsule.
    case chat(id: String, run: () -> Void)
    /// 取消: grey capsule, for a connect that waits on the user (e.g. 电视上点「允许」).
    case cancel(id: String, run: () -> Void)
    case none
}

/// `[brand icon]  name / one status line  [button]` — the only device row on
/// 发现 (hub nearby list, category nearby lists, bound units). Addresses are
/// not shown: the user picks a device by name.
struct DiscoverDeviceRow: View {
    let device: DiscoverDevice?
    let title: String
    /// `● 已连接` / `● 已离线` under the name (bound units only).
    var online: Bool? = nil
    /// Red line under the name; replaces the status line.
    var error: String? = nil
    /// Grey line under the name while a connect needs the user (e.g. 在电视上点「允许」).
    var note: String? = nil
    let action: DiscoverRowAction

    var body: some View {
        HStack(spacing: 12) {
            if let device {
                DiscoverDeviceIcon(device: device, size: 34)
            } else {
                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .frame(width: 34, height: 34)
                    .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: title)
                    .font(.system(size: HomeSpec.bodySize, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                if let error, !error.isEmpty {
                    Text(error)
                        .font(.footnote)
                        .foregroundStyle(NativeParityTokens.error)
                        .lineLimit(2)
                } else if let note, !note.isEmpty {
                    Text(note)
                        .font(.footnote)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .lineLimit(2)
                } else if let online {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(online ? HomeSpec.success : .orange)
                            .frame(width: 7, height: 7)
                        Text(online ? NativeText("已连接", "Connected") : NativeText("已离线", "Offline"))
                            .font(.footnote)
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                }
            }
            Spacer(minLength: 8)
            trailing
        }
        .padding(.vertical, 4)
    }

    @ViewBuilder
    private var trailing: some View {
        switch action {
        case let .connect(busy, enabled, id, run):
            Button(action: run) {
                Text(NativeText("连接", "Connect"))
                    .font(.system(size: 13, weight: .semibold))
                    .opacity(busy ? 0 : 1)
                    .overlay {
                        if busy { ProgressView().controlSize(.mini).tint(HomeSpec.primaryButtonInk) }
                    }
                    .foregroundStyle(HomeSpec.primaryButtonInk)
                    .padding(.horizontal, 14)
                    .frame(height: 32)
                    .background(HomeSpec.primaryButton, in: Capsule())
                    .opacity(enabled || busy ? 1 : 0.4)
            }
            .buttonStyle(.plain)
            .disabled(busy || !enabled)
            .accessibilityLabel(busy ? NativeText("正在连接", "Connecting") : NativeText("连接", "Connect"))
            .accessibilityIdentifier(id)
        case let .cancel(id, run):
            Button(action: run) {
                Text(NativeText("取消", "Cancel"))
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .padding(.horizontal, 14)
                    .frame(height: 32)
                    .background(HomeSpec.userBubble, in: Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier(id)
        case let .chat(id, run):
            Button(action: run) {
                Text(NativeText("对话", "Chat"))
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .padding(.horizontal, 14)
                    .frame(height: 32)
                    .background(HomeSpec.userBubble, in: Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier(id)
        case .none:
            EmptyView()
        }
    }
}

/// The ↻ beside a 附近设备 header. While a scan runs the icon itself turns
/// into a spinner of the same size and taps are ignored; nothing else on the
/// list moves.
struct DiscoverRescanButton: View {
    let scanning: Bool
    let id: String
    let run: () -> Void

    var body: some View {
        Button {
            guard !scanning else { return }
            run()
        } label: {
            ZStack {
                if scanning {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                }
            }
            .frame(width: 22, height: 22)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(scanning)
        .accessibilityLabel(scanning ? NativeText("正在扫描", "Scanning") : NativeText("重新扫描", "Rescan"))
        .accessibilityIdentifier(id)
    }
}

/// 附近设备 header: title on the leading edge, [DiscoverRescanButton] on the trailing edge.
func nearbySectionHeader(scanning: Bool, id: String, rescan: @escaping () -> Void) -> some View {
    HStack(spacing: 14) {
        deviceListSectionHeader(NativeText("附近设备", "Nearby devices"))
        Spacer(minLength: 8)
        DiscoverRescanButton(scanning: scanning, id: id, run: rescan)
    }
}

/// The only scanning text on a nearby list: shown when it is still empty.
func nearbyEmptyRow(scanning: Bool, emptyText: String = NativeText("未发现附近设备", "No nearby devices found")) -> some View {
    HStack(spacing: 8) {
        if scanning {
            ProgressView().controlSize(.small)
            Text(NativeText("正在扫描附近设备…", "Scanning nearby devices…"))
        } else {
            Text(emptyText)
        }
    }
    .font(.system(size: 14))
    .foregroundStyle(HomeSpec.textSecondary)
    .padding(.vertical, 6)
}


/// Grey section title of every device page (已添加 / 附近设备 / 添加设备 / 接入指引).
func deviceListSectionHeader(_ text: String) -> some View {
    Text(text)
        .font(.system(size: 13, weight: .medium))
        .foregroundStyle(HomeSpec.textPlaceholder)
        .textCase(nil)
}

/// 添加设备 with one row (manual entry / pairing page).
struct DeviceAddEntrySection: View {
    let title: String
    let id: String
    let run: () -> Void

    var body: some View {
        Section {
            Button(action: run) {
                HStack {
                    Text(title)
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(HomeSpec.iconMuted)
                }
                .padding(.vertical, 6)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier(id)
        } header: {
            deviceListSectionHeader(NativeText("添加设备", "Add a device"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }
}

/// 接入指引: the kind's numbered setup steps, always open.
struct DeviceGuideSection: View {
    let device: DiscoverDevice

    var body: some View {
        Section {
            VStack(alignment: .leading, spacing: 12) {
                ForEach(device.guideSteps) { step in
                    HStack(alignment: .center, spacing: 12) {
                        Text("\(step.number)")
                            .font(.system(size: 13, weight: .bold))
                            .foregroundStyle(.white)
                            .frame(width: 24, height: 24)
                            .background(device.accentColor, in: Circle())
                        Text(step.title)
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
            .padding(.vertical, 4)
        } header: {
            deviceListSectionHeader(NativeText("接入指引", "Setup guide"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }
}
