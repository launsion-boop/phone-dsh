// SPDX-License-Identifier: MIT
//
// Intentional dark-only hardware remote surface:
// TVMotionControllerView simulates a physical living-room TV remote / motion controller
// (matte dark #0B0C0F canvas, .preferredColorScheme(.dark)) to avoid bright glare during
// TV viewing. Subviews and models live in `TVMotion/`.
import SwiftUI

/// Full-screen TV Remote (ADB D-pad / Touchpad / Apps) + GameOnTV 6-axis Motion Controller.
struct TVMotionControllerView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var motionModel: TVMotionControllerModel
    @State private var remoteModel: TVAdbRemoteModel
    @State private var activeTab: TVRemoteTab = .remote
    @State private var touchMode = false
    @State private var gamepadLayout = false
    @State private var showConnectionEditor = false
    @State private var textInput = ""
    @State private var webUrlInput = ""
    @State private var appSearch = ""

    init(initialHost: String? = nil, initialPort: Int? = nil) {
        _motionModel = State(initialValue: TVMotionControllerModel(initialHost: initialHost))
        _remoteModel = State(initialValue: TVAdbRemoteModel(initialHost: initialHost, initialPort: initialPort))
    }

    private var isMotionTab: Bool { activeTab == .motion }

    var body: some View {
        NavigationStack {
            ZStack(alignment: .bottom) {
                TVRemotePalette.background.ignoresSafeArea()

                VStack(spacing: 12) {
                    tabBar
                    if showConnectionEditor || remoteModel.host.isEmpty {
                        TVMotionConnectionEditorCard(
                            remoteModel: remoteModel,
                            motionModel: motionModel,
                            isMotionTab: isMotionTab
                        ) {
                            if isMotionTab {
                                motionModel.start()
                            } else {
                                remoteModel.connect(silent: false)
                            }
                            showConnectionEditor = false
                        }
                    }
                    if !isMotionTab && !remoteModel.connected && !showConnectionEditor {
                        TVMotionReconnectBanner(remoteModel: remoteModel)
                    }
                    tabBody
                }
                .padding(.horizontal, 16)
                .padding(.top, 8)
                .padding(.bottom, 12)

                if !remoteModel.toastMessage.isEmpty && !isMotionTab {
                    Text(remoteModel.toastMessage)
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(.white)
                        .lineLimit(2)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .background(Color(red: 0.15, green: 0.18, blue: 0.26).opacity(0.94), in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.18), lineWidth: 1))
                        .padding(.bottom, 16)
                        .transition(.opacity)
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbarColorScheme(.dark, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarBackground(TVRemotePalette.background, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button(NativeText("关闭", "Close")) {
                        motionModel.stop()
                        remoteModel.stopAll()
                        dismiss()
                    }
                    .foregroundStyle(.white)
                }
                ToolbarItem(placement: .principal) {
                    VStack(spacing: 2) {
                        Text(NativeText("电视遥控", "TV Remote"))
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        HStack(spacing: 5) {
                            Circle()
                                .fill(statusDotColor)
                                .frame(width: 6.5, height: 6.5)
                                .shadow(color: statusDotColor.opacity(0.75), radius: 2.5)
                            Text(isMotionTab ? motionModel.roleLabel : remoteModel.stateLabel)
                                .font(.system(size: 11, weight: .medium))
                                .foregroundStyle(.white.opacity(0.72))
                                .lineLimit(1)
                        }
                    }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    if !isMotionTab {
                        Button {
                            remoteModel.sendKey(26)
                        } label: {
                            Image(systemName: "power")
                                .font(.system(size: 13.5, weight: .bold))
                                .foregroundStyle(TVRemotePalette.dangerTint)
                                .frame(width: 30, height: 30)
                                .background(Color.red.opacity(0.16), in: Circle())
                                .overlay(Circle().stroke(Color.red.opacity(0.45), lineWidth: 1))
                        }
                        .accessibilityLabel(NativeText("电源键", "Power"))
                    }
                    Button(showConnectionEditor ? NativeText("完成", "Done") : NativeText("设置", "Settings")) {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            showConnectionEditor.toggle()
                        }
                    }
                    .foregroundStyle(.white.opacity(0.85))
                }
            }
        }
        .preferredColorScheme(.dark)
        .onAppear {
            if !remoteModel.host.isEmpty {
                remoteModel.connect(silent: true)
            }
        }
        .onChange(of: activeTab) { _, next in
            if next == .motion {
                remoteModel.stopAutoRefresh()
                remoteModel.closeFastInput()
                if !motionModel.normalizedHost.isEmpty && !motionModel.isStreaming {
                    motionModel.start()
                }
            } else {
                if motionModel.isStreaming { motionModel.stop() }
                remoteModel.stopAutoRefresh()
                if next == .apps && remoteModel.connected && !remoteModel.appsLoaded {
                    remoteModel.loadInstalledApps(force: false)
                }
            }
        }
        .onChange(of: remoteModel.connected) { _, isConnected in
            guard isConnected else { return }
            if activeTab == .apps && !remoteModel.appsLoaded {
                remoteModel.loadInstalledApps(force: false)
            }
        }
        .onDisappear {
            motionModel.stop()
            remoteModel.stopAll()
        }
        .trackDebugPage("tv_motion_controller_page")
    }

    private var tabBar: some View {
        HStack(spacing: 4) {
            ForEach(TVRemoteTab.allCases) { tab in
                Button {
                    activeTab = tab
                } label: {
                    Text(tab.label)
                        .font(.system(size: 13, weight: activeTab == tab ? .semibold : .medium))
                        .foregroundStyle(activeTab == tab ? .white : .white.opacity(0.58))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(
                            activeTab == tab ? TVRemotePalette.elevated : Color.clear,
                            in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                        )
                        .contentShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)
            }
        }
        .padding(3)
        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    @ViewBuilder
    private var tabBody: some View {
        switch activeTab {
        case .remote:
            TVMotionRemotePadView(
                remoteModel: remoteModel,
                touchMode: $touchMode,
                textInput: $textInput
            )
        case .apps:
            TVMotionAppGridView(
                remoteModel: remoteModel,
                webUrlInput: $webUrlInput,
                appSearch: $appSearch
            )
        case .motion:
            TVMotionDeckView(
                motionModel: motionModel,
                gamepadLayout: $gamepadLayout
            )
        }
    }

    private var statusDotColor: Color {
        if isMotionTab {
            if !motionModel.isStreaming { return .gray }
            if motionModel.assignedRole != nil { return .green }
            if motionModel.wsConnected { return .cyan }
            return .orange
        } else {
            switch remoteModel.connectionState {
            case .connected: return .green
            case .connecting: return .cyan
            case .awaitingAuth: return .orange
            case .disconnected: return .gray
            }
        }
    }
}
