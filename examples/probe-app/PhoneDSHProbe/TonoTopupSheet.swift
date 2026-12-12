// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值 sheet (spec/v1/tono-account.md §13.4, §13.7).
//
// Opened from 充值 on 账户与用量 or 我的. One compact row per package, one buy
// button. The packages are the cloud's catalog; the price is StoreKit's
// `displayPrice` once the store returns that product, and the catalog's
// reference price until then. iOS pays only through the App Store (App Review
// 3.1.1).

import PhoneDSH
import StoreKit
import SwiftUI

struct TonoTopupSheet: View {
    @State private var iap = TonoAppleIAPManager.shared
    @State private var selectedID: String?
    @State private var notice: String?
    @Environment(\.dismiss) private var dismiss

    private struct Tier: Identifiable {
        let id: String
        let credits: String
        let price: String
        let product: Product?
    }

    private var tiers: [Tier] {
        if let catalog = iap.catalog, catalog.isAvailable, !catalog.products.isEmpty {
            return catalog.products.map { item in
                let product = iap.products.first { $0.id == item.storeProductID }
                return Tier(id: item.storeProductID,
                            credits: TonoCreditPresentation.productCredits(item.creditsMicroCredits),
                            price: product?.displayPrice ?? Self.yuan(item.referenceAmountFen),
                            product: product)
            }
        }
        return iap.products.map { product in
            Tier(id: product.id, credits: product.displayName, price: product.displayPrice, product: product)
        }
    }

    private var selected: Tier? {
        tiers.first { $0.id == selectedID } ?? tiers.first
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                if let banner = iap.banner { bannerLine(banner) }
                if tiers.isEmpty {
                    if iap.loadingProducts || iap.catalog == nil {
                        TonoCard { TonoSkeletonRows(count: 2) }
                    } else {
                        Text(NativeText("暂未开放充值", "Top-up is not available yet"))
                            .font(.system(size: 15))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .accessibilityIdentifier("topup.sheet.closed")
                    }
                } else {
                    TonoRowCard {
                        ForEach(Array(tiers.enumerated()), id: \.element.id) { index, tier in
                            tierRow(tier)
                            if index < tiers.count - 1 { TonoRowDivider(leadingInset: 16) }
                        }
                    }
                    buyButton
                    if let notice {
                        Text(notice)
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .frame(maxWidth: .infinity)
                            .multilineTextAlignment(.center)
                            .accessibilityIdentifier("topup.sheet.notice")
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, TonoWalletChrome.horizontalPadding)
            .padding(.top, 8)
            .background(TonoWalletChrome.page)
            .navigationTitle(NativeText("充值", "Top up"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { dismiss() } label: { Image(systemName: "xmark") }
                        .accessibilityIdentifier("topup.sheet.close")
                }
            }
        }
        .task {
            await iap.loadProducts()
            if selectedID == nil { selectedID = tiers.first?.id }
        }
        .trackDebugPage("tono_topup_sheet")
    }

    private func tierRow(_ tier: Tier) -> some View {
        let isSelected = tier.id == selected?.id
        return Button {
            selectedID = tier.id
            notice = nil
        } label: {
            HStack(spacing: 12) {
                Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 19))
                    .foregroundStyle(isSelected ? TonoWalletChrome.accent : HomeSpec.textPlaceholder)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(tier.credits)
                        .font(.system(size: 17, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(NativeText("积分", "credits"))
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                Spacer(minLength: 8)
                Text(tier.price)
                    .font(.system(size: 17, weight: .semibold))
                    .monospacedDigit()
                    .foregroundStyle(HomeSpec.textPrimary)
            }
            .padding(.horizontal, 16)
            .frame(height: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("topup.sheet.tier.\(tier.id)")
        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
    }

    private var buyButton: some View {
        Button { Task { await buy() } } label: {
            HStack(spacing: 8) {
                if iap.purchasing || iap.loadingProducts {
                    ProgressView().controlSize(.small).tint(TonoWalletChrome.accentInk)
                }
                Text(selected.map { NativeText("充值 \($0.price)", "Pay \($0.price)") } ?? NativeText("充值", "Top up"))
            }
        }
        .buttonStyle(TonoActionButtonStyle(emphasis: .filled, height: 50))
        .disabled(iap.purchasing || selected == nil)
        .accessibilityIdentifier("topup.sheet.buy")
    }

    private func buy() async {
        guard let tier = selected else { return }
        notice = nil
        if let product = tier.product {
            await iap.purchase(product)
            return
        }
        // The store had not returned this product yet: ask once more.
        await iap.loadProducts()
        if let product = iap.products.first(where: { $0.id == tier.id }) {
            await iap.purchase(product)
        } else {
            notice = NativeText("App Store 暂未提供这个档位", "The App Store does not offer this package yet")
            DebugTelemetry.action("tono_topup", "sheet_buy_no_product", fields: ["product_id": tier.id])
        }
    }

    private func bannerLine(_ banner: TonoAppleIAPManager.Banner) -> some View {
        let (text, tint): (String, Color) = switch banner {
        case .success(let text): (text, HomeSpec.success)
        case .failure(let text): (text, TonoWalletChrome.danger)
        case .info(let text): (text, HomeSpec.textSecondary)
        }
        return TonoInlineNotice(text: text, tint: tint, fill: tint.opacity(0.10), identifier: "topup.sheet.banner")
    }

    private static func yuan(_ fen: Int) -> String {
        fen % 100 == 0 ? "¥\(fen / 100)" : String(format: "¥%.2f", Double(fen) / 100)
    }
}
