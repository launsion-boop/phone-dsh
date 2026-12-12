// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 积分提示条（spec/v1/tono-account.md §11 规则 3、§13.9）。
//
// Shown after a cloud-origin billing answer: 「领取积分」 when the account has not
// claimed, 「积分已用完」 when it is used up — with a 「去充值」 entry only when the
// wallet says `can_topup: true` — and an amber 「请稍后再试」 for a 429
// `concurrency_limit`, which is never treated as `insufficient_credits`. The
// failed turn itself is DSH's own error; no branch here re-sends it and none
// carries a web top-up link or external payment wording (Guideline 3.1.1).

import PhoneDSH
import SwiftUI

struct CloudCreditsBanner: View {
    @State private var center = CloudCreditsCenter.shared
    @State private var showingTopup = false

    var body: some View {
        Group {
            if let notice = center.notice {
                banner(notice)
            }
        }
        .task { center.start() }
        .sheet(isPresented: $showingTopup, onDismiss: {
            // §13.9: a purchase that landed clears 「积分已用完」.
            Task { await center.topupSheetDismissed() }
        }) {
            NavigationStack {
                TonoTopupPage()
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button("关闭") { showingTopup = false }
                                .accessibilityIdentifier("credits.banner.topup.close")
                        }
                    }
            }
            .presentationDragIndicator(.visible)
        }
    }

    // MARK: - One notice

    private func banner(_ notice: CloudCreditsCenter.Notice) -> some View {
        let presentation = presentation(notice)
        return HStack(alignment: .center, spacing: 10) {
            Image(systemName: presentation.symbol)
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(presentation.tint)
                .accessibilityHidden(true)
            Text(CloudCreditsCenter.text(notice, allowsTopUp: presentation.showsTopUp))
                .font(.system(size: 13))
                .foregroundStyle(HomeSpec.textPrimary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier(presentation.textIdentifier)

            if notice == .claim {
                pill("领取积分", identifier: "credits.banner.claim") {
                    DebugTelemetry.action("billing", "banner_claim_tap",
                                          fields: ["kind": CloudCreditsCenter.noticeLabel(notice)])
                    Task { await center.claim() }
                }
                .disabled(center.claiming)
            } else if presentation.showsTopUp {
                pill("去充值", identifier: "credits.banner.topup") {
                    DebugTelemetry.action("billing", "banner_topup_tap",
                                          fields: ["kind": CloudCreditsCenter.noticeLabel(notice)])
                    showingTopup = true
                }
            }

            Button { center.dismissNotice() } label: {
                Image(systemName: "xmark")
                    .font(.caption.weight(.bold))
                    .frame(minWidth: 28, minHeight: 28)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityLabel("关闭提示")
            .accessibilityIdentifier("credits.banner.dismiss")
            .foregroundStyle(HomeSpec.textSecondary)
        }
        .padding(.horizontal, 14).padding(.vertical, 10)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(presentation.tint.opacity(0.18), lineWidth: 0.5)
        )
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.top, 6)
        .accessibilityIdentifier("credits.banner")
        .onAppear {
            DebugTelemetry.action("billing", "banner_shown", fields: [
                "kind": CloudCreditsCenter.noticeLabel(notice),
                "shows_topup": presentation.showsTopUp,
            ])
        }
    }

    /// The crisp capsule the wallet pages use for a one-tap action.
    private func pill(_ title: String, identifier: String,
                      action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 13, weight: .semibold))
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(HomeSpec.textPrimary, in: Capsule())
                .foregroundStyle(HomeSpec.page)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(identifier)
    }

    // MARK: - Presentation

    private struct Presentation {
        let symbol: String
        let tint: Color
        /// §13.9: only `insufficient_credits` + `can_topup: true` offers the page.
        let showsTopUp: Bool
        let textIdentifier: String
    }

    private func presentation(_ notice: CloudCreditsCenter.Notice) -> Presentation {
        switch notice {
        case .claim:
            return Presentation(symbol: "gift", tint: .orange, showsTopUp: false,
                                textIdentifier: "credits.banner.claimText")
        case .exhausted:
            return Presentation(symbol: "creditcard.trianglebadge.exclamationmark",
                                tint: TonoWalletChrome.warning,
                                showsTopUp: center.allowsTopUp,
                                textIdentifier: "credits.banner.exhausted")
        case .unknown:
            return Presentation(symbol: "info.circle", tint: HomeSpec.textSecondary, showsTopUp: false,
                                textIdentifier: "credits.banner.unknown")
        case .concurrencyLimited:
            return Presentation(symbol: "hourglass", tint: TonoWalletChrome.warning, showsTopUp: false,
                                textIdentifier: "credits.banner.concurrency")
        }
    }
}
