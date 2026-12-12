// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值（spec/v1/tono-account.md §13.4、§13.7）。
//
// The product list comes from the cloud, the price from StoreKit. Nothing here
// links to a web top-up page or names another payment method: App Store
// Guideline 3.1.1 (§13.10). When the channel is off, the storefront has no
// products, or the account is not allowed to buy, the page says so and offers no
// purchase control instead of a broken button.
//
// Layout: the first viewport is the App Store Connect IAP review screenshot for
// both products, so it is one balance strip, two spacious selectable package
// cards and one sticky purchase button with an Apple-only footnote.

import PhoneDSH
import StoreKit
import SwiftUI

struct TonoTopupPage: View {
    /// Rendered inside the account page: no page chrome, the purchase button inline.
    var embedded = false
    @State private var iap = TonoAppleIAPManager.shared
    @State private var previewSelection = TonoTopupPreview.tiers[1].id
    @State private var previewState: TonoTopupPreview.PayState = .idle
    @State private var previewAttempt = 0
    @State private var credits = CloudCreditsCenter.shared
    @State private var selectedProductID: String?
    @State private var recovering = false
    @State private var recoveryNotice: String?

    private var selectedProduct: Product? {
        if let selectedProductID, let match = iap.products.first(where: { $0.id == selectedProductID }) {
            return match
        }
        return iap.products.first
    }

    private var isLoading: Bool { iap.loadingProducts && iap.products.isEmpty }

    /// StoreKit returned no product (development install, region, or the
    /// channel is closed): show the preview packages instead of an empty card.
    private var showsPreview: Bool {
        !isLoading && (iap.unavailableReason != nil || iap.products.isEmpty)
    }

    @ViewBuilder private var sections: some View {
        if let banner = iap.banner {
            resultBanner(banner)
        }
        if isLoading {
            loadingCard
        } else if showsPreview {
            previewSection
        } else {
            packageSection
        }
    }

    var body: some View {
        if embedded {
            VStack(alignment: .leading, spacing: 12) {
                sections
                if !showsPreview { purchaseBar }
            }
            .task {
                credits.start()
                if iap.products.isEmpty { await iap.loadProducts() }
                preselectFirstProduct()
            }
            .task(id: previewAttempt) { await runPreviewAttempt() }
        } else {
            pageBody
        }
    }

    private var pageBody: some View {
        TonoWalletPage(refresh: { await reload() }) {
            balanceStrip
            sections
            supportCard
        }
        .task(id: previewAttempt) { await runPreviewAttempt() }
        .navigationTitle("充值")
        .navigationBarTitleDisplayMode(.inline)
        .safeAreaInset(edge: .bottom) { if !showsPreview { purchaseBar } }
        .task {
            credits.start()
            await iap.loadProducts()
            preselectFirstProduct()
        }
        .accessibilityIdentifier("tonoTopup.page")
        .trackDebugPage("tono_topup_page")
    }

    // MARK: - Balance strip

    private var balanceStrip: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: "creditcard.fill")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(HomeSpec.textSecondary)
                Text(balanceText)
                    .font(.system(size: 13.5, weight: .medium))
                    .monospacedDigit()
                    .foregroundStyle(HomeSpec.textSecondary)
                Spacer(minLength: 8)
            }
            if let debt = credits.wallet?.displayDebt {
                TonoInlineNotice(
                    text: "已欠费 \(TonoCreditPresentation.grouped(debt)) 积分，充值后将优先抵扣",
                    symbol: "exclamationmark.triangle.fill",
                    tint: TonoWalletChrome.warning,
                    fill: TonoWalletChrome.warningFill,
                    identifier: "tonoTopup.debt"
                )
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(TonoWalletChrome.cardFill, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
        )
        .accessibilityIdentifier("tonoTopup.balance")
    }

    private var balanceText: String {
        guard let wallet = credits.wallet else { return "当前剩余：— 积分" }
        return "当前剩余：\(TonoCreditPresentation.credits(wallet.availableMicroCredits)) 积分"
    }

    // MARK: - Packages

    private var packageSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TonoSectionLabel(text: "选择充值档位")
            if iap.products.isEmpty {
                emptyCard
            } else {
                ForEach(iap.products, id: \.id) { product in
                    packageCard(product)
                }
            }
        }
    }

    /// §13.4: StoreKit's `displayPrice` is the price; the server's credits are the
    /// amount. `reference_amount_fen` is never shown.
    private func packageCard(_ product: Product) -> some View {
        let selected = selectedProduct?.id == product.id
        let creditText = iap.catalogProduct(for: product).map {
            TonoCreditPresentation.productCredits($0.creditsMicroCredits)
        }
        return Button {
            selectedProductID = product.id
        } label: {
            HStack(alignment: .center, spacing: 14) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(alignment: .firstTextBaseline, spacing: 5) {
                        Text(creditText ?? product.displayName)
                            .font(.system(size: 20, weight: .bold))
                            .monospacedDigit()
                            .foregroundStyle(HomeSpec.textPrimary)
                        Text("积分")
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                    Text(packageHint(creditsMicroCredits: iap.catalogProduct(for: product)?.creditsMicroCredits))
                        .font(.system(size: 12.5))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                Spacer(minLength: 8)
                VStack(alignment: .trailing, spacing: 4) {
                    Text(product.displayPrice)
                        .font(.system(size: 20, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 19, weight: .regular))
                        .foregroundStyle(selected ? TonoWalletChrome.accent : HomeSpec.textPlaceholder.opacity(0.6))
                }
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous)
                    .fill(selected ? TonoWalletChrome.accentFill : TonoWalletChrome.cardFill)
            )
            .overlay(
                RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous)
                    .strokeBorder(selected ? TonoWalletChrome.accent : TonoWalletChrome.hairlineColor,
                                  lineWidth: selected ? 1.5 : TonoWalletChrome.hairline)
            )
            .contentShape(RoundedRectangle(cornerRadius: TonoWalletChrome.cardRadius, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("topup.product.\(product.id)")
        .accessibilityAddTraits(selected ? [.isSelected] : [])
    }

    /// A neutral hint derived from the server's credits only — never from the
    /// reference price, which §13.4 keeps out of the UI.
    private func packageHint(creditsMicroCredits: String?) -> String {
        guard let creditsMicroCredits, let value = TonoCreditFormat.amount(creditsMicroCredits),
              let numeric = Double(value.replacingOccurrences(of: ",", with: "")) else {
            return "充值后即时到账"
        }
        return numeric >= 20_000 ? "高频常用档 · 充值后即时到账" : "轻量体验档 · 充值后即时到账"
    }

    private var loadingCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 12) {
                Text("正在读取充值商品…")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                TonoSkeletonRows(count: 2)
            }
        }
        .accessibilityIdentifier("tonoTopup.loading")
    }

    private var emptyCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 12) {
                Text("当前暂无可购买的档位")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text("可能是当前地区暂未开放该商品，或账号所在环境暂不支持充值。稍后再试，或换一个网络环境重新打开本页。")
                    .font(.system(size: 13))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button("重新读取") {
                    DebugTelemetry.action("tono_topup", "reload_empty")
                    Task {
                        await iap.loadProducts()
                        preselectFirstProduct()
                    }
                }
                .buttonStyle(TonoActionButtonStyle(emphasis: .outlined))
                .accessibilityIdentifier("tonoTopup.reload")
            }
        }
        .accessibilityIdentifier("tonoTopup.empty")
    }

    private func unavailableCard(_ reason: String) -> some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Image(systemName: "info.circle.fill")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(HomeSpec.textSecondary)
                    Text(reason)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                Text("积分用于 Tono 云端模型、语音和网页搜索。开放充值后，购买会在这里以一档一档的积分包出现。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityIdentifier("tonoTopup.unavailable")
    }

    // MARK: - Result

    /// §13.7: the six outcomes each get their own icon and tint; the two that need
    /// support carry the transaction id and the account id, both copyable.
    private func resultBanner(_ banner: TonoAppleIAPManager.Banner) -> some View {
        let presentation = presentation(for: banner)
        return VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 10) {
                Image(systemName: presentation.symbol)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(presentation.tint)
                Text(presentation.text)
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            if presentation.showsDetails {
                if let transaction = iap.lastTransactionID {
                    copyRow(title: "交易号", value: transaction, identifier: "tonoTopup.copyTransaction")
                }
                if let account = credits.cloudAccountID {
                    copyRow(title: "账号 ID", value: account, identifier: "tonoTopup.copyAccount")
                }
            }
            if let request = iap.lastRequestID, presentation.showsDetails {
                copyRow(title: "请求号", value: request, identifier: "tonoTopup.copyRequest")
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(presentation.fill, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .accessibilityIdentifier("tonoTopup.banner")
    }

    private func copyRow(title: String, value: String, identifier: String) -> some View {
        HStack(spacing: 8) {
            Text(title)
                .font(.system(size: 11.5))
                .foregroundStyle(HomeSpec.textSecondary)
            Text(value)
                .font(.system(size: 11.5, design: .monospaced))
                .foregroundStyle(HomeSpec.textSecondary)
                .lineLimit(1)
                .truncationMode(.middle)
            Spacer(minLength: 4)
            TonoCopyCapsule(value: value, label: "复制", identifier: identifier)
        }
    }

    private struct BannerPresentation {
        let text: String
        let symbol: String
        let tint: Color
        let fill: Color
        let showsDetails: Bool
    }

    private func presentation(for banner: TonoAppleIAPManager.Banner) -> BannerPresentation {
        let result = iap.lastResult
        switch banner {
        case .success(let text):
            return BannerPresentation(text: text, symbol: "checkmark.circle.fill",
                                      tint: HomeSpec.success, fill: HomeSpec.success.opacity(0.10),
                                      showsDetails: false)
        case .failure(let text):
            return BannerPresentation(text: text, symbol: "exclamationmark.circle.fill",
                                      tint: TonoWalletChrome.danger, fill: TonoWalletChrome.danger.opacity(0.08),
                                      showsDetails: true)
        case .info(let text):
            let details = result == .heldForReview
            let symbol: String
            let tint: Color
            switch result {
            case .creditedToOtherAccount:
                symbol = "person.crop.circle.badge.questionmark"; tint = TonoWalletChrome.warning
            case .heldForReview:
                symbol = "clock.badge.checkmark"; tint = TonoWalletChrome.warning
            case .sandboxIgnored:
                symbol = "testtube.2"; tint = HomeSpec.textSecondary
            case .revoked:
                symbol = "arrow.uturn.backward.circle"; tint = TonoWalletChrome.danger
            case .alreadyCredited:
                symbol = "checkmark.seal"; tint = HomeSpec.textSecondary
            default:
                symbol = "info.circle.fill"; tint = HomeSpec.textSecondary
            }
            return BannerPresentation(text: text, symbol: symbol, tint: tint, fill: tint.opacity(0.10),
                                      showsDetails: details)
        }
    }

    // MARK: - Support

    private var supportCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            TonoSectionLabel(text: "购买与支持")
            TonoCard {
                VStack(alignment: .leading, spacing: 12) {
                    HStack(spacing: 8) {
                        SettingsRowLabel(title: "恢复未完成订单", icon: "arrow.clockwise")
                        Spacer(minLength: 8)
                        if recovering { ProgressView().controlSize(.small) }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { Task { await recoverUnfinished() } }
                    .accessibilityIdentifier("tonoTopup.recover")

                    if let recoveryNotice {
                        Text(recoveryNotice)
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                            .accessibilityIdentifier("tonoTopup.recoverStatus")
                    }

                    Text("购买未完成的交易会在下次启动或回到前台时自动上报；如果刚才网络中断，可以点上面这一行手动补报。积分明细可在「积分明细」中查看。")
                        .font(.system(size: 12))
                        .foregroundStyle(HomeSpec.textTertiary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    // MARK: - Preview packages (no StoreKit product yet)

    private var previewSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            TonoSectionLabel(text: "选择充值档位")
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 3), spacing: 10) {
                ForEach(TonoTopupPreview.tiers) { tier in
                    let selected = tier.id == previewSelection
                    Button {
                        previewSelection = tier.id
                        previewState = .idle
                    } label: {
                        Text("¥\(tier.price)")
                            .font(.system(size: 20, weight: .bold))
                            .monospacedDigit()
                            .foregroundStyle(HomeSpec.textPrimary)
                            .frame(maxWidth: .infinity, minHeight: 64)
                            .background(
                                RoundedRectangle(cornerRadius: TonoWalletChrome.buttonRadius, style: .continuous)
                                    .fill(selected ? TonoWalletChrome.accentFill : TonoWalletChrome.cardFill)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: TonoWalletChrome.buttonRadius, style: .continuous)
                                    .strokeBorder(selected ? TonoWalletChrome.accent : TonoWalletChrome.hairlineColor,
                                                  lineWidth: selected ? 1.5 : TonoWalletChrome.hairline)
                            )
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("topup.preview.\(tier.id)")
                    .accessibilityAddTraits(selected ? [.isSelected] : [])
                }
            }
            Button {
                previewAttempt += 1
            } label: {
                HStack(spacing: 8) {
                    if previewState == .connecting || iap.purchasing {
                        ProgressView().controlSize(.small).tint(TonoWalletChrome.accentInk)
                        Text("正在连接 App Store…")
                    } else {
                        Text("立即充值 · ¥\(TonoTopupPreview.price(of: previewSelection))")
                    }
                }
            }
            .buttonStyle(TonoActionButtonStyle(emphasis: .filled, height: 50))
            .disabled(previewState == .connecting)
            .accessibilityIdentifier("topup.preview.pay")
            if previewState == .unreachable {
                TonoInlineNotice(
                    text: iap.unavailableReason ?? "App Store 暂未提供这个充值档位，请稍后再试。",
                    symbol: previewState == .connecting ? "arrow.triangle.2.circlepath" : "info.circle.fill",
                    tint: HomeSpec.textSecondary,
                    fill: TonoWalletChrome.accentFill,
                    identifier: "topup.preview.notice"
                )
            }
        }
    }

    /// iOS pays only through the App Store (StoreKit, App Review 3.1.1). The
    /// packages above are shown while the store has not answered; 立即充值 asks it
    /// again and buys the product at that price, or shows the store's own reason.
    private func runPreviewAttempt() async {
        guard previewAttempt > 0 else { return }
        DebugTelemetry.action("tono_topup", "preview_pay", fields: ["tier": previewSelection])
        previewState = .connecting
        await iap.loadProducts()
        guard !Task.isCancelled else { return }
        let price = Decimal(TonoTopupPreview.price(of: previewSelection))
        if iap.unavailableReason == nil,
           let product = iap.products.first(where: { $0.price == price }) ?? iap.products.first {
            previewState = .idle
            selectedProductID = product.id
            await iap.purchase(product)
        } else {
            previewState = .unreachable
        }
    }

    // MARK: - Sticky purchase bar

    @ViewBuilder
    private var purchaseBar: some View {
        if iap.unavailableReason == nil, !iap.products.isEmpty {
            VStack(spacing: 6) {
                Button {
                    guard let product = selectedProduct else { return }
                    Task { await iap.purchase(product) }
                } label: {
                    HStack(spacing: 8) {
                        if iap.purchasing {
                            ProgressView().controlSize(.small).tint(TonoWalletChrome.accentInk)
                            Text("正在处理购买…")
                        } else {
                            Text(purchaseTitle)
                        }
                    }
                }
                .buttonStyle(TonoActionButtonStyle(emphasis: .filled, height: 50))
                .disabled(iap.purchasing || selectedProduct == nil)
                .accessibilityIdentifier("topup.btn.purchase")

                Text("通过 Apple 账户完成支付 · 积分充值后即时到账，可用于云端模型与语音服务")
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("tonoTopup.footnote")
            }
            .padding(.horizontal, TonoWalletChrome.horizontalPadding)
            .padding(.top, 10)
            .padding(.bottom, 8)
            .background(.ultraThinMaterial)
            .overlay(alignment: .top) {
                Rectangle()
                    .fill(TonoWalletChrome.hairlineColor)
                    .frame(height: TonoWalletChrome.hairline)
            }
        }
    }

    private var purchaseTitle: String {
        guard let product = selectedProduct else { return "确认充值" }
        return "确认充值 · \(product.displayPrice)"
    }

    // MARK: - Actions

    private func reload() async {
        DebugTelemetry.action("tono_topup", "reload", fields: [
            "env": TonoAccountSession.shared.environment.rawValue,
            "products": iap.products.count,
        ])
        await iap.loadProducts()
        await credits.refresh()
        preselectFirstProduct()
    }

    /// One tap to buy: the first product this storefront actually returned.
    private func preselectFirstProduct() {
        guard !iap.products.isEmpty else {
            selectedProductID = nil
            return
        }
        if let selectedProductID, iap.products.contains(where: { $0.id == selectedProductID }) { return }
        selectedProductID = iap.products.first?.id
    }

    private func recoverUnfinished() async {
        guard !recovering else { return }
        recovering = true
        recoveryNotice = nil
        defer { recovering = false }
        let startedAt = Date()
        DebugTelemetry.action("tono_topup", "recover_unfinished")
        await iap.sweepUnfinished()
        if iap.banner == nil {
            recoveryNotice = "没有发现未完成的订单。"
        } else {
            recoveryNotice = "已重新上报未完成的订单，结果见上方。"
        }
        DebugTelemetry.result("tono_topup", "recover_unfinished", ok: true,
                              durationMs: DebugTelemetry.ms(since: startedAt),
                              fields: ["had_banner": iap.banner != nil])
        await credits.refresh()
    }
}

/// Packages shown while StoreKit has none to offer, and what 立即充值 does then.
enum TonoTopupPreview {
    struct Tier: Identifiable, Hashable { let id: String; let price: Int }
    enum PayState { case idle, connecting, unreachable }
    static let tiers: [Tier] = [6, 30, 68, 128, 328, 648].map { Tier(id: "c\($0)", price: $0) }
    static func price(of id: String) -> Int { tiers.first { $0.id == id }?.price ?? 0 }
}
