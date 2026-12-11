// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Tono 账号（spec/v1/tono-account.md §3 可见状态、§10 积分、
// §12 环境切换、§13 钱包与充值入口）。
//
// 手机号 + 短信验证码登录；登录后云端模型和网页搜索用这个账号的凭据，没登录时
// 继续用粘贴的密钥。页面只显示手机号尾号、需重新验证的日期和云端 `account_id`，
// 从不显示任何令牌。充值入口只在云端 `can_topup` 为真时出现；iOS 不出现任何网页
// 充值或第三方支付入口（审核指南 3.1.1）。
//
// 视觉：分组卡片（Hairline 0.5pt、16pt 圆角、16pt 横向留白）+ 顶部钱包主卡
// （36pt 等宽字数余额）+ 一张统一的「明细」卡。整页可下拉刷新。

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
    @State private var confirmSignOut = false
    /// §12: a deployment switch drops the other side's session, so it asks first.
    @State private var pendingEnvironment: TonoEnvironment?

    private let session = TonoAccountSession.shared
    @State private var cloudTasks = CloudTaskCenter.shared
    @State private var credits = CloudCreditsCenter.shared

    var body: some View {
        TonoWalletPage(refresh: { await refreshAll() }) {
            if case .signedIn(let summary) = state {
                walletHero
                recordsCard
                accountCard(summary)
                cloudTaskCard
                environmentCard
                signOutButton
            } else {
                signInCard
                cloudTaskCard
                environmentCard
            }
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
        .trackDebugPage("tono_account_page")
    }

    // MARK: - Hero wallet card

    /// The one place the balance is shown: a calm card, not a cramped Form row.
    private var walletHero: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .firstTextBaseline) {
                Text("剩余积分")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                Spacer(minLength: 8)
                if environment.isDevelopment {
                    TonoPill(text: "测试环境", tint: TonoWalletChrome.warning, symbol: "hammer.fill")
                }
            }

            if credits.unavailable {
                Text("当前环境暂未开放积分钱包")
                    .font(.system(size: 15))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .accessibilityIdentifier("wallet.hero.balance")
            } else if let wallet = credits.wallet {
                balanceLine(wallet)
            } else if let error = credits.errorText {
                Text(error)
                    .font(.system(size: 14))
                    .foregroundStyle(TonoWalletChrome.danger)
                    .accessibilityIdentifier("wallet.hero.balance")
            } else {
                TonoSkeletonRows(count: 1)
                    .accessibilityIdentifier("wallet.hero.balance")
            }

            if let debt = credits.wallet?.displayDebt {
                TonoInlineNotice(
                    text: "已欠费 \(TonoCreditPresentation.grouped(debt)) 积分，充值后将优先抵扣",
                    symbol: "exclamationmark.triangle.fill",
                    tint: TonoWalletChrome.warning,
                    fill: TonoWalletChrome.warningFill,
                    identifier: "wallet.hero.debt"
                )
            }

            actionRow
            // The QA pass could not tell「已领取」from「入口没了」: say it.
            if let wallet = credits.wallet, !wallet.claimable {
                Text(wallet.allowsTopUp
                     ? "本账号已领取过赠送积分，之后的积分可通过充值获取。"
                     : "本账号已领取过赠送积分。")
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("wallet.hero.claimState")
            }
        }
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(TonoWalletChrome.cardFill, in: RoundedRectangle(cornerRadius: TonoWalletChrome.heroRadius, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: TonoWalletChrome.heroRadius, style: .continuous)
                .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
        )
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("wallet.hero")
    }

    private func balanceLine(_ wallet: TonoCloudWallet) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 6) {
            Text(TonoCreditPresentation.credits(wallet.availableMicroCredits))
                .font(.system(size: 36, weight: .bold, design: .rounded))
                .monospacedDigit()
                .foregroundStyle(HomeSpec.textPrimary)
                .lineLimit(1)
                .minimumScaleFactor(0.6)
                .accessibilityIdentifier("wallet.hero.balance")
            Text("积分")
                .font(.system(size: 15))
                .foregroundStyle(HomeSpec.textSecondary)
        }
    }

    @ViewBuilder
    private var actionRow: some View {
        let claimable = credits.wallet?.claimable == true
        let canTopUp = credits.wallet?.allowsTopUp == true
        if claimable || canTopUp {
            HStack(spacing: 10) {
                if claimable {
                    Button {
                        Task { await credits.claim() }
                    } label: {
                        HStack(spacing: 6) {
                            if credits.claiming {
                                ProgressView().controlSize(.small).tint(TonoWalletChrome.accentInk)
                                Text("正在领取…")
                            } else {
                                Image(systemName: "sparkles")
                                    .font(.system(size: 13, weight: .semibold))
                                Text("免费领取积分")
                            }
                        }
                    }
                    .buttonStyle(TonoActionButtonStyle(emphasis: .filled))
                    .disabled(credits.claiming)
                    .accessibilityIdentifier("wallet.btn.claim")
                }
                if canTopUp {
                    NavigationLink {
                        TonoTopupPage()
                    } label: {
                        VStack(spacing: 0) {
                            Text("充值积分")
                            Text("¥6 起")
                                .font(.system(size: 11, weight: .regular))
                                .opacity(0.7)
                        }
                    }
                    .buttonStyle(TonoActionButtonStyle(emphasis: claimable ? .tinted : .filled))
                    .accessibilityIdentifier("wallet.btn.topup")
                }
            }
        }
    }

    // MARK: - Records

    private var recordsCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "明细与用量")
            TonoRowCard {
                TonoNavigationRow(symbol: "list.bullet.rectangle.portrait",
                                  tint: HomeSpec.textPrimary,
                                  title: "积分明细",
                                  subtitle: "查看领取、充值与每次对话消耗",
                                  identifier: "wallet.row.ledger") {
                    TonoWalletLedgerPage()
                }
                TonoRowDivider()
                TonoNavigationRow(symbol: "creditcard",
                                  tint: HomeSpec.textPrimary,
                                  title: "充值记录",
                                  subtitle: "查看苹果内购订单与到账状态",
                                  identifier: "wallet.row.orders") {
                    TonoTopupOrdersPage()
                }
                TonoRowDivider()
                TonoNavigationRow(symbol: "chart.bar.xaxis",
                                  tint: HomeSpec.textPrimary,
                                  title: "用量统计",
                                  subtitle: "近 30 天按天消耗趋势",
                                  identifier: "wallet.row.usage") {
                    TonoUsageSummaryPage()
                }
            }
        }
    }

    // MARK: - Account info

    private func accountCard(_ summary: TonoAccountSummary) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "账号")
            TonoRowCard {
                TonoValueRow(title: "手机号",
                             value: summary.phoneHint.map { "+86 •••• \($0)" } ?? "已登录",
                             identifier: "wallet.account.phone")
                TonoRowDivider(leadingInset: 16)
                TonoValueRow(title: "需重新验证",
                             value: TonoCreditPresentation.day(summary.reverifyAt),
                             identifier: "wallet.account.reverify")
                TonoRowDivider(leadingInset: 16)
                HStack(spacing: 10) {
                    Text("云端账号 ID")
                        .font(.system(size: 15))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                    if let accountID = credits.cloudAccountID {
                        Text(accountID)
                            .font(.system(size: 12.5, design: .monospaced))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .accessibilityIdentifier("wallet.account.cloudID")
                        TonoCopyCapsule(value: accountID, identifier: "wallet.btn.copyAccountId")
                    } else {
                        Text("—")
                            .font(.system(size: 15))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 13)
            }
        }
    }

    private var signOutButton: some View {
        Button(role: .destructive) {
            confirmSignOut = true
        } label: {
            Text("退出登录")
                .font(.system(size: 15.5, weight: .medium))
                .foregroundStyle(TonoWalletChrome.danger)
                .frame(maxWidth: .infinity)
                .frame(height: 46)
        }
        .buttonStyle(.plain)
        .background(TonoWalletChrome.cardFill, in: RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous)
                .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
        )
        .disabled(busy)
        .accessibilityIdentifier("wallet.btn.signOut")
        .alert("退出登录？", isPresented: $confirmSignOut) {
            Button("取消", role: .cancel) {}
            Button("退出登录", role: .destructive) { signOut() }
        } message: {
            Text("退出后，云端模型和网页搜索改用你在「模型服务」和「网页搜索」里粘贴的密钥。")
        }
    }

    // MARK: - Signed-out form

    private var signInCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "手机号登录")
            TonoRowCard {
                HStack(spacing: 10) {
                    Text("手机号")
                        .font(.system(size: 15))
                        .foregroundStyle(HomeSpec.textPrimary)
                    TextField("", text: $phone, prompt: Text("11 位手机号"))
                        .keyboardType(.phonePad)
                        .textContentType(.telephoneNumber)
                        .multilineTextAlignment(.trailing)
                        .accessibilityIdentifier("wallet.signIn.phone")
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 13)
                TonoRowDivider(leadingInset: 16)
                Button {
                    requestCode()
                } label: {
                    HStack(spacing: 8) {
                        SettingsRowLabel(title: "获取验证码", icon: "message")
                        if busy { ProgressView().controlSize(.small) }
                    }
                }
                .buttonStyle(.plain)
                .disabled(busy)
                .padding(.horizontal, 16)
                .padding(.vertical, 13)
                .accessibilityIdentifier("wallet.signIn.requestCode")
                if challenge != nil {
                    TonoRowDivider(leadingInset: 16)
                    HStack(spacing: 10) {
                        Text("验证码")
                            .font(.system(size: 15))
                            .foregroundStyle(HomeSpec.textPrimary)
                        TextField("", text: $code, prompt: Text("短信验证码"))
                            .keyboardType(.numberPad)
                            .textContentType(.oneTimeCode)
                            .multilineTextAlignment(.trailing)
                            .accessibilityIdentifier("wallet.signIn.code")
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 13)
                    TonoRowDivider(leadingInset: 16)
                    Button("登录") { signIn() }
                        .font(.system(size: 15.5, weight: .semibold))
                        .buttonStyle(.plain)
                        .disabled(busy)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 13)
                        .accessibilityIdentifier("wallet.signIn.submit")
                }
            }
            HStack(spacing: 8) {
                Image(systemName: errorText == nil ? "info.circle" : "exclamationmark.circle")
                    .font(.system(size: 12, weight: .semibold))
                Text(statusText)
                    .font(.system(size: 12.5))
                    .fixedSize(horizontal: false, vertical: true)
            }
            .foregroundStyle(errorText == nil ? HomeSpec.textSecondary : TonoWalletChrome.danger)
            .padding(.horizontal, 4)
            .padding(.top, 8)
            .accessibilityIdentifier("wallet.signIn.status")
        }
    }

    // MARK: - Cloud tasks

    private var cloudTaskCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "云端任务")
            TonoRowCard {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("接收其他设备的任务")
                            .font(.system(size: 15))
                            .foregroundStyle(HomeSpec.textPrimary)
                        Text(cloudTasks.statusText)
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                    Spacer(minLength: 8)
                    Toggle("", isOn: Binding(
                        get: { cloudTasks.enabled },
                        set: { value in Task { await cloudTasks.setEnabled(value) } }))
                        .labelsHidden()
                        .disabled(cloudTasks.busy)
                        .accessibilityIdentifier("tonoAccount.cloudTasks.toggle")
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                Text("开启后，你在其他已登录设备上留给这台手机的任务，会加密保存在云端，直到这台手机取走。任务在这台手机上运行，需要权限时仍会照常询问你。")
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 14)
            }
        }
    }

    // MARK: - Environment

    /// §12: the two deployments switch as one value. A Release build keeps the
    /// production deployment only.
    private var environmentCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "环境")
            TonoRowCard {
                #if DEBUG
                VStack(alignment: .leading, spacing: 10) {
                    Picker("环境", selection: Binding(
                        get: { environment },
                        set: { value in
                            guard value != environment else { return }
                            pendingEnvironment = value
                        })) {
                        ForEach(TonoEnvironment.allCases, id: \.self) { value in
                            Text(value.title).tag(value)
                        }
                    }
                    .pickerStyle(.segmented)
                    .accessibilityIdentifier("wallet.env.picker")
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 13)
                #else
                TonoValueRow(title: "环境", value: environment.title, identifier: "wallet.env.value")
                #endif
                Text(environment.isDevelopment
                     ? TonoEnvironment.developmentWarning
                     : "账号、钱包和充值都在同一套地址上；切换环境会重新读取该环境的登录状态。")
                    .font(.system(size: 12))
                    .foregroundStyle(environment.isDevelopment ? TonoWalletChrome.warning : HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 14)
                    .accessibilityIdentifier("tonoAccount.devWarning")
            }
        }
        .alert(
            "切换到\(pendingEnvironment?.title ?? "")？",
            isPresented: Binding(
                get: { pendingEnvironment != nil },
                set: { if !$0 { pendingEnvironment = nil } }
            )
        ) {
            Button("取消", role: .cancel) { pendingEnvironment = nil }
            Button("切换环境") {
                if let target = pendingEnvironment {
                    pendingEnvironment = nil
                    switchEnvironment(to: target)
                }
            }
        } message: {
            Text("切换后将使用对应环境的独立账号登录态，测试环境暂不支持模型对话与语音，是否切换？")
        }
    }

    // MARK: - Texts

    private var statusText: String {
        if let errorText { return errorText }
        if case .signedOut(let notice?) = state {
            return notice == .reverifyRequired ? "登录已满 180 天，请重新验证手机号。" : "登录已失效，请重新登录。"
        }
        if let hint = challenge?.phoneHint { return "验证码已发送到尾号 \(hint) 的手机。" }
        return "登录后，云端模型和网页搜索按账号使用；没登录时继续用粘贴的密钥。"
    }

    // MARK: - Actions

    /// Pull-to-refresh: balance, claim state and the account snapshot.
    private func refreshAll() async {
        state = session.state
        environment = session.environment
        let signedIn = { if case .signedIn = state { return true } else { return false } }()
        DebugTelemetry.action("account", "refresh", fields: [
            "signed_in": signedIn,
            "env": environment.rawValue,
        ])
        if case .signedIn = state {
            await credits.refresh()
            await TonoAppleIAPManager.shared.sweepUnfinished()
        }
    }

    private func requestCode() {
        busy = true; errorText = nil
        let startedAt = Date()
        DebugTelemetry.action("account", "otp_request", fields: [
            "env": TonoEnvironmentSelection.shared.current.rawValue,
            "phone_length": phone.count,
        ])
        Task {
            defer { busy = false }
            do {
                challenge = try await session.requestCode(phone: phone)
                code = ""
                await session.clearNotice()
                DebugTelemetry.result("account", "otp_request", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      fields: ["has_hint": challenge?.phoneHint != nil])
            } catch {
                errorText = error.localizedDescription
                DebugTelemetry.result("account", "otp_request", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription)
            }
        }
    }

    private func signIn() {
        guard let challenge else { return }
        busy = true; errorText = nil
        let startedAt = Date()
        DebugTelemetry.action("account", "sign_in", fields: [
            "env": TonoEnvironmentSelection.shared.current.rawValue,
            "code_length": code.count,
        ])
        Task {
            defer { busy = false }
            do {
                try await session.signIn(challenge, code: code)
                // 号码和验证码只在登录这一步需要，用完就清掉。
                phone = ""; code = ""; self.challenge = nil
                DebugTelemetry.result("account", "sign_in", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      fields: ["env": TonoEnvironmentSelection.shared.current.rawValue])
            } catch {
                errorText = error.localizedDescription
                DebugTelemetry.result("account", "sign_in", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription,
                                      fields: ["env": TonoEnvironmentSelection.shared.current.rawValue])
            }
        }
    }

    private func signOut() {
        busy = true; errorText = nil
        let startedAt = Date()
        // §13.5: this is the revoke path, not a local logout — the cloud forgets
        // the phone first, then the session is cleared and the tasks cancelled.
        DebugTelemetry.action("account", "sign_out", fields: [
            "env": TonoEnvironmentSelection.shared.current.rawValue,
            "path": "revoke",
        ])
        Task {
            defer { busy = false }
            // The cloud forgets this phone while the token still works; then the session
            // is cleared and that account's admitted tasks are cancelled.
            await cloudTasks.accountWillSignOut()
            await TonoAppleIAPManager.shared.accountDidSignOut()
            await session.signOut()
            await cloudTasks.accountDidSignOut()
            credits.environmentDidChange()
            DebugTelemetry.result("account", "sign_out", ok: true,
                                  durationMs: DebugTelemetry.ms(since: startedAt),
                                  fields: ["path": "revoke"])
        }
    }

    /// §12: persist the choice, drop the other deployment's in-memory state and
    /// re-read this one's session record. Nothing derived from the old deployment
    /// survives the switch — including the `app_account_token` and the wallet.
    private func switchEnvironment(to value: TonoEnvironment) {
        guard value != environment else { return }
        let from = environment
        environment = value
        errorText = nil
        phone = ""; code = ""; challenge = nil
        DebugTelemetry.action("account", "environment_switch", fields: [
            "from": from.rawValue,
            "to": value.rawValue,
        ])
        Task {
            TonoEnvironmentSelection.shared.select(value)
            await TonoAppleIAPManager.shared.accountDidSignOut(environmentChanged: true)
            await session.switchEnvironment(to: value)
            credits.environmentDidChange()
            await credits.refresh()
            DebugTelemetry.action("account", "environment_switch_done", fields: [
                "from": from.rawValue,
                "to": value.rawValue,
            ])
        }
    }
}
