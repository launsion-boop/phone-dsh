// SPDX-License-Identifier: MIT
import SwiftUI

/// Remote Pad tab: D-pad / Touchpad mode switch, navigation capsules, volume & playback rockers, and text input.
struct TVMotionRemotePadView: View {
    let remoteModel: TVAdbRemoteModel
    @Binding var touchMode: Bool
    @Binding var textInput: String
    @State private var padFeedback = ""

    var body: some View {
        let enabled = !remoteModel.host.isEmpty
        GeometryReader { geo in
            let availW = geo.size.width
            let availH = geo.size.height
            let reservedHeight: CGFloat = 342
            let padBudget = availH - reservedHeight
            let dpadSize = min(max(availW - 28, 220), min(max(padBudget, 260), 320))
            let touchHeight = min(max(padBudget, 272), 380)
            let activePadHeight = touchMode ? touchHeight : dpadSize
            let padVerticalPadding = min(max(availH - reservedHeight - activePadHeight, 0) / 2, 28)

            ScrollView(showsIndicators: false) {
                VStack(spacing: 16) {
                    // Minimal D-pad / Touchpad mode pill
                    HStack(spacing: 2) {
                        TVRemoteModePill(title: NativeText("方向键", "D-Pad"), selected: !touchMode) { touchMode = false }
                        TVRemoteModePill(title: NativeText("触控板", "Touchpad"), selected: touchMode) { touchMode = true }
                    }
                    .padding(3)
                    .background(TVRemotePalette.surface, in: Capsule())

                    Group {
                        if touchMode {
                            TVMotionTouchPadView(
                                enabled: enabled,
                                height: touchHeight,
                                padFeedback: padFeedback,
                                onKey: { code, label in
                                    flashPad(label)
                                    remoteModel.sendKey(code)
                                }
                            )
                        } else {
                            TVMotionDPadView(
                                enabled: enabled,
                                size: dpadSize,
                                onKey: { remoteModel.sendKey($0) }
                            )
                        }
                    }
                    .padding(.vertical, padVerticalPadding)

                    // Primary Navigation Row (Apple TV / Google TV style generous capsules)
                    HStack(spacing: 12) {
                        TVRemoteKeyButton(title: NativeText("返回", "Back"), systemImage: "arrow.left", filled: true, pill: true, enabled: enabled) {
                            remoteModel.sendKey(4)
                        }
                        TVRemoteKeyButton(title: NativeText("主页", "Home"), systemImage: "house", filled: true, pill: true, enabled: enabled) {
                            remoteModel.sendKey(3)
                        }
                        TVRemoteKeyButton(title: NativeText("菜单", "Menu"), systemImage: "line.3.horizontal", filled: true, pill: true, enabled: enabled) {
                            remoteModel.sendKey(82)
                        }
                    }

                    // Unified Volume Rocker Pill
                    TVRemoteRockerPill(enabled: enabled, height: 54, items: [
                        (NativeText("音量 -", "Vol -"), "speaker.wave.1", { remoteModel.sendKey(25) }),
                        (NativeText("静音", "Mute"), "speaker.slash", { remoteModel.sendKey(164) }),
                        (NativeText("音量 +", "Vol +"), "speaker.wave.3", { remoteModel.sendKey(24) }),
                    ])

                    // Unified Playback Rocker Pill
                    TVRemoteRockerPill(enabled: enabled, height: 50, items: [
                        (NativeText("快退", "Rew"), "backward.fill", { remoteModel.sendKey(89) }),
                        (NativeText("播放", "Play"), "playpause.fill", { remoteModel.sendKey(85) }),
                        (NativeText("快进", "Fwd"), "forward.fill", { remoteModel.sendKey(90) }),
                    ])

                    // Clean single-row text input pill
                    HStack(spacing: 8) {
                        TextField(NativeText("输入文字发送到电视", "Send text to TV"), text: $textInput)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.send)
                            .onSubmit {
                                guard !textInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
                                remoteModel.sendText(textInput, submit: true) { textInput = "" }
                            }
                            .font(.system(size: 14))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 8)
                            .disabled(!enabled || remoteModel.sendingText)

                        Button {
                            remoteModel.sendText(textInput, submit: false) { textInput = "" }
                        } label: {
                            Image(systemName: "paperplane.fill")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(.white)
                                .frame(width: 38, height: 34)
                                .background(
                                    enabled && !textInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !remoteModel.sendingText
                                        ? Color(red: 0.23, green: 0.47, blue: 0.88) : TVRemotePalette.elevated,
                                    in: RoundedRectangle(cornerRadius: 10)
                                )
                                .contentShape(RoundedRectangle(cornerRadius: 10))
                        }
                        .accessibilityLabel(NativeText("发送文字", "Send text"))
                        .buttonStyle(.plain)
                        .disabled(!enabled || textInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || remoteModel.sendingText)

                        Button {
                            remoteModel.runAction(.clearText, successToast: NativeText("已清空电视输入框", "Cleared TV input"))
                        } label: {
                            Image(systemName: "trash")
                                .font(.system(size: 13.5))
                                .foregroundStyle(.white.opacity(0.74))
                                .frame(width: 34, height: 34)
                                .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 10))
                                .contentShape(RoundedRectangle(cornerRadius: 10))
                        }
                        .accessibilityLabel(NativeText("清空输入", "Clear input"))
                        .buttonStyle(.plain)
                        .disabled(!enabled)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 8)
                    .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).stroke(Color.white.opacity(0.08), lineWidth: 1))
                }
                .padding(.bottom, 12)
            }
        }
    }

    private func flashPad(_ label: String) {
        padFeedback = label
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.42) {
            if padFeedback == label { padFeedback = "" }
        }
    }
}

/// Circular clickpad D-Pad with explicit VoiceOver accessibility labels on all directional & OK controls.
struct TVMotionDPadView: View {
    let enabled: Bool
    let size: CGFloat
    let onKey: (Int) -> Void

    var body: some View {
        let okSize = (size * 0.36).rounded()
        let arrowLong = (size * 0.46).rounded()
        let arrowShort = (size * 0.305).rounded()
        let innerSpan = size - 4
        ZStack {
            Circle()
                .fill(TVRemotePalette.surface)
                .overlay(Circle().stroke(Color.white.opacity(0.08), lineWidth: 1))
                .frame(width: size, height: size)

            VStack(spacing: 0) {
                dpadButton("chevron.up", label: NativeText("向上", "Up"), width: arrowLong, height: arrowShort, enabled: enabled) { onKey(19) }
                Spacer(minLength: 0)
                dpadButton("chevron.down", label: NativeText("向下", "Down"), width: arrowLong, height: arrowShort, enabled: enabled) { onKey(20) }
            }
            .frame(height: innerSpan)

            HStack(spacing: 0) {
                dpadButton("chevron.left", label: NativeText("向左", "Left"), width: arrowShort, height: arrowLong, enabled: enabled) { onKey(21) }
                Spacer(minLength: 0)
                dpadButton("chevron.right", label: NativeText("向右", "Right"), width: arrowShort, height: arrowLong, enabled: enabled) { onKey(22) }
            }
            .frame(width: innerSpan)

            Button {
                onKey(23)
            } label: {
                Text("OK")
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.92))
                    .frame(width: okSize, height: okSize)
                    .background(TVRemotePalette.elevated, in: Circle())
                    .overlay(Circle().stroke(Color.white.opacity(0.11), lineWidth: 1))
                    .contentShape(Circle())
            }
            .accessibilityLabel(NativeText("确认", "OK"))
            .buttonStyle(TVPressScaleButtonStyle(scale: 0.94))
            .disabled(!enabled)
        }
        .clipShape(Circle())
        .opacity(enabled ? 1 : 0.45)
    }

    private func dpadButton(
        _ systemName: String,
        label: String,
        width: CGFloat,
        height: CGFloat,
        enabled: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: 24, weight: .semibold))
                .foregroundStyle(.white.opacity(0.84))
                .frame(width: width, height: height)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(label)
        .buttonStyle(TVPressScaleButtonStyle(scale: 0.90))
        .disabled(!enabled)
    }
}

/// Matte gesture trackpad translating swipes and taps to D-Pad / OK ADB key events.
struct TVMotionTouchPadView: View {
    let enabled: Bool
    let height: CGFloat
    let padFeedback: String
    let onKey: (Int, String) -> Void

    var body: some View {
        VStack(spacing: 10) {
            if !padFeedback.isEmpty {
                Text(padFeedback)
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.88))
            } else {
                Text(NativeText("滑动导航 · 轻点确认", "Swipe to navigate · Tap OK"))
                    .font(.system(size: 13.5, weight: .medium))
                    .foregroundStyle(.white.opacity(0.36))
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: height)
        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 28, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 28, style: .continuous).stroke(Color.white.opacity(0.08), lineWidth: 1))
        .opacity(enabled ? 1 : 0.45)
        .contentShape(RoundedRectangle(cornerRadius: 28, style: .continuous))
        .highPriorityGesture(
            DragGesture(minimumDistance: 0)
                .onEnded { value in
                    guard enabled else { return }
                    let dx = value.translation.width
                    let dy = value.translation.height
                    if abs(dx) < 24 && abs(dy) < 24 {
                        onKey(23, "OK")
                    } else if abs(dx) > abs(dy) {
                        onKey(dx > 0 ? 22 : 21, dx > 0 ? "▶" : "◀")
                    } else {
                        onKey(dy > 0 ? 20 : 19, dy > 0 ? "▼" : "▲")
                    }
                }
        )
    }
}

/// Live TV screenshot viewer with direct tap/swipe injection.
struct TVMotionLiveScreenView: View {
    let remoteModel: TVAdbRemoteModel
    @State private var tapRipple: CGPoint?
    @State private var screenDragStart: (point: CGPoint, time: Date)?

    var body: some View {
        VStack(spacing: 12) {
            HStack(spacing: 8) {
                Button {
                    remoteModel.captureScreenshot(silent: false)
                } label: {
                    HStack(spacing: 6) {
                        if remoteModel.screenshotLoading {
                            ProgressView().tint(.white).scaleEffect(0.75)
                        } else {
                            Image(systemName: "arrow.clockwise")
                        }
                        Text(NativeText("刷新画面", "Refresh"))
                    }
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 10))
                    .contentShape(RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
                .disabled(remoteModel.host.isEmpty || remoteModel.screenshotLoading)

                Button {
                    remoteModel.setAutoRefresh(!remoteModel.autoRefresh)
                } label: {
                    Text(remoteModel.autoRefresh ? NativeText("自动刷新中", "Auto On") : NativeText("自动刷新", "Auto"))
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(remoteModel.autoRefresh ? Color.blue : TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 10))
                        .contentShape(RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
                .disabled(remoteModel.host.isEmpty)

                Spacer()

                if remoteModel.screenWidth > 0 && remoteModel.screenHeight > 0 {
                    Text("\(remoteModel.screenWidth) × \(remoteModel.screenHeight)")
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(.white.opacity(0.55))
                }
            }

            let aspect: CGFloat = {
                if let img = remoteModel.screenshotImage, img.size.height > 0 {
                    return min(max(img.size.width / img.size.height, 0.45), 2.4)
                }
                return 16.0 / 9.0
            }()

            GeometryReader { geo in
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(TVRemotePalette.surface)
                        .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).stroke(Color.white.opacity(0.14), lineWidth: 1))

                    if let img = remoteModel.screenshotImage {
                        Image(uiImage: img)
                            .resizable()
                            .frame(width: geo.size.width, height: geo.size.height)
                            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                            .contentShape(Rectangle())
                            .gesture(
                                DragGesture(minimumDistance: 0)
                                    .onChanged { value in
                                        if screenDragStart == nil {
                                            screenDragStart = (value.startLocation, Date())
                                        }
                                    }
                                    .onEnded { value in
                                        let start = screenDragStart ?? (value.startLocation, Date())
                                        screenDragStart = nil
                                        guard geo.size.width > 0, geo.size.height > 0 else { return }
                                        let x1 = min(max(Double(start.point.x / geo.size.width), 0), 1)
                                        let y1 = min(max(Double(start.point.y / geo.size.height), 0), 1)
                                        let x2 = min(max(Double(value.location.x / geo.size.width), 0), 1)
                                        let y2 = min(max(Double(value.location.y / geo.size.height), 0), 1)
                                        let dist = hypot(x2 - x1, y2 - y1)
                                        if dist < 0.03 {
                                            tapRipple = value.location
                                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.42) { tapRipple = nil }
                                            remoteModel.tapScreen(xRatio: x2, yRatio: y2)
                                        } else {
                                            let dur = min(max(Int(Date().timeIntervalSince(start.time) * 1000), 120), 800)
                                            remoteModel.swipeScreen(x1Ratio: x1, y1Ratio: y1, x2Ratio: x2, y2Ratio: y2, durationMs: dur)
                                        }
                                    }
                            )

                        if let ripple = tapRipple {
                            Circle()
                                .fill(Color.blue.opacity(0.28))
                                .overlay(Circle().stroke(Color.blue, lineWidth: 2))
                                .frame(width: 30, height: 30)
                                .position(ripple)
                                .allowsHitTesting(false)
                        }
                    } else if remoteModel.screenshotLoading {
                        VStack(spacing: 8) {
                            ProgressView().tint(.blue)
                            Text(NativeText("正在截取电视画面…", "Capturing TV screen…"))
                                .font(.system(size: 12.5))
                                .foregroundStyle(.white.opacity(0.65))
                        }
                    } else {
                        Text(remoteModel.connected
                             ? NativeText("点击「刷新画面」查看电视屏幕，可直接在画面上点按与滑动", "Tap Refresh to capture TV screen and tap/swipe directly")
                             : NativeText("连接 ADB 后即可查看电视画面并直接点按", "Connect ADB to view and control the TV screen"))
                            .font(.system(size: 12.5))
                            .foregroundStyle(.white.opacity(0.55))
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 24)
                    }
                }
            }
            .aspectRatio(aspect, contentMode: .fit)

            Text(NativeText("轻点画面直接点击电视对应位置 · 滑动即远程滑动", "Tap to click TV · Drag to swipe"))
                .font(.system(size: 12))
                .foregroundStyle(.white.opacity(0.5))

            Spacer()
        }
        .trackDebugPage("tv_motion_live_screen")
    }
}
