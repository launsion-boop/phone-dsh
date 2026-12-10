// SPDX-License-Identifier: MIT
//
// Intentional dark-only hardware remote palette:
// The TV remote & 6-axis motion controller intentionally uses a matte dark-only palette
// (`#0B0C0F` canvas, `#17191E` surface, `#252830` elevated controls) matching physical
// living-room remote hardware (Apple TV / DualSense dark aesthetic) to prevent screen glare
// in darkened viewing rooms. This surface is not a P09 light/dark themed settings page.
import SwiftUI

enum TVRemotePalette {
    static let background = Color(red: 0.043, green: 0.047, blue: 0.059) // #0B0C0F
    static let surface = Color(red: 0.090, green: 0.098, blue: 0.118)    // #17191E
    static let elevated = Color(red: 0.145, green: 0.157, blue: 0.188)   // #252830
    static let filledKey = Color(red: 0.114, green: 0.125, blue: 0.153)  // #1D2027
    static let dangerTint = Color(red: 1.0, green: 0.48, blue: 0.50)     // #FF7A7E
}

struct TVPressScaleButtonStyle: ButtonStyle {
    var scale: CGFloat = 0.94

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1.0)
            .opacity(configuration.isPressed ? 0.84 : 1.0)
            .animation(.easeOut(duration: 0.08), value: configuration.isPressed)
    }
}

struct TVRemoteModePill: View {
    let title: String
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(selected ? .white : .white.opacity(0.55))
                .padding(.horizontal, 16)
                .padding(.vertical, 7)
                .background(selected ? TVRemotePalette.elevated : Color.clear, in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
    }
}

struct TVRemoteRockerPill: View {
    let enabled: Bool
    let height: CGFloat
    let items: [(String, String, () -> Void)]

    var body: some View {
        HStack(spacing: 0) {
            ForEach(Array(items.enumerated()), id: \.offset) { idx, item in
                if idx > 0 {
                    Rectangle()
                        .fill(Color.white.opacity(0.09))
                        .frame(width: 0.8, height: height * 0.42)
                }
                Button(action: item.2) {
                    HStack(spacing: 5) {
                        Image(systemName: item.1)
                            .font(.system(size: 12.5, weight: .medium))
                        Text(item.0)
                            .font(.system(size: 13.5, weight: .medium))
                            .lineLimit(1)
                    }
                    .foregroundStyle(.white.opacity(0.88))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .contentShape(Rectangle())
                }
                .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
                .disabled(!enabled)
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: height)
        .background(TVRemotePalette.surface, in: Capsule())
        .overlay(Capsule().stroke(Color.white.opacity(0.08), lineWidth: 1))
        .opacity(enabled ? 1 : 0.45)
    }
}

struct TVRemoteKeyButton: View {
    let title: String
    let systemImage: String
    let filled: Bool
    var compact: Bool = false
    var pill: Bool = false
    let enabled: Bool
    let action: () -> Void

    var body: some View {
        let radius: CGFloat = pill ? 999 : 14
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.system(size: compact ? 13 : 14, weight: .medium))
                Text(title)
                    .font(.system(size: compact ? 13 : 14, weight: .medium))
                    .lineLimit(1)
            }
            .foregroundStyle(.white.opacity(0.90))
            .frame(maxWidth: .infinity)
            .frame(height: compact ? 46 : 54)
            .background(
                filled ? TVRemotePalette.filledKey : TVRemotePalette.surface,
                in: RoundedRectangle(cornerRadius: radius, style: .continuous)
            )
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .stroke(Color.white.opacity(0.08), lineWidth: 1)
            )
            .contentShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
        }
        .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
        .opacity(enabled ? 1 : 0.45)
        .disabled(!enabled)
    }
}

struct TVMotionConnectionEditorCard: View {
    @Bindable var remoteModel: TVAdbRemoteModel
    @Bindable var motionModel: TVMotionControllerModel
    let isMotionTab: Bool
    let onApply: () -> Void

    var body: some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                Text(NativeText("电视 IP", "TV IP"))
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(.white.opacity(0.7))
                    .frame(width: 62, alignment: .leading)
                TextField("192.168.x.x", text: Binding(
                    get: { remoteModel.host },
                    set: { next in
                        remoteModel.host = next
                        motionModel.tvHost = next
                    }
                ))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
                .font(.system(size: 14, design: .monospaced))
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
            }

            if !isMotionTab {
                HStack(spacing: 10) {
                    Text(NativeText("ADB 端口", "ADB Port"))
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(.white.opacity(0.7))
                        .frame(width: 62, alignment: .leading)
                    TextField("5555", text: $remoteModel.portText)
                        .keyboardType(.numberPad)
                        .font(.system(size: 14, design: .monospaced))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 8)
                        .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                }
            } else {
                HStack(spacing: 10) {
                    Text(NativeText("手柄名", "Name"))
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(.white.opacity(0.7))
                        .frame(width: 62, alignment: .leading)
                    TextField("iPhone-1P", text: $motionModel.deviceName)
                        .autocorrectionDisabled()
                        .font(.system(size: 14))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 8)
                        .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                }
            }

            HStack {
                Spacer()
                Button(action: onApply) {
                    Text(isMotionTab ? NativeText("应用重连", "Reconnect") : NativeText("连接 ADB", "Connect ADB"))
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.blue, in: RoundedRectangle(cornerRadius: 10))
                        .contentShape(RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
            }
        }
        .padding(12)
        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(Color.white.opacity(0.12), lineWidth: 1))
    }
}

struct TVMotionReconnectBanner: View {
    let remoteModel: TVAdbRemoteModel

    var body: some View {
        HStack(spacing: 10) {
            Text(remoteModel.statusMessage.isEmpty
                 ? NativeText("未连接电视 ADB（\(remoteModel.host.isEmpty ? "未填写 IP" : remoteModel.host):\(remoteModel.portText)）",
                              "ADB disconnected (\(remoteModel.host.isEmpty ? "No IP" : remoteModel.host):\(remoteModel.portText))")
                 : remoteModel.statusMessage)
                .font(.system(size: 12.5))
                .foregroundStyle(Color(red: 1.0, green: 0.84, blue: 0.54))
                .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                remoteModel.connect(silent: false)
            } label: {
                if remoteModel.connectionState == .connecting {
                    ProgressView()
                        .tint(.black)
                        .scaleEffect(0.75)
                        .frame(width: 48, height: 30)
                        .background(Color.orange, in: RoundedRectangle(cornerRadius: 9))
                        .contentShape(RoundedRectangle(cornerRadius: 9))
                } else {
                    Text(NativeText("连接", "Connect"))
                        .font(.system(size: 12.5, weight: .bold))
                        .foregroundStyle(.black)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color.orange, in: RoundedRectangle(cornerRadius: 9))
                        .contentShape(RoundedRectangle(cornerRadius: 9))
                }
            }
            .buttonStyle(TVPressScaleButtonStyle(scale: 0.95))
            .disabled(remoteModel.connectionState == .connecting)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(Color.orange.opacity(0.13), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(Color.orange.opacity(0.35), lineWidth: 1))
    }
}
