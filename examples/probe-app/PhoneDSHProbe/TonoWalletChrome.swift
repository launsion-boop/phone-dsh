// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — the shared chrome of the Tono wallet pages.
//
// The wallet, top-up, ledger, orders and usage screens all read as one surface:
// grouped inset cards on `HomeSpec.page`, `0.5pt` hairlines, 16pt card corners,
// 12pt buttons, 28×28 rounded-square SF Symbol badges and grouped thousands for
// every amount. Keeping the pieces here is what stops the six pages from drifting
// into six different card styles (docs/design/ios-home-design-spec.md tokens).

import PhoneDSH
import SwiftUI
import UIKit

enum TonoWalletChrome {
    static let cardRadius: CGFloat = 16
    static let heroRadius: CGFloat = 18
    static let buttonRadius: CGFloat = 12
    static let hairline: CGFloat = 0.5
    static let horizontalPadding: CGFloat = 16
    static let page = HomeSpec.page
    static let cardFill = HomeSpec.surface
    static let hairlineColor = HomeSpec.borderList
    static let accent = HomeSpec.primaryButton
    static let accentInk = HomeSpec.primaryButtonInk
    static let danger = Color(red: 0xC0 / 255, green: 0x39 / 255, blue: 0x2B / 255)
    static let warning = Color(red: 0xB1 / 255, green: 0x6B / 255, blue: 0x0F / 255)
    static let warningFill = Color(red: 0xFD / 255, green: 0xF3 / 255, blue: 0xE3 / 255)
    static let accentFill = HomeSpec.primaryButton.opacity(0.06)

    /// The one page background + scroll chrome every wallet page uses.
    static var pageBackground: Color { HomeSpec.page }
}

// MARK: - Card

/// A grouped inset card: `cardFill`, 16pt corners, one hairline border.
struct TonoCard<Content: View>: View {
    var padding: CGFloat = 16
    var radius: CGFloat = TonoWalletChrome.cardRadius
    @ViewBuilder var content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 0) { content }
            .padding(padding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(TonoWalletChrome.cardFill, in: RoundedRectangle(cornerRadius: radius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: radius, style: .continuous)
                    .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
            )
    }
}

/// A card whose rows are separated by `0.5pt` hairlines and share the tap area.
struct TonoRowCard<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 0) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(TonoWalletChrome.cardFill, in: RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous)
                    .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
            )
    }
}

/// A hairline between two rows of a `TonoRowCard`, inset past the icon badge.
struct TonoRowDivider: View {
    var leadingInset: CGFloat = 60

    var body: some View {
        Rectangle()
            .fill(TonoWalletChrome.hairlineColor)
            .frame(height: TonoWalletChrome.hairline)
            .padding(.leading, leadingInset)
    }
}

/// The muted caption above a card, matching the grouped-list section headers.
struct TonoSectionLabel: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(HomeSpec.textSecondary)
            .padding(.leading, 4)
            .padding(.bottom, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

// MARK: - Rows

/// A `28×28` rounded-square tinted SF Symbol badge, iOS Settings polish.
struct TonoIconBadge: View {
    let symbol: String
    var tint: Color = TonoWalletChrome.accent

    var body: some View {
        RoundedRectangle(cornerRadius: 8, style: .continuous)
            .fill(tint.opacity(0.12))
            .frame(width: 28, height: 28)
            .overlay(
                Image(systemName: symbol)
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(tint)
            )
            .accessibilityHidden(true)
    }
}

/// One navigation row: badge, title, subtitle, chevron.
struct TonoNavigationRow<Destination: View>: View {
    let symbol: String
    let tint: Color
    let title: String
    let subtitle: String?
    let identifier: String
    @ViewBuilder var destination: Destination

    var body: some View {
        NavigationLink {
            destination
        } label: {
            HStack(spacing: 12) {
                TonoIconBadge(symbol: symbol, tint: tint)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    if let subtitle {
                        Text(subtitle)
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.system(size: 12.5, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPlaceholder.opacity(0.7))
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 13)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(identifier)
    }
}

/// A label/value row inside a card.
struct TonoValueRow: View {
    let title: String
    let value: String
    var valueColor: Color = HomeSpec.textSecondary
    var titleColor: Color = HomeSpec.textPrimary
    var monospaced = false
    var truncation: Text.TruncationMode = .tail
    var identifier: String?

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(title)
                .font(.system(size: 15))
                .foregroundStyle(titleColor)
            Spacer(minLength: 8)
            Text(value)
                .font(.system(size: 15, design: monospaced ? .monospaced : .default))
                .foregroundStyle(valueColor)
                .monospacedDigit()
                .lineLimit(1)
                .truncationMode(truncation)
                .multilineTextAlignment(.trailing)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 13)
        .accessibilityIdentifier(identifier ?? "")
    }
}

// MARK: - Badges and buttons

/// A small tinted pill (「测试环境」, order status, package hint).
struct TonoPill: View {
    let text: String
    var tint: Color = HomeSpec.textSecondary
    var fillOpacity: Double = 0.10
    var symbol: String?

    var body: some View {
        HStack(spacing: 4) {
            if let symbol {
                Image(systemName: symbol).font(.system(size: 10, weight: .bold))
            }
            Text(text)
                .font(.system(size: 11.5, weight: .semibold))
                .monospacedDigit()
        }
        .foregroundStyle(tint)
        .padding(.horizontal, 8)
        .padding(.vertical, 3.5)
        .background(tint.opacity(fillOpacity), in: Capsule())
    }
}

/// `12pt`-corner action button used inside a card (`46pt`) and as the page CTA (`50pt`).
struct TonoActionButtonStyle: ButtonStyle {
    enum Emphasis { case filled, tinted, outlined }

    var emphasis: Emphasis = .filled
    var height: CGFloat = 46
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 15.5, weight: .semibold))
            .foregroundStyle(emphasis == .filled ? TonoWalletChrome.accentInk : HomeSpec.textPrimary)
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .background(background, in: RoundedRectangle(cornerRadius: TonoWalletChrome.buttonRadius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: TonoWalletChrome.buttonRadius, style: .continuous)
                    .strokeBorder(emphasis == .outlined ? TonoWalletChrome.hairlineColor : .clear,
                                  lineWidth: TonoWalletChrome.hairline)
            )
            .opacity(isEnabled ? (configuration.isPressed ? 0.75 : 1) : 0.35)
    }

    private var background: Color {
        switch emphasis {
        case .filled: return TonoWalletChrome.accent
        case .tinted: return TonoWalletChrome.accent.opacity(0.08)
        case .outlined: return HomeSpec.textPrimary.opacity(0.03)
        }
    }
}

/// A `复制` capsule that flips to `已复制 ✓` for 1.5s with haptic feedback.
struct TonoCopyCapsule: View {
    let value: String
    var label: String = "复制"
    var copiedLabel: String = "已复制 ✓"
    var identifier: String?

    @State private var copied = false
    @State private var resetTask: Task<Void, Never>?

    var body: some View {
        Button {
            UIPasteboard.general.string = value
            UINotificationFeedbackGenerator().notificationOccurred(.success)
            copied = true
            resetTask?.cancel()
            resetTask = Task {
                try? await Task.sleep(for: .seconds(1.5))
                guard !Task.isCancelled else { return }
                copied = false
            }
        } label: {
            Text(copied ? copiedLabel : label)
                .font(.system(size: 12.5, weight: .semibold))
                .foregroundStyle(copied ? HomeSpec.success : HomeSpec.textSecondary)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(
                    (copied ? HomeSpec.success : HomeSpec.textSecondary).opacity(0.10),
                    in: Capsule()
                )
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(identifier ?? "")
        .onDisappear { resetTask?.cancel() }
    }
}

// MARK: - Page scaffolding

/// The scroll chrome every wallet page shares: the page background, 16pt margins,
/// a 12–16pt vertical rhythm and pull-to-refresh.
struct TonoWalletPage<Content: View>: View {
    var refresh: (() async -> Void)? = nil
    /// An `.id(...)` inside the content to scroll to once the page appears.
    var scrollTarget: String? = nil
    @ViewBuilder var content: Content

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 20) { content }
                    .padding(.horizontal, TonoWalletChrome.horizontalPadding)
                    .padding(.top, 12)
                    .padding(.bottom, 32)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .task(id: scrollTarget) {
                guard let scrollTarget else { return }
                // After the push transition, so the jump is visible and lands.
                try? await Task.sleep(for: .milliseconds(380))
                withAnimation(.easeInOut(duration: 0.3)) { proxy.scrollTo(scrollTarget, anchor: .top) }
            }
        }
        .background(TonoWalletChrome.page)
        .scrollDismissesKeyboard(.interactively)
        .refreshable { await refresh?() }
    }
}

/// A calm inline notice: icon + one line, tinted and inset, never a red wall.
struct TonoInlineNotice: View {
    let text: String
    var symbol: String = "info.circle"
    var tint: Color = HomeSpec.textSecondary
    var fill: Color = HomeSpec.textSecondary.opacity(0.08)
    var identifier: String?

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: symbol)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(tint)
            Text(text)
                .font(.system(size: 13))
                .foregroundStyle(tint)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(fill, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .accessibilityIdentifier(identifier ?? "")
    }
}

/// The skeleton used while a card has nothing to show yet.
struct TonoSkeletonRows: View {
    var count = 2

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(0..<count, id: \.self) { _ in
                RoundedRectangle(cornerRadius: 6, style: .continuous)
                    .fill(HomeSpec.textSecondary.opacity(0.10))
                    .frame(height: 14)
            }
        }
        .redacted(reason: .placeholder)
    }
}
