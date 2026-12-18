// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the account card at the top of 我的 and at the foot of
// the Bot drawer (spec/v1/tono-account.md §12.6 what the host shows).
//
// One card carries the account (avatar, phone tail), the balance and two
// entries, 充值 and 用量与明细. Both open the one 账户与用量 page
// (TonoAccountPage); 充值 also raises the top-up sheet. The card itself never reads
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
    static let balanceSize: CGFloat = 32
    static let actionHeight: CGFloat = 34
}

/// The account at the top of 我的, on the page background with no card: the
/// account with its balance on the right, then one row of actions (充值 / 用量明细). Tapping the first row opens 账户与用量.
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
        // Each time 我的 opens, and when the account signs in: read the balance.
        .task(id: account.isSignedIn) {
            if account.isSignedIn { await credits.refresh() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("me.account.card")
    }

    private var signedIn: Bool { account.isSignedIn || previewBalance != nil }

    /// Row 1: 用量明细 with its arrow. Row 2: the balance, 充值 on the right.
    private var signedInRow: some View {
        VStack(alignment: .leading, spacing: 6) {
            Button { open(.usage) } label: {
                HStack(spacing: 6) {
                    Text(NativeText("Tono 账户", "Tono account"))
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                    Text(NativeText("用量明细", "Usage & activity"))
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(HomeSpec.iconMuted)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("me.account.usage")
            HStack(alignment: .center, spacing: 12) {
                Text(balanceText)
                    .font(.system(size: MeAccountCardSpec.balanceSize, weight: .bold))
                    .monospacedDigit()
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                    .contentTransition(.numericText())
                    .accessibilityIdentifier("me.account.balance")
                Spacer(minLength: 8)
                Button { open(.topup) } label: {
                    Text(NativeText("充值", "Top up"))
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(height: MeAccountCardSpec.actionHeight)
                        .background(HomeSpec.textPrimary.opacity(0.06), in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("me.account.topup")
            }
        }
    }

    private var signInRow: some View {
        Button { open(.account) } label: {
            HStack(spacing: 12) {
                Text(NativeText("登录 Tono 账号", "Sign in to Tono"))
                    .font(.system(size: MeAccountCardSpec.titleSize, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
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
