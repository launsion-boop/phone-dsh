// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值记录（spec/v1/tono-account.md §13.4）。
//
// `GET /v1/topup/orders`, newest first, `next_cursor` paged. An unrecognised
// `status` shows 处理中; tapping a row opens a detail sheet with the order id, the
// Apple transaction id and a one-tap copy, which is exactly what support asks for.

import PhoneDSH
import SwiftUI

struct TonoTopupOrdersPage: View {
    @State private var orders: [TonoTopupOrder] = []
    @State private var nextCursor: String?
    @State private var detailOrder: TonoTopupOrder?
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var errorText: String?

    private var isDevelopment: Bool { TonoAccountSession.shared.environment.isDevelopment }

    var body: some View {
        TonoWalletPage(refresh: { await load() }) {
            if orders.isEmpty {
                emptyCard
            } else {
                TonoRowCard {
                    ForEach(Array(orders.enumerated()), id: \.element.id) { index, order in
                        orderRow(order)
                        if index < orders.count - 1 {
                            TonoRowDivider(leadingInset: 16)
                        }
                    }
                }
                if nextCursor != nil {
                    Button {
                        Task { await load(more: true) }
                    } label: {
                        Text(loading ? "正在加载…" : "加载更多")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                    }
                    .buttonStyle(.plain)
                    .disabled(loading)
                    .accessibilityIdentifier("tonoOrders.more")
                }
            }
        }
        .navigationTitle("充值记录")
        .navigationBarTitleDisplayMode(.inline)
        .task { if !loadedOnce { await load() } }
        .sheet(item: $detailOrder) { order in
            orderDetailSheet(order)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
        .accessibilityIdentifier("tonoOrders.page")
    }

    // MARK: - Rows

    private func orderRow(_ order: TonoTopupOrder) -> some View {
        Button {
            detailOrder = order
        } label: {
            HStack(alignment: .center, spacing: 12) {
                TonoIconBadge(symbol: "creditcard.fill", tint: statusColor(order.status))
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text("\(TonoCreditPresentation.credits(order.creditsMicroCredits)) 积分")
                            .font(.system(size: 15, weight: .semibold))
                            .monospacedDigit()
                            .foregroundStyle(HomeSpec.textPrimary)
                        TonoPill(text: statusLabel(order.status), tint: statusColor(order.status))
                    }
                    Text(createdText(order))
                        .font(.system(size: 12))
                        .foregroundStyle(HomeSpec.textTertiary)
                }
                Spacer(minLength: 8)
                Image(systemName: "chevron.right")
                    .font(.system(size: 12.5, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPlaceholder.opacity(0.7))
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("tonoOrders.row.\(order.id)")
    }

    private var emptyCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 8) {
                Text(errorText ?? (loadedOnce ? "当前环境暂无充值记录" : "正在读取充值记录…"))
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(isDevelopment
                     ? "测试环境的充值记录只属于测试账号，不会影响生产环境的积分。"
                     : "用 Apple 账户完成的每笔充值都会出现在这里，包括处理中和已退款的订单。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button("重新读取") { Task { await load() } }
                    .buttonStyle(TonoActionButtonStyle(emphasis: .outlined))
                    .accessibilityIdentifier("tonoOrders.retry")
            }
        }
        .accessibilityIdentifier("tonoOrders.empty")
    }

    // MARK: - Detail

    private func orderDetailSheet(_ order: TonoTopupOrder) -> some View {
        NavigationStack {
            TonoWalletPage {
                TonoCard {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            Text("\(TonoCreditPresentation.credits(order.creditsMicroCredits)) 积分")
                                .font(.system(size: 26, weight: .bold, design: .rounded))
                                .monospacedDigit()
                                .foregroundStyle(HomeSpec.textPrimary)
                            TonoPill(text: statusLabel(order.status), tint: statusColor(order.status))
                            Spacer(minLength: 0)
                        }
                        Text(createdText(order))
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                }

                VStack(alignment: .leading, spacing: 0) {
                    TonoSectionLabel(text: "订单信息")
                    TonoRowCard {
                        detailRow(title: "订单号", value: order.id, identifier: "tonoOrders.copyOrderId")
                        TonoRowDivider(leadingInset: 16)
                        detailRow(title: "苹果交易号", value: order.storeTransactionID,
                                  identifier: "tonoOrders.copyTransaction")
                        TonoRowDivider(leadingInset: 16)
                        TonoValueRow(title: "环境", value: order.isSandbox ? "测试购买（Sandbox）" : "正式购买")
                        if let sku = order.sku {
                            TonoRowDivider(leadingInset: 16)
                            TonoValueRow(title: "商品", value: sku, monospaced: true)
                        }
                        TonoRowDivider(leadingInset: 16)
                        TonoValueRow(title: "状态原值", value: rawStatus(order.status), monospaced: true)
                        if let refunded = TonoCreditFormat.amount(order.refundedMicroCredits), refunded != "0" {
                            TonoRowDivider(leadingInset: 16)
                            TonoValueRow(title: "已扣回",
                                         value: "\(TonoCreditPresentation.grouped(refunded)) 积分",
                                         valueColor: TonoWalletChrome.danger)
                        }
                    }
                }

                Button("复制单号") { copy(order.id) }
                    .buttonStyle(TonoActionButtonStyle(emphasis: .filled, height: 50))
                    .accessibilityIdentifier("tonoOrders.copy")

                Text("遇到到账问题，请把订单号与苹果交易号一起发给客服，我们会在云端核对这笔购买。")
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .navigationTitle("订单详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { detailOrder = nil }
                        .accessibilityIdentifier("tonoOrders.done")
                }
            }
        }
    }

    private func detailRow(title: String, value: String, identifier: String) -> some View {
        HStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textSecondary)
                Text(value)
                    .font(.system(size: 12.5, design: .monospaced))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .truncationMode(.middle)
            }
            Spacer(minLength: 8)
            TonoCopyCapsule(value: value, identifier: identifier)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 11)
    }

    private func copy(_ value: String) {
        UIPasteboard.general.string = value
        UINotificationFeedbackGenerator().notificationOccurred(.success)
    }

    // MARK: - Formatting

    private func createdText(_ order: TonoTopupOrder) -> String {
        let paid = order.paidAt.map { TonoCreditPresentation.dayTime($0) }
        let created = TonoCreditPresentation.dayTime(order.createdAt)
        guard let paid, paid != created else { return created }
        return "\(created) · 到账 \(paid)"
    }

    /// §13.4 says nothing about `status` beyond `paid`/`held_for_review`: the four
    /// pages' own wording is 已到账 / 处理中 / 待人工确认 / 已退款 / 测试未入账.
    private func statusLabel(_ status: TonoTopupOrderStatus) -> String {
        switch status {
        case .paid: return "已到账"
        case .refunded, .revoked: return "已退款"
        case .heldForReview: return "待人工确认"
        case .sandboxIgnored: return "测试未入账"
        case .created, .closed, .unknown: return "处理中"
        }
    }

    private func statusColor(_ status: TonoTopupOrderStatus) -> Color {
        switch status {
        case .paid: return HomeSpec.success
        case .refunded, .revoked: return TonoWalletChrome.danger
        case .heldForReview: return TonoWalletChrome.warning
        case .sandboxIgnored, .created, .closed, .unknown: return HomeSpec.textSecondary
        }
    }

    private func rawStatus(_ status: TonoTopupOrderStatus) -> String {
        switch status {
        case .paid: return "paid"
        case .refunded: return "refunded"
        case .revoked: return "revoked"
        case .heldForReview: return "held_for_review"
        case .sandboxIgnored: return "sandbox_ignored"
        case .created: return "created"
        case .closed: return "closed"
        case .unknown(let raw): return raw
        }
    }

    // MARK: - Loading

    private func load(more: Bool = false) async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        if !more { nextCursor = nil }
        let outcome = TonoTopupOrdersProtocol.classify(
            await TonoTopupTransport.client().get(TonoTopupOrdersProtocol.path,
                                                 query: TonoTopupOrdersProtocol.request(cursor: more ? nextCursor : nil)))
        loadedOnce = true
        switch outcome {
        case .page(let page):
            orders = more ? orders + page.orders : page.orders
            nextCursor = page.nextCursor
            errorText = nil
        case .invalidCursor:
            orders = []
            nextCursor = nil
            errorText = "记录游标已失效，已从第一页重新加载。"
            if more { await load() }
        case .signedOut, .unauthorized:
            orders = []
            nextCursor = nil
            errorText = "登录已失效，请重新登录。"
        case .rejected:
            errorText = "当前账号不能查看充值记录。"
        case .protocolError:
            errorText = "充值记录格式无法识别，请稍后再试。"
        case .transient:
            errorText = "暂时无法读取充值记录，请稍后再试。"
        }
    }
}
