// SPDX-License-Identifier: MIT
import SwiftUI

/// Apps & System Tools tab: PlayOnTV dynamic web container, installed TV apps search/list, and quick system actions.
struct TVMotionAppGridView: View {
    let remoteModel: TVAdbRemoteModel
    @Binding var webUrlInput: String
    @Binding var appSearch: String
    @State private var pendingDeleteApp: TVPlayOnTVApp?

    var body: some View {
        let enabled = !remoteModel.host.isEmpty
        let q = appSearch.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let filtered = q.isEmpty
            ? remoteModel.installedApps
            : remoteModel.installedApps.filter { $0.label.lowercased().contains(q) || $0.packageName.lowercased().contains(q) }

        ScrollView(showsIndicators: false) {
            LazyVStack(spacing: 10) {
                // PlayOnTV dynamic web container card
                VStack(spacing: 8) {
                    HStack {
                        Text(NativeText("PlayOnTV 动态应用", "PlayOnTV Dynamic Apps"))
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(.white)
                        Spacer()
                        Button {
                            remoteModel.openPlayOnTvHome()
                        } label: {
                            Text(NativeText("打开大厅", "Open Lobby"))
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(Color.blue, in: RoundedRectangle(cornerRadius: 8))
                                .contentShape(RoundedRectangle(cornerRadius: 8))
                        }
                        .buttonStyle(TVPressScaleButtonStyle(scale: 0.95))
                        .disabled(!enabled)
                    }

                    HStack(spacing: 8) {
                        TextField(NativeText("https://… 网页直投电视打开", "https://… open URL on TV"), text: $webUrlInput)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .submitLabel(.go)
                            .onSubmit {
                                guard !webUrlInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
                                remoteModel.openPlayOnTvUrl(webUrlInput) { webUrlInput = "" }
                            }
                            .font(.system(size: 13, design: .monospaced))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 8)
                            .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 9))
                            .disabled(!enabled)

                        Button {
                            remoteModel.openPlayOnTvUrl(webUrlInput) { webUrlInput = "" }
                        } label: {
                            Text(NativeText("打开", "Open"))
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .background(
                                    enabled && !webUrlInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                        ? Color.blue.opacity(0.85) : Color.white.opacity(0.14),
                                    in: RoundedRectangle(cornerRadius: 9)
                                )
                                .contentShape(RoundedRectangle(cornerRadius: 9))
                        }
                        .buttonStyle(TVPressScaleButtonStyle(scale: 0.95))
                        .disabled(!enabled || webUrlInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }

                    if !remoteModel.playOnTvApps.isEmpty {
                        VStack(spacing: 6) {
                            ForEach(remoteModel.playOnTvApps) { pApp in
                                HStack(spacing: 8) {
                                    HStack(spacing: 6) {
                                        Text(pApp.name)
                                            .font(.system(size: 13.5, weight: .medium))
                                            .foregroundStyle(.white)
                                            .lineLimit(1)
                                        Text(pApp.type == "app" ? NativeText("应用", "App") : NativeText("游戏", "Game"))
                                            .font(.system(size: 12))
                                            .foregroundStyle(.white.opacity(0.5))
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                    Button {
                                        remoteModel.openPlayOnTvApp(pApp)
                                    } label: {
                                        Text(NativeText("启动", "Launch"))
                                            .font(.system(size: 12, weight: .medium))
                                            .foregroundStyle(.white)
                                            .padding(.horizontal, 10)
                                            .padding(.vertical, 6)
                                            .background(Color.white.opacity(0.14), in: RoundedRectangle(cornerRadius: 7))
                                            .contentShape(RoundedRectangle(cornerRadius: 7))
                                    }
                                    .buttonStyle(TVPressScaleButtonStyle(scale: 0.95))
                                    .disabled(!enabled)

                                    Button {
                                        pendingDeleteApp = pApp
                                    } label: {
                                        Text(NativeText("删除", "Delete"))
                                            .font(.system(size: 12, weight: .medium))
                                            .foregroundStyle(TVRemotePalette.dangerTint)
                                            .padding(.horizontal, 9)
                                            .padding(.vertical, 6)
                                            .background(Color.red.opacity(0.16), in: RoundedRectangle(cornerRadius: 7))
                                            .contentShape(RoundedRectangle(cornerRadius: 7))
                                    }
                                    .buttonStyle(TVPressScaleButtonStyle(scale: 0.95))
                                    .disabled(!enabled)
                                }
                                .padding(.horizontal, 10)
                                .padding(.vertical, 7)
                                .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 10))
                            }
                        }
                    }
                }
                .padding(12)
                .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).stroke(Color.white.opacity(0.08), lineWidth: 1))

                HStack(spacing: 8) {
                    TextField(NativeText("搜索已安装应用", "Search installed apps"), text: $appSearch)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(size: 14))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 9)
                        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 11))
                        .overlay(RoundedRectangle(cornerRadius: 11).stroke(Color.white.opacity(0.12), lineWidth: 1))

                    Button {
                        remoteModel.loadInstalledApps(force: true)
                    } label: {
                        Text(remoteModel.appsLoading ? NativeText("读取中…", "Loading…") : NativeText("刷新", "Refresh"))
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 9)
                            .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 11))
                            .contentShape(RoundedRectangle(cornerRadius: 11))
                    }
                    .buttonStyle(TVPressScaleButtonStyle(scale: 0.96))
                    .disabled(!enabled || remoteModel.appsLoading)
                }

                if remoteModel.appsLoading && remoteModel.installedApps.isEmpty {
                    ProgressView()
                        .tint(.blue)
                        .frame(maxWidth: .infinity)
                        .frame(height: 100)
                        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(Color.white.opacity(0.12), lineWidth: 1))
                } else if filtered.isEmpty {
                    Text(remoteModel.appsLoaded
                         ? NativeText("没有匹配的应用", "No matching apps")
                         : NativeText("点击「刷新」读取电视已安装应用", "Tap Refresh to load TV apps"))
                        .font(.system(size: 13))
                        .foregroundStyle(.white.opacity(0.55))
                        .frame(maxWidth: .infinity)
                        .frame(height: 100)
                        .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(Color.white.opacity(0.12), lineWidth: 1))
                } else {
                    ForEach(filtered) { app in
                        Button {
                            remoteModel.runAction(.launch, packageName: app.packageName,
                                                  successToast: NativeText("已启动 \(app.label)", "Launched \(app.label)"))
                        } label: {
                            HStack(spacing: 8) {
                                Text(app.label)
                                    .font(.system(size: 14, weight: .medium))
                                    .foregroundStyle(.white)
                                    .lineLimit(1)
                                Spacer()
                                Text(NativeText("打开", "Open"))
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(TVRemotePalette.elevated, in: RoundedRectangle(cornerRadius: 8))
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 11)
                            .background(TVRemotePalette.surface, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(Color.white.opacity(0.12), lineWidth: 1))
                            .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                        }
                        .buttonStyle(TVPressScaleButtonStyle(scale: 0.98))
                        .disabled(!enabled)
                    }
                }

                VStack(spacing: 8) {
                    HStack(spacing: 8) {
                        TVRemoteKeyButton(title: NativeText("系统设置", "Settings"), systemImage: "gearshape", filled: false, compact: true, enabled: enabled) {
                            remoteModel.runAction(.openSettings, successToast: NativeText("已打开系统设置", "Opened settings"))
                        }
                        TVRemoteKeyButton(title: NativeText("Wi-Fi 设置", "Wi-Fi"), systemImage: "wifi", filled: false, compact: true, enabled: enabled) {
                            remoteModel.runAction(.openWifi, successToast: NativeText("已打开 Wi-Fi 设置", "Opened Wi-Fi settings"))
                        }
                    }
                    HStack(spacing: 8) {
                        TVRemoteKeyButton(title: NativeText("唤醒屏幕", "Wake"), systemImage: "sun.max", filled: false, compact: true, enabled: enabled) {
                            remoteModel.runAction(.wakeup, successToast: NativeText("已唤醒屏幕", "Woken up"))
                        }
                        TVRemoteKeyButton(title: NativeText("熄屏待机", "Sleep"), systemImage: "moon", filled: false, compact: true, enabled: enabled) {
                            remoteModel.runAction(.sleep, successToast: NativeText("已熄屏", "Put to sleep"))
                        }
                    }
                }
                .padding(.top, 4)
            }
            .padding(.bottom, 16)
        }
        .alert(
            NativeText("删除动态应用", "Delete Dynamic App"),
            isPresented: Binding(
                get: { pendingDeleteApp != nil },
                set: { if !$0 { pendingDeleteApp = nil } }
            ),
            presenting: pendingDeleteApp
        ) { app in
            Button(NativeText("取消", "Cancel"), role: .cancel) {
                pendingDeleteApp = nil
            }
            Button(NativeText("删除", "Delete"), role: .destructive) {
                remoteModel.deletePlayOnTvApp(app)
                pendingDeleteApp = nil
            }
        } message: { app in
            Text(NativeText("确定要从电视删除「\(app.name)」吗？", "Delete \"\(app.name)\" from the TV?"))
        }
    }
}
