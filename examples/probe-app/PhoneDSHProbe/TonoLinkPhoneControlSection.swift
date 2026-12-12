// SPDX-License-Identifier: MIT
// The TonoLink phone-control panel (device-panel.md §4.3, tonolink-board.md §4.4): hardware
// readiness, and the one input the owner gives, the lock-screen passcode. Saving it is the
// consent to type it when the mirrored screen shows the passcode page.
import PhoneDSHBLE
import SwiftUI
import UIKit

struct TonoLinkPhoneControlSection: View {
    var boardName: String? = nil

    @State private var problems: [String]?
    @State private var usbReachable = false
    @State private var checkInFlight = false
    @State private var pendingRecheck = false
    @State private var immediateRefreshTask: Task<Void, Never>?
    @State private var bleStore = BLEDeviceStore.shared
    @ObservedObject private var store = TonoLinkUnlockStore.shared
    @State private var draft = ""
    @State private var message = ""

    /// Silent polling cadence while this section is visible on screen.
    private static let pollInterval: Duration = .seconds(3)

    /// A TonoLink board advertises itself as PhoneAgent-xxxx.
    static func applies(to deviceName: String?) -> Bool { deviceName?.hasPrefix("PhoneAgent") == true }

    private var isBoardBLEConnected: Bool {
        if let boardName, !boardName.isEmpty {
            if bleStore.devices.contains(where: {
                $0.state == "已连接" && $0.name.caseInsensitiveCompare(boardName) == .orderedSame
            }) {
                return true
            }
            if let active = TonoLinkVoiceHost.shared.activeBoardName,
               active.caseInsensitiveCompare(boardName) == .orderedSame {
                return true
            }
            return false
        }
        if TonoLinkVoiceHost.shared.isArmed { return true }
        return bleStore.devices.contains { $0.state == "已连接" && Self.applies(to: $0.name) }
    }

    var body: some View {
        Section {
            if let problems {
                if problems.isEmpty {
                    Label("手机控制：就绪", systemImage: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                        .accessibilityIdentifier("tonolink.phoneControl.ready")
                } else if !usbReachable {
                    if isBoardBLEConnected {
                        VStack(alignment: .leading, spacing: 4) {
                            Label("蓝牙已连接（语音与会议录音可用）", systemImage: "checkmark.circle.fill")
                                .foregroundStyle(.green)
                            Text("如需手机操控与投屏，请将板子插入手机 USB-C 口（若已插入，请在「设置 → 面容/触控 ID 与密码」中开启「配件」）。")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        .padding(.vertical, 2)
                    } else {
                        Label("蓝牙未连接，请先点击上方「重新连接」", systemImage: "bolt.slash")
                            .foregroundStyle(.secondary)
                    }
                } else {
                    ForEach(problems, id: \.self) { problem in
                        Label(problem, systemImage: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                    }
                }
            } else if isBoardBLEConnected {
                Label("蓝牙已连接（正在检测 USB 操控通道…）", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.green)
            } else {
                Label("蓝牙未连接，请先点击上方「重新连接」", systemImage: "bolt.slash")
                    .foregroundStyle(.secondary)
            }
            if store.hasPasscode {
                HStack {
                    Label("锁屏自动解锁：已开启", systemImage: "lock.open")
                    Spacer()
                    Button("清除密码", role: .destructive) { store.clear(); message = "已清除，自动解锁已关闭" }
                        .buttonStyle(.borderless)
                }
            } else {
                SecureField("锁屏密码（4–10 位数字），保存后自动解锁", text: $draft)
                    .keyboardType(.numberPad)
                    .accessibilityIdentifier("tonolinkUnlock.passcode")
                Button("保存密码") {
                    message = store.save(draft) ? "已保存，屏幕上出现密码页时会自动输入" : "没有保存：只支持 4–10 位数字密码"
                    draft = ""
                }
                .disabled(!TonoLinkUnlock.isValidPasscode(draft))
            }
            if !message.isEmpty { Text(message).font(.footnote).foregroundStyle(.secondary) }
            NavigationLink {
                MeetingRecordingHubView()
            } label: {
                Label("会议录音与纪要", systemImage: "waveform.and.mic")
            }
            .accessibilityIdentifier("tonolink.phoneControl.meetingRecording")
        } header: {
            Text("手机控制")
        } footer: {
            Text(store.hasPasscode
                 ? "手机任务开始时，如果镜像画面上是锁屏密码页，会通过板子的键盘输入密码。密码只存在这台手机的钥匙串里，不会显示；一天失败 \(TonoLinkUnlockStore.maxFailuresPerDay) 次后暂停。"
                 : "没有保存密码时，运行手机任务前请先解锁手机。")
        }
        .task {
            // Poll silently while visible so turning on Screen Mirroring or
            // plugging USB updates the status without leaving the page.
            while !Task.isCancelled {
                await check()
                try? await Task.sleep(for: Self.pollInterval)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            triggerImmediateRefresh(followUp: true)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
            triggerImmediateRefresh(followUp: true)
        }
        .onDisappear {
            immediateRefreshTask?.cancel()
            immediateRefreshTask = nil
            pendingRecheck = false
        }
    }

    private func triggerImmediateRefresh(followUp: Bool) {
        immediateRefreshTask?.cancel()
        immediateRefreshTask = Task { @MainActor in
            await check()
            // After toggling Screen Mirroring from Control Center, the board's
            // `/v1/phone/status` (`mirror_active`) and APV1 frame decode can
            // settle a few hundred milliseconds after iOS notifies capture.
            guard followUp, !Task.isCancelled, problems?.isEmpty != true else { return }
            try? await Task.sleep(for: .milliseconds(500))
            guard !Task.isCancelled else { return }
            await check()
        }
    }

    /// What stops the agent from controlling the phone right now, in the owner's words.
    /// Never resets `problems` back to `nil` so silent refreshes never flicker「检查中…」.
    private func check() async {
        if checkInFlight {
            pendingRecheck = true
            return
        }
        checkInFlight = true
        defer { checkInFlight = false }

        repeat {
            pendingRecheck = false
            let host = IPhoneAgentHost.shared
            let status = try? await host.hands.phoneStatus()
            guard !Task.isCancelled else { return }
            let snapshot = TonoLinkPhoneControlSnapshot(
                phoneStatus: status,
                mirrorRouteLearned: host.hands.layout.mirrorRouteLearned == true,
                screenStats: host.screen.currentStats
            )
            let found = snapshot.problems
            if usbReachable != snapshot.usbReachable {
                usbReachable = snapshot.usbReachable
            }
            if problems != found {
                problems = found
            }
        } while pendingRecheck && !Task.isCancelled
    }
}

/// Persisted user controls for XiaoZhi Link hardware console extensions
/// (TonoCard-style AI calling, call summary, voice wake, phone control).
@MainActor
@Observable
final class XiaoZhiLinkExtensionSettings {
    static let shared = XiaoZhiLinkExtensionSettings()

    private enum Keys {
        static let aiCall = "phoneDSH.xiaozhiLink.ext.aiCall"
        static let callSummary = "phoneDSH.xiaozhiLink.ext.callSummary"
        static let voiceWake = "phoneDSH.xiaozhiLink.ext.voiceWake"
        static let phoneControl = "phoneDSH.xiaozhiLink.ext.phoneControl"
    }

    var aiCallEnabled: Bool {
        didSet { UserDefaults.standard.set(aiCallEnabled, forKey: Keys.aiCall) }
    }
    var callSummaryEnabled: Bool {
        didSet { UserDefaults.standard.set(callSummaryEnabled, forKey: Keys.callSummary) }
    }
    var voiceWakeEnabled: Bool {
        didSet { UserDefaults.standard.set(voiceWakeEnabled, forKey: Keys.voiceWake) }
    }
    var phoneControlEnabled: Bool {
        didSet { UserDefaults.standard.set(phoneControlEnabled, forKey: Keys.phoneControl) }
    }

    private init() {
        let d = UserDefaults.standard
        aiCallEnabled = d.object(forKey: Keys.aiCall) as? Bool ?? false
        callSummaryEnabled = d.object(forKey: Keys.callSummary) as? Bool ?? false
        voiceWakeEnabled = d.object(forKey: Keys.voiceWake) as? Bool ?? true
        phoneControlEnabled = d.object(forKey: Keys.phoneControl) as? Bool ?? true
    }
}

/// Link console extension controls card shown inside Bot Info (top capsule sheet)
/// for XiaoZhi Link / TonoLink Device Bots.
struct XiaoZhiLinkConsoleSection: View {
    @State private var settings = XiaoZhiLinkExtensionSettings.shared

    var body: some View {
        Section {
            extensionRow(
                icon: "phone.arrow.up.right.fill",
                tint: Color(red: 0.16, green: 0.68, blue: 0.42),
                title: NativeText("AI 打电话", "AI Calling"),
                subtitle: NativeText("允许小智Link 帮你接管通话、外呼订座或查问并实时总结",
                                     "Let XiaoZhi Link handle or place calls with live voice & summary"),
                isOn: $settings.aiCallEnabled,
                identifier: "bot.info.xiaozhiLink.ext.aiCall"
            )
            extensionRow(
                icon: "waveform.and.mic",
                tint: Color(red: 0.90, green: 0.49, blue: 0.18),
                title: NativeText("通话转写与摘要", "Call transcript & summary"),
                subtitle: NativeText("通过小智Link 硬件拾音自动整理通话要点并存入记忆",
                                     "Transcribe call audio via Link hardware and save key notes"),
                isOn: $settings.callSummaryEnabled,
                identifier: "bot.info.xiaozhiLink.ext.callSummary"
            )
            extensionRow(
                icon: "waveform",
                tint: Color(red: 0.16, green: 0.48, blue: 0.96),
                title: NativeText("「你好小智」语音唤醒", "\"Hi XiaoZhi\" voice wake"),
                subtitle: NativeText("保持后台蓝牙语音监听，喊一声直接开启对话",
                                     "Keep background BLE wake-word listening active"),
                isOn: $settings.voiceWakeEnabled,
                identifier: "bot.info.xiaozhiLink.ext.voiceWake"
            )
            extensionRow(
                icon: "iphone.gen3",
                tint: Color(red: 0.45, green: 0.36, blue: 0.88),
                title: NativeText("屏幕镜像与手机操控", "Screen mirror & phone control"),
                subtitle: NativeText("插入手机插口并开启屏幕镜像后，允许小智识别屏幕并代为点按",
                                     "Allow on-screen viewing and touch actions while plugged in"),
                isOn: $settings.phoneControlEnabled,
                identifier: "bot.info.xiaozhiLink.ext.phoneControl"
            )
        } header: {
            Text(NativeText("Link 控制台 · 扩展能力", "Link Console · Extensions"))
        }
        .trackDebugPage("xiaozhi_link_console_section")
    }

    private func extensionRow(
        icon: String,
        tint: Color,
        title: String,
        subtitle: String,
        isOn: Binding<Bool>,
        identifier: String
    ) -> some View {
        Toggle(isOn: isOn) {
            HStack(alignment: .center, spacing: 11) {
                Image(systemName: icon)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(tint)
                    .frame(width: 30, height: 30)
                    .background(tint.opacity(0.14), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(subtitle)
                        .font(.system(size: 12.5))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .tint(HomeSpec.success)
        .padding(.vertical, 2)
        .accessibilityIdentifier(identifier)
    }
}
