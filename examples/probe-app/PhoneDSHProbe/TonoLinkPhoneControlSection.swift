// SPDX-License-Identifier: MIT
// The TonoLink phone-control panel (device-panel.md §4.3, tonolink-board.md §4.4): hardware
// readiness, and the one input the owner gives, the lock-screen passcode. Saving it is the
// consent to type it when the mirrored screen shows the passcode page.
import PhoneDSHBLE
import SwiftUI
import UIKit

struct TonoLinkPhoneControlSection: View {
    @Environment(\.scenePhase) private var scenePhase
    @State private var problems: [String]?
    @State private var checkInFlight = false
    @State private var pendingRecheck = false
    @State private var immediateRefreshTask: Task<Void, Never>?
    @ObservedObject private var store = TonoLinkUnlockStore.shared
    @State private var draft = ""
    @State private var message = ""

    /// Silent polling cadence while this section is visible on screen.
    private static let pollInterval: Duration = .seconds(2)

    /// A TonoLink board advertises itself as PhoneAgent-xxxx.
    static func applies(to deviceName: String?) -> Bool { deviceName?.hasPrefix("PhoneAgent") == true }

    var body: some View {
        Section {
            if let problems {
                if problems.isEmpty {
                    Label("手机控制：就绪", systemImage: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                        .accessibilityIdentifier("tonolink.phoneControl.ready")
                }
                ForEach(problems, id: \.self) { problem in
                    Label(problem, systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                }
            } else {
                Label("检查中…", systemImage: "hourglass")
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
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                triggerImmediateRefresh(followUp: true)
            }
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
            if problems != found {
                problems = found
            }
        } while pendingRecheck && !Task.isCancelled
    }
}
