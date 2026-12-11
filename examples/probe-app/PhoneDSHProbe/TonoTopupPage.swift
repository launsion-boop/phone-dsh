// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值（spec/v1/tono-account.md §13.4、§13.7）。
//
// The product list comes from the cloud, the price from StoreKit. Nothing here
// links to a web top-up page or names another payment method: App Store
// Guideline 3.1.1 (§13.10). When the channel is off, the storefront has no
// products, or the account is not allowed to buy, the page says so and offers no
// purchase control instead of a broken button.

import PhoneDSH
import StoreKit
import SwiftUI

struct TonoTopupPage: View {
    @State private var iap = TonoAppleIAPManager.shared
    @State private var credits = CloudCreditsCenter.shared

    var body: some View {
        List {
            if let banner = iap.banner {
                Section { resultRow(banner) }
            }
            if let reason = iap.unavailableReason {
                Section {
                    Text(reason)
                        .font(.subheadline)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .accessibilityIdentifier("tonoTopup.unavailable")
                }
            } else if iap.products.isEmpty && !iap.loadingProducts {
                Section {
                    Text("正在读取充值商品…")
                        .font(.subheadline)
                        .foregroundStyle(HomeSpec.textSecondary)
                }
            } else {
                Section {
                    ForEach(iap.products, id: \.id) { product in
                        productRow(product)
                    }
                } header: {
                    Text("积分充值")
                } footer: {
                    Text(TonoAppleIAPManager.footerText)
                }
            }
            supportSection
        }
        .listStyle(.insetGrouped)
        .navigationTitle("充值")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            credits.start()
            await iap.loadProducts()
        }
        .refreshable { await iap.loadProducts() }
        .accessibilityIdentifier("tonoTopup.page")
    }

    /// §13.4: StoreKit's `displayPrice` is the price; the server's credits are the
    /// amount. `reference_amount_fen` is never shown.
    private func productRow(_ product: Product) -> some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(iap.catalogProduct(for: product).map { "\($0.displayCredits) 积分" } ?? product.displayName)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(product.displayPrice)
                    .font(.subheadline)
                    .foregroundStyle(HomeSpec.textSecondary)
            }
            Spacer(minLength: 8)
            Button {
                Task { await iap.purchase(product) }
            } label: {
                Text(iap.purchasing ? "购买中…" : "购买")
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 16)
                    .padding(.vertical, 7)
                    .background(HomeSpec.primaryButton, in: Capsule())
                    .foregroundStyle(HomeSpec.primaryButtonInk)
            }
            .buttonStyle(.plain)
            .disabled(iap.purchasing)
            .accessibilityIdentifier("tonoTopup.buy.\(product.id)")
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private func resultRow(_ banner: TonoAppleIAPManager.Banner) -> some View {
        let (text, color): (String, Color) = {
            switch banner {
            case .info(let text): return (text, HomeSpec.textPrimary)
            case .success(let text): return (text, HomeSpec.success)
            case .failure(let text): return (text, .red)
            }
        }()
        VStack(alignment: .leading, spacing: 4) {
            Text(text)
                .font(.subheadline)
                .foregroundStyle(color)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("tonoTopup.banner")
            if let transaction = iap.lastTransactionID,
               let bannerNeedsDetails = iap.banner.map(Self.needsDetails), bannerNeedsDetails {
                Text("交易号 \(transaction)")
                    .font(.caption.monospaced())
                    .foregroundStyle(HomeSpec.textTertiary)
                    .textSelection(.enabled)
            }
            if let request = iap.lastRequestID {
                Text("请求号 \(request)")
                    .font(.caption.monospaced())
                    .foregroundStyle(HomeSpec.textTertiary)
                    .textSelection(.enabled)
            }
        }
    }

    private static func needsDetails(_ banner: TonoAppleIAPManager.Banner) -> Bool {
        if case .failure = banner { return true }
        if case .info(let text) = banner { return text.contains("人工确认") }
        return false
    }

    private var supportSection: some View {
        Section {
            if let wallet = credits.wallet {
                LabeledContent("当前可用积分", value: wallet.displayCredits)
                    .accessibilityIdentifier("tonoTopup.available")
            }
            if let account = credits.cloudAccountID {
                LabeledContent("账号 ID", value: account)
                    .textSelection(.enabled)
                    .accessibilityIdentifier("tonoTopup.account")
            }
            Button("重新查询购买结果") {
                Task { await iap.retryReporting() }
            }
            .accessibilityIdentifier("tonoTopup.retry")
        } header: {
            Text("购买与支持")
        } footer: {
            Text("购买未完成的交易会在下次启动或回到前台时自动上报。积分流水可在「积分流水」中查看。")
        }
    }
}
