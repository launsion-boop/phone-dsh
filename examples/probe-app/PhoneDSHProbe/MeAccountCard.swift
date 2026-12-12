// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the account card at the top of 我的 and at the foot of
// the Bot drawer (spec/v1/tono-account.md §12.6 what the host shows).
//
// One card carries the account (avatar, phone tail), the balance and two
// entries, 充值 and 用量与明细. Both open the one 账户与用量 page
// (TonoAccountPage), scrolled to that section; the card itself never reads
// anything the wallet center does not already hold.

import PhoneDSH
import SwiftUI

/// Where a tap on the card goes. The host maps each to its own navigation.
enum MeAccountDestination: Hashable {
    case account, topup, usage
}

/// Layout values for the account row. Source: this file (no iOS-Android shared
/// literal yet); Android mirrors them in `AccountCardMetrics.kt`.
enum MeAccountCardSpec {
    static let inset: CGFloat = 16
    static let verticalPadding: CGFloat = 14
    static let titleSize: CGFloat = 20
    static let noteSize: CGFloat = 13
    static let balanceSize: CGFloat = 22
    static let actionHeight: CGFloat = 34
}

/// The account at the top of 我的, on the page background with no card: the
/// account with its balance on the right, then one row of actions (充值 / 用量 /
/// 明细). Tapping the first row opens 账户与用量.
/// Signed out it is one 登录 row. Colors come from HomeSpec, so it follows the
/// theme.
struct MeAccountCard: View {
    let account: TonoAccountState
    let open: (MeAccountDestination) -> Void
    /// DEBUG gallery only: draw signed in with this balance.
    var previewBalance: String?
    @State private var credits = CloudCreditsCenter.shared

    var body: some View {
        Group {
            if signedIn { signedInRow } else { signInRow }
        }
        .padding(.horizontal, MeAccountCardSpec.inset)
        .padding(.vertical, MeAccountCardSpec.verticalPadding)
        .onAppear { credits.start() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("me.account.card")
    }

    private var signedIn: Bool { account.isSignedIn || previewBalance != nil }

    /// Row 1: the account, its balance on the right. Row 2: the actions.
    private var signedInRow: some View {
        VStack(alignment: .leading, spacing: 12) {
            Button { open(.account) } label: {
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text(NativeText("Tono 账户", "Tono account"))
                        .font(.system(size: MeAccountCardSpec.titleSize, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    Spacer(minLength: 8)
                    Text(balanceText)
                        .font(.system(size: MeAccountCardSpec.balanceSize, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)
                        .contentTransition(.numericText())
                        .accessibilityIdentifier("me.account.balance")
                    Text(NativeText("积分", "credits"))
                        .font(.system(size: MeAccountCardSpec.noteSize))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(HomeSpec.iconMuted)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("me.account.header")
            HStack(spacing: 8) {
                action(NativeText("充值", "Top up"), icon: "plus", primary: true, id: "me.account.topup") { open(.topup) }
                action(NativeText("用量", "Usage"), icon: "chart.bar", primary: false, id: "me.account.usage") { open(.usage) }
                action(NativeText("明细", "Activity"), icon: "list.bullet", primary: false, id: "me.account.activity") { open(.usage) }
            }
        }
    }

    private func action(_ title: String, icon: String, primary: Bool, id: String,
                        run: @escaping () -> Void) -> some View {
        Button(action: run) {
            HStack(spacing: 5) {
                Image(systemName: icon).font(.system(size: 12, weight: .semibold))
                Text(title).font(.system(size: 14, weight: .semibold)).lineLimit(1)
            }
            .foregroundStyle(primary ? HomeSpec.primaryButtonInk : HomeSpec.textPrimary)
            .frame(maxWidth: .infinity)
            .frame(height: MeAccountCardSpec.actionHeight)
            .background(primary ? AnyShapeStyle(HomeSpec.primaryButton) : AnyShapeStyle(HomeSpec.textPrimary.opacity(0.06)),
                        in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(id)
    }

    private var signInRow: some View {
        Button { open(.account) } label: {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(NativeText("登录 Tono 账号", "Sign in to Tono"))
                        .font(.system(size: MeAccountCardSpec.titleSize, weight: .bold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(NativeText("登录后使用云端模型、语音与积分", "Cloud models, voice and credits after sign-in"))
                        .font(.system(size: MeAccountCardSpec.noteSize))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(HomeSpec.iconMuted)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("me.account.signIn")
    }

    private var balanceText: String {
        if let previewBalance { return previewBalance }
        if let wallet = credits.wallet { return TonoCreditPresentation.credits(wallet.availableMicroCredits) }
        return "—"
    }
}

#if DEBUG
/// `PDSH_DEBUG_ACCOUNT_CARD=1`: the account row in both themes, for screenshots.
struct MeAccountCardGallery: View {
    var body: some View {
        let out = TonoAccountState.signedOut(notice: nil)
        ScrollView {
            VStack(spacing: 0) {
                ForEach([ColorScheme.light, .dark], id: \.self) { scheme in
                    VStack(spacing: 8) {
                        MeAccountCard(account: out, open: { _ in }, previewBalance: "12,480")
                        MeAccountCard(account: out, open: { _ in })
                    }
                    .padding(16)
                    .frame(maxWidth: .infinity)
                    .background(HomeSpec.page)
                    .environment(\.colorScheme, scheme)
                }
            }
        }
    }
}
#endif

/// The page a card destination opens, shared by 我的 and the Bot drawer.
@ViewBuilder
func meAccountPage(_ destination: MeAccountDestination) -> some View {
    switch destination {
    case .account: TonoAccountPage()
    case .topup: TonoAccountPage(focus: TonoAccountPage.topupSection)
    case .usage: TonoAccountPage(focus: TonoAccountPage.usageSection)
    }
}

extension MeAccountDestination: Identifiable {
    var id: Self { self }
}

/// Opens a 我的 subpage through the shell's navigation path, so the shell sees
/// the push and slides the session panel away exactly as for a list row.
struct SettingsRouteOpener {
    let open: (SettingsSubpageRoute) -> Void
}

private struct SettingsRouteOpenerKey: EnvironmentKey {
    static let defaultValue: SettingsRouteOpener? = nil
}

extension EnvironmentValues {
    var settingsRouteOpener: SettingsRouteOpener? {
        get { self[SettingsRouteOpenerKey.self] }
        set { self[SettingsRouteOpenerKey.self] = newValue }
    }
}
