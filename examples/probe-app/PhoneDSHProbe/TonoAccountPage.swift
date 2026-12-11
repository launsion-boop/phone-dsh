// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Tono 账号（spec/v1/tono-account.md §3 可见状态、§10 积分、
// §12 环境切换、§13 钱包与充值入口）。
//
// 手机号 + 短信验证码登录；登录后云端模型和网页搜索用这个账号的凭据，没登录时
// 继续用粘贴的密钥。页面只显示手机号尾号、需重新验证的日期和云端 `account_id`，
// 从不显示任何令牌。充值入口只在云端 `can_topup` 为真时出现；iOS 不出现任何网页
// 充值或第三方支付入口（审核指南 3.1.1）。

import PhoneDSH
import SwiftUI

struct TonoAccountPage: View {
    @State private var state: TonoAccountState = .signedOut(notice: nil)
    @State private var environment = TonoAccountSession.shared.environment
    @State private var phone = ""
    @State private var code = ""
    @State private var challenge: TonoAccountChallenge?
    @State private var busy = false
    @State private var errorText: String?

    private let session = TonoAccountSession.shared
    @State private var cloudTasks = CloudTaskCenter.shared
    @State private var credits = CloudCreditsCenter.shared

    var body: some View {
        Form {
            if case .signedIn(let summary) = state {
                Section("当前账号") {
                    LabeledContent("手机号", value: summary.phoneHint.map { "尾号 \($0)" } ?? "已登录")
                    LabeledContent("需重新验证", value: summary.reverifyAt.formatted(date: .abbreviated, time: .omitted))
                    if let accountID = credits.cloudAccountID {
                        LabeledContent("账号 ID", value: accountID)
                            .textSelection(.enabled)
                            .accessibilityIdentifier("tonoAccount.accountID")
                    }
                }
                creditsSection
                entriesSection
                Section {
                    Button("退出登录", role: .destructive) { signOut() }.disabled(busy)
                } footer: {
                    Text("退出后，云端模型和网页搜索改用你在「模型服务」和「网页搜索」里粘贴的密钥。")
                }
            } else {
                Section {
                    TextField("手机号", text: $phone)
                        .keyboardType(.phonePad).textContentType(.telephoneNumber)
                    Button("获取验证码") { requestCode() }.disabled(busy)
                    if challenge != nil {
                        TextField("验证码", text: $code)
                            .keyboardType(.numberPad).textContentType(.oneTimeCode)
                        Button("登录") { signIn() }.disabled(busy)
                    }
                } header: {
                    Text("手机号登录")
                } footer: {
                    Text(statusText)
                        .foregroundStyle(errorText == nil ? Color.secondary : Color.red)
                }
            }
            if environment.isDevelopment {
                Section {
                    Text(TonoEnvironment.developmentWarning)
                        .font(.footnote)
                        .foregroundStyle(.orange)
                        .accessibilityIdentifier("tonoAccount.devWarning")
                }
            }
            environmentSection
            cloudTaskSection
        }
        .navigationTitle("Tono 账号")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            for await value in await session.states() {
                state = value
                environment = session.environment
                if case .signedIn = value {
                    await credits.refresh()
                    await TonoAppleIAPManager.shared.accountDidSignIn()
                }
            }
        }
        .onAppear {
            credits.start()
            environment = session.environment
        }
    }

    /// §13.1: 剩余积分, the debt banner, 领取 while `claimable`; the top-up entry only
    /// while the cloud's `can_topup` is true.
    @ViewBuilder
    private var creditsSection: some View {
        if !credits.unavailable {
            Section {
                LabeledContent("剩余积分", value: credits.wallet?.displayCredits ?? "—")
                    .accessibilityIdentifier("tonoAccount.credits.available")
                if let debt = credits.wallet?.displayDebt {
                    Label("已欠费 \(debt) 积分，充值后先抵扣", systemImage: "exclamationmark.triangle")
                        .font(.footnote)
                        .foregroundStyle(.orange)
                        .accessibilityIdentifier("tonoAccount.credits.debt")
                }
                if credits.wallet?.allowsTopUp == true {
                    NavigationLink {
                        TonoTopupPage()
                    } label: {
                        Label("充值", systemImage: "creditcard")
                    }
                    .accessibilityIdentifier("tonoAccount.credits.topup")
                }
                if credits.wallet?.claimable == true {
                    Button("领取积分") { Task { await credits.claim() } }
                        .disabled(credits.claiming)
                        .accessibilityIdentifier("tonoAccount.credits.claim")
                }
            } header: {
                Text("积分")
            } footer: {
                Text(credits.errorText ?? "云端模型、语音和网页搜索按用量扣积分。每个账号可以领取一次。")
                    .foregroundStyle(credits.errorText == nil ? Color.secondary : Color.red)
            }
        }
    }

    /// The three read-only cloud pages (§13.3–§13.8).
    private var entriesSection: some View {
        Section {
            NavigationLink {
                TonoWalletLedgerPage()
            } label: {
                Label("积分流水", systemImage: "list.bullet.rectangle")
            }
            .accessibilityIdentifier("tonoAccount.ledger")
            NavigationLink {
                TonoTopupOrdersPage()
            } label: {
                Label("充值记录", systemImage: "bag")
            }
            .accessibilityIdentifier("tonoAccount.orders")
            NavigationLink {
                TonoUsageSummaryPage()
            } label: {
                Label("用量统计", systemImage: "chart.bar")
            }
            .accessibilityIdentifier("tonoAccount.usage")
        } header: {
            Text("明细")
        }
    }

    /// §12: the two deployments switch as one value. A Release build keeps the
    /// production deployment only.
    private var environmentSection: some View {
        Section {
            #if DEBUG
            Picker("环境", selection: Binding(
                get: { environment },
                set: { value in switchEnvironment(to: value) })) {
                ForEach(TonoEnvironment.allCases, id: \.self) { value in
                    Text(value.title).tag(value)
                }
            }
            .pickerStyle(.segmented)
            .accessibilityIdentifier("tonoAccount.environment")
            #else
            LabeledContent("环境", value: environment.title)
            #endif
        } header: {
            Text("环境")
        } footer: {
            Text(environment.isDevelopment
                 ? TonoEnvironment.developmentWarning
                 : "账号、钱包和充值都在同一套地址上；切换环境会重新读取该环境的登录状态。")
        }
    }

    /// The phone task queue switch (spec/v1/cloud-tasks.md §7), off until the user turns it on.
    private var cloudTaskSection: some View {
        Section {
            Toggle("接收其他设备的任务", isOn: Binding(
                get: { cloudTasks.enabled },
                set: { value in Task { await cloudTasks.setEnabled(value) } }))
                .disabled(cloudTasks.busy)
                .accessibilityIdentifier("tonoAccount.cloudTasks.toggle")
            LabeledContent("状态", value: cloudTasks.statusText)
                .accessibilityIdentifier("tonoAccount.cloudTasks.status")
        } header: {
            Text("云端任务")
        } footer: {
            Text("开启后，你在其他已登录设备上留给这台手机的任务，会加密保存在云端，直到这台手机取走。任务在这台手机上运行，需要权限时仍会照常询问你。")
        }
    }

    private var statusText: String {
        if let errorText { return errorText }
        if case .signedOut(let notice?) = state {
            return notice == .reverifyRequired ? "登录已满 180 天，请重新验证手机号。" : "登录已失效，请重新登录。"
        }
        if let hint = challenge?.phoneHint { return "验证码已发送到尾号 \(hint) 的手机。" }
        return "登录后，云端模型和网页搜索按账号使用；没登录时继续用粘贴的密钥。"
    }

    private func requestCode() {
        busy = true; errorText = nil
        Task {
            defer { busy = false }
            do {
                challenge = try await session.requestCode(phone: phone)
                code = ""
                await session.clearNotice()
            } catch { errorText = error.localizedDescription }
        }
    }

    private func signIn() {
        guard let challenge else { return }
        busy = true; errorText = nil
        Task {
            defer { busy = false }
            do {
                try await session.signIn(challenge, code: code)
                // 号码和验证码只在登录这一步需要，用完就清掉。
                phone = ""; code = ""; self.challenge = nil
            } catch { errorText = error.localizedDescription }
        }
    }

    private func signOut() {
        busy = true; errorText = nil
        Task {
            defer { busy = false }
            // The cloud forgets this phone while the token still works; then the session
            // is cleared and that account's admitted tasks are cancelled.
            await cloudTasks.accountWillSignOut()
            await TonoAppleIAPManager.shared.accountDidSignOut()
            await session.signOut()
            await cloudTasks.accountDidSignOut()
            credits.environmentDidChange()
        }
    }

    /// §12: persist the choice, drop the other deployment's in-memory state and
    /// re-read this one's session record. Nothing derived from the old deployment
    /// survives the switch — including the `app_account_token` and the wallet.
    private func switchEnvironment(to value: TonoEnvironment) {
        guard value != environment else { return }
        environment = value
        errorText = nil
        phone = ""; code = ""; challenge = nil
        Task {
            TonoEnvironmentSelection.shared.select(value)
            await TonoAppleIAPManager.shared.accountDidSignOut(environmentChanged: true)
            await session.switchEnvironment(to: value)
            credits.environmentDidChange()
            await credits.refresh()
        }
    }
}
