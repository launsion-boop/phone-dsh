// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值记录（spec/v1/tono-account.md §13.4）。
//
// `GET /v1/topup/orders`, newest first, `next_cursor` paged. An unrecognised
// `status` shows 处理中; tapping a row reveals the order id, the Apple transaction
// id and the credits, which is exactly what support asks for.

import PhoneDSH
import SwiftUI

struct TonoTopupOrdersPage: View {
    @State private var orders: [TonoTopupOrder] = []
    @State private var nextCursor: String?
    @State private var expanded: Set<String> = []
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var errorText: String?

    var body: some View {
        List {
            if orders.isEmpty {
                Section {
                    Text(statusText)
                        .font(.subheadline)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .accessibilityIdentifier("tonoOrders.empty")
                }
            } else {
                Section {
                    ForEach(orders, id: \.id) { order in
                        orderRow(order)
                    }
                }
                if nextCursor != nil {
                    Section {
                        Button(loading ? "正在加载…" : "加载更多") { Task { await load(more: true) } }
                            .disabled(loading)
                            .accessibilityIdentifier("tonoOrders.more")
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("充值记录")
        .navigationBarTitleDisplayMode(.inline)
        .task { if !loadedOnce { await load() } }
        .refreshable { await load() }
        .accessibilityIdentifier("tonoOrders.page")
    }

    private var statusText: String {
        if let errorText { return errorText }
        return loadedOnce ? "当前环境暂无充值记录" : "正在读取充值记录…"
    }

    private func orderRow(_ order: TonoTopupOrder) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline, spacing: 10) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("\(order.displayCredits) 积分")
                        .font(.body.weight(.semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(order.createdAt)
                        .font(.caption)
                        .foregroundStyle(HomeSpec.textTertiary)
                }
                Spacer(minLength: 8)
                Text(order.status.label)
                    .font(.subheadline)
                    .foregroundStyle(statusColor(order.status))
            }
            if expanded.contains(order.id) {
                VStack(alignment: .leading, spacing: 4) {
                    detail("订单号", order.id)
                    detail("交易号", order.storeTransactionID)
                    detail("环境", order.isSandbox ? "Sandbox" : "Production")
                    if let sku = order.sku { detail("商品", sku) }
                    detail("状态原值", rawStatus(order.status))
                    if let refunded = TonoCreditFormat.amount(order.refundedMicroCredits), refunded != "0" {
                        detail("已扣回", "\(refunded) 积分")
                    }
                }
                .padding(.top, 2)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            if expanded.contains(order.id) { expanded.remove(order.id) } else { expanded.insert(order.id) }
        }
        .padding(.vertical, 2)
        .accessibilityIdentifier("tonoOrders.row.\(order.id)")
    }

    private func detail(_ title: String, _ value: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text(title)
                .font(.caption)
                .foregroundStyle(HomeSpec.textTertiary)
            Text(value)
                .font(.caption.monospaced())
                .foregroundStyle(HomeSpec.textSecondary)
                .textSelection(.enabled)
        }
    }

    private func statusColor(_ status: TonoTopupOrderStatus) -> Color {
        switch status {
        case .paid: return HomeSpec.success
        case .refunded, .revoked: return .red
        case .sandboxIgnored, .heldForReview, .created, .closed, .unknown: return HomeSpec.textSecondary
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
