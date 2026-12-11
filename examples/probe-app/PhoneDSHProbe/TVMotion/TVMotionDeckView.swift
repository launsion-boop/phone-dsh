// SPDX-License-Identifier: MIT
import SwiftUI

/// Cemuhook DSU v1001 Motion & W3C Gamepad deck (UDP 26760).
struct TVMotionDeckView: View {
    let motionModel: TVMotionControllerModel
    @Binding var gamepadLayout: Bool

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                HStack(spacing: 2) {
                    ForEach(0..<4, id: \.self) { idx in
                        let selected = Int(motionModel.slot) == idx
                        Button {
                            motionModel.updateSlot(UInt8(idx))
                        } label: {
                            Text("\(idx + 1)P")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(selected ? .white : .white.opacity(0.55))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(selected ? TVRemotePalette.elevated : Color.clear, in: Capsule())
                                .contentShape(Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(3)
                .background(TVRemotePalette.surface, in: Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))

                Spacer()

                HStack(spacing: 2) {
                    TVRemoteModePill(title: NativeText("体感", "Motion"), selected: !gamepadLayout) {
                        if gamepadLayout { motionModel.releaseAllButtons() }
                        gamepadLayout = false
                    }
                    TVRemoteModePill(title: NativeText("手柄", "Gamepad"), selected: gamepadLayout) {
                        if !gamepadLayout { motionModel.releaseAllButtons() }
                        gamepadLayout = true
                    }
                }
                .padding(3)
                .background(TVRemotePalette.surface, in: Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
            }

            if !motionModel.errorText.isEmpty {
                Text(motionModel.errorText)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Color(red: 1.0, green: 0.45, blue: 0.42))
            }

            if !gamepadLayout {
                buttonDeck
            } else {
                dsuGamepadDeck
            }
        }
        .trackDebugPage("tv_motion_deck_view")
    }

    private var buttonDeck: some View {
        GeometryReader { geo in
            let gap: CGFloat = 16
            let usable = max(geo.size.height - gap - 14, 240)
            let primaryH = (usable * 0.585).rounded()
            let secondaryH = max(usable - primaryH, 100)
            VStack(spacing: gap) {
                holdButton(
                    title: NativeText("主按键", "Primary"),
                    active: motionModel.primaryPressed,
                    accent: Color(red: 0.94, green: 0.52, blue: 0.16),
                    primary: true,
                    height: primaryH
                ) { pressed in
                    motionModel.setButton(.primary, pressed: pressed)
                }

                holdButton(
                    title: NativeText("副按键", "Secondary"),
                    active: motionModel.secondaryPressed,
                    accent: Color(red: 0.25, green: 0.56, blue: 0.96),
                    primary: false,
                    height: secondaryH
                ) { pressed in
                    motionModel.setButton(.secondary, pressed: pressed)
                }
            }
            .padding(.top, 6)
            .padding(.bottom, 8)
        }
    }

    private var dsuGamepadDeck: some View {
        let pad = motionModel.dsuGamepad
        let orange = Color(red: 0.94, green: 0.52, blue: 0.16)
        let blue = Color(red: 0.25, green: 0.56, blue: 0.96)
        return VStack(spacing: 12) {
            HStack(spacing: 8) {
                holdGamepadChip("L1", active: pad.isPressed(.l1), accent: blue) { motionModel.setDsuButton(.l1, pressed: $0) }
                holdGamepadChip("Select", active: pad.isPressed(.share), accent: Color(red: 0.42, green: 0.47, blue: 0.58)) { motionModel.setDsuButton(.share, pressed: $0) }
                holdGamepadChip("Start", active: pad.isPressed(.options), accent: Color(red: 0.42, green: 0.47, blue: 0.58)) { motionModel.setDsuButton(.options, pressed: $0) }
                holdGamepadChip("R1", active: pad.isPressed(.r1), accent: orange) { motionModel.setDsuButton(.r1, pressed: $0) }
            }

            Spacer(minLength: 4)

            ZStack {
                Circle()
                    .fill(TVRemotePalette.surface)
                    .overlay(Circle().stroke(Color.white.opacity(0.16), lineWidth: 1.2))
                    .frame(width: 220, height: 220)
                VStack {
                    holdCircleKey("chevron.up", label: NativeText("向上", "Up"), active: pad.isPressed(.dpadUp), accent: blue) { motionModel.setDsuButton(.dpadUp, pressed: $0) }
                    Spacer()
                    holdCircleKey("chevron.down", label: NativeText("向下", "Down"), active: pad.isPressed(.dpadDown), accent: blue) { motionModel.setDsuButton(.dpadDown, pressed: $0) }
                }
                .frame(height: 204)
                HStack {
                    holdCircleKey("chevron.left", label: NativeText("向左", "Left"), active: pad.isPressed(.dpadLeft), accent: blue) { motionModel.setDsuButton(.dpadLeft, pressed: $0) }
                    Spacer()
                    holdCircleKey("chevron.right", label: NativeText("向右", "Right"), active: pad.isPressed(.dpadRight), accent: blue) { motionModel.setDsuButton(.dpadRight, pressed: $0) }
                }
                .frame(width: 204)
                Text(NativeText("6轴", "6-Axis"))
                    .font(.system(size: 12))
                    .foregroundStyle(.white.opacity(0.42))
            }

            Spacer(minLength: 4)

            HStack(spacing: 10) {
                holdGamepadChip("Y", active: pad.isPressed(.y), accent: Color(red: 0.92, green: 0.70, blue: 0.03), height: 64) { motionModel.setDsuButton(.y, pressed: $0) }
                holdGamepadChip("X", active: pad.isPressed(.x), accent: Color(red: 0.55, green: 0.36, blue: 0.96), height: 64) { motionModel.setDsuButton(.x, pressed: $0) }
                holdGamepadChip("B", active: pad.isPressed(.b), accent: blue, height: 64) { motionModel.setDsuButton(.b, pressed: $0) }
                holdGamepadChip("A", active: pad.isPressed(.a), accent: orange, height: 64) { motionModel.setDsuButton(.a, pressed: $0) }
            }
            .padding(.bottom, 8)
        }
    }

    private func holdGamepadChip(
        _ title: String,
        active: Bool,
        accent: Color,
        height: CGFloat = 44,
        onPressChange: @escaping (Bool) -> Void
    ) -> some View {
        Text(title)
            .font(.system(size: height > 48 ? 17 : 13, weight: .semibold))
            .foregroundStyle(.white.opacity(active ? 1.0 : 0.88))
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(active ? Color(red: 0.19, green: 0.20, blue: 0.25) : Color(red: 0.11, green: 0.12, blue: 0.15))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(Color.white.opacity(active ? 0.24 : 0.08), lineWidth: 1)
            )
            .scaleEffect(active ? 0.96 : 1.0)
            .animation(.easeOut(duration: 0.08), value: active)
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .accessibilityAddTraits(.isButton)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in onPressChange(true) }
                    .onEnded { _ in onPressChange(false) }
            )
    }

    private func holdCircleKey(
        _ systemName: String,
        label: String,
        active: Bool,
        accent: Color,
        onPressChange: @escaping (Bool) -> Void
    ) -> some View {
        Image(systemName: systemName)
            .font(.system(size: 18, weight: .semibold))
            .foregroundStyle(.white.opacity(active ? 1.0 : 0.88))
            .frame(width: 52, height: 52)
            .background(Circle().fill(active ? Color(red: 0.20, green: 0.21, blue: 0.26) : TVRemotePalette.elevated))
            .overlay(Circle().stroke(Color.white.opacity(active ? 0.24 : 0.08), lineWidth: 1))
            .scaleEffect(active ? 0.94 : 1.0)
            .animation(.easeOut(duration: 0.08), value: active)
            .contentShape(Circle())
            .accessibilityLabel(label)
            .accessibilityAddTraits(.isButton)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in onPressChange(true) }
                    .onEnded { _ in onPressChange(false) }
            )
    }

    private func holdButton(
        title: String,
        active: Bool,
        accent: Color,
        primary: Bool,
        height: CGFloat,
        onPressChange: @escaping (Bool) -> Void
    ) -> some View {
        let shape = RoundedRectangle(cornerRadius: 28, style: .continuous)
        let fill: Color = active
            ? (primary ? Color(red: 0.188, green: 0.204, blue: 0.251) : Color(red: 0.149, green: 0.165, blue: 0.204))
            : (primary ? Color(red: 0.114, green: 0.125, blue: 0.153) : Color(red: 0.082, green: 0.090, blue: 0.114))
        let borderOpacity: Double = active ? 0.22 : (primary ? 0.10 : 0.07)

        return ZStack {
            shape
                .fill(fill)
                .overlay(shape.stroke(Color.white.opacity(borderOpacity), lineWidth: 1))

            Text(title)
                .font(.system(size: primary ? 22 : 19, weight: .medium))
                .tracking(0.8)
                .foregroundStyle(.white.opacity(active ? 1.0 : (primary ? 0.90 : 0.78)))
        }
        .frame(maxWidth: .infinity)
        .frame(height: height)
        .scaleEffect(active ? 0.975 : 1.0)
        .animation(.easeOut(duration: 0.08), value: active)
        .contentShape(shape)
        .accessibilityAddTraits(.isButton)
        .gesture(
            DragGesture(minimumDistance: 0)
                .onChanged { _ in onPressChange(true) }
                .onEnded { _ in onPressChange(false) }
        )
    }
}
