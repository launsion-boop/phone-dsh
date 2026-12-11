// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 充值记录（spec/v1/tono-account.md §13.4）。
//
// `GET /v1/topup/orders`, newest first, `next_cursor` paged. An unrecognised
// `status` shows 处理中; tapping a row opens a detail sheet with the order id, the
// Apple transaction id and a one-tap copy, which is exactly what support asks for.
//
// The detail sheet re-reads its own order with `GET /v1/topup/orders/{id}` on a
// 「刷新状态」 tap and on pull-to-refresh, so a refund or a finished manual review
// shows without reloading the whole page. The id is validated before it becomes a
// path segment; a 404 stays a calm line instead of a retry loop.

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
            TonoOrderDetailSheet(order: order) { fresh in apply(fresh) }
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
        .accessibilityIdentifier("tonoOrders.page")
        .trackDebugPage("tono_topup_orders_page")
    }

    // MARK: - Rows

    private func orderRow(_ order: TonoTopupOrder) -> some View {
        Button {
            detailOrder = order
        } label: {
            HStack(alignment: .center, spacing: 12) {
                TonoIconBadge(symbol: "creditcard.fill", tint: TonoOrderStyle.color(order.status))
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 6) {
                        Text("\(TonoCreditPresentation.credits(order.creditsMicroCredits)) 积分")
                            .font(.system(size: 15, weight: .semibold))
                            .monospacedDigit()
                            .foregroundStyle(HomeSpec.textPrimary)
                        TonoPill(text: TonoOrderStyle.label(order.status), tint: TonoOrderStyle.color(order.status))
                    }
                    Text(TonoOrderStyle.createdText(order))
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

    // MARK: - Detail refresh

    /// §13.4: the fresh order replaces both the sheet and its row. A status that
    /// changed on the server is a wallet change too (a refund takes credits back),
    /// so the balance is re-read once.
    private func apply(_ fresh: TonoTopupOrder) {
        if let index = orders.firstIndex(where: { $0.id == fresh.id }) {
            let previous = orders[index]
            orders[index] = fresh
            if previous.status != fresh.status {
                Task { await CloudCreditsCenter.shared.refresh() }
            }
        }
        detailOrder = fresh
    }

    // MARK: - Loading

    private func load(more: Bool = false) async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        if !more { nextCursor = nil }
        let startedAt = Date()
        DebugTelemetry.action("wallet", "orders_load", fields: ["more": more])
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
        DebugTelemetry.result("wallet", "orders_load", ok: errorText == nil,
                              durationMs: DebugTelemetry.ms(since: startedAt), error: errorText,
                              fields: ["more": more, "rows": orders.count, "has_next": nextCursor != nil])
    }
}

// MARK: - Detail sheet

/// One order, re-read in place. It owns its copy of the order so a refresh
/// redraws the sheet immediately, and hands the fresh value back to the list.
private struct TonoOrderDetailSheet: View {
    @State private var order: TonoTopupOrder
    @State private var refreshing = false
    @State private var errorText: String?
    @Environment(\.dismiss) private var dismiss
    private let onFresh: (TonoTopupOrder) -> Void

    init(order: TonoTopupOrder, onFresh: @escaping (TonoTopupOrder) -> Void) {
        _order = State(initialValue: order)
        self.onFresh = onFresh
    }

    var body: some View {
        NavigationStack {
            TonoWalletPage(refresh: { await refresh() }) {
                TonoCard {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            Text("\(TonoCreditPresentation.credits(order.creditsMicroCredits)) 积分")
                                .font(.system(size: 26, weight: .bold, design: .rounded))
                                .monospacedDigit()
                                .foregroundStyle(HomeSpec.textPrimary)
                            TonoPill(text: TonoOrderStyle.label(order.status),
                                     tint: TonoOrderStyle.color(order.status))
                            Spacer(minLength: 0)
                        }
                        Text(TonoOrderStyle.createdText(order))
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                }

                refreshCard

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
                        TonoValueRow(title: "状态原值", value: TonoOrderStyle.raw(order.status), monospaced: true)
                        if let refunded = TonoCreditFormat.amount(order.refundedMicroCredits), refunded != "0" {
                            TonoRowDivider(leadingInset: 16)
                            TonoValueRow(title: "已扣回",
                                         value: "\(TonoCreditPresentation.grouped(refunded)) 积分",
                                         valueColor: TonoWalletChrome.danger)
                        }
                    }
                }

                Button("复制单号") { TonoOrderStyle.copy(order.id) }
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
                    Button("完成") { dismiss() }
                        .accessibilityIdentifier("tonoOrders.done")
                }
            }
        }
        .trackDebugPage("tono_order_detail_sheet")
    }

    // MARK: - Refresh control

    private var refreshCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    TonoIconBadge(symbol: "arrow.clockwise", tint: HomeSpec.textPrimary)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("到账状态")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                        Text("下拉或点按可重新读取这笔订单")
                            .font(.system(size: 12.5))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                    Spacer(minLength: 8)
                    if refreshing {
                        ProgressView().controlSize(.small)
                            .accessibilityIdentifier("tonoOrders.refreshing")
                    }
                    Button {
                        Task { await refresh() }
                    } label: {
                        Text("刷新状态")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(HomeSpec.textPrimary.opacity(0.06), in: Capsule())
                            .contentShape(Capsule())
                    }
                    .buttonStyle(.plain)
                    .disabled(refreshing)
                    .accessibilityIdentifier("wallet.orders.detail.refresh")
                }
                if let errorText {
                    Text(errorText)
                        .font(.system(size: 12.5))
                        .foregroundStyle(TonoWalletChrome.warning)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("tonoOrders.refreshError")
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

    // MARK: - Loading

    /// §13.4: `GET /v1/topup/orders/{id}`. A 404 is another account's order and
    /// is not retried; every other failure leaves the last known status on screen
    /// with one calm line of explanation.
    private func refresh() async {
        guard !refreshing else { return }
        guard let path = TonoTopupOrderDetailProtocol.path(orderID: order.id) else {
            errorText = "订单号格式无法识别，暂时无法刷新。"
            return
        }
        refreshing = true
        defer { refreshing = false }
        let startedAt = Date()
        DebugTelemetry.action("wallet", "order_detail_refresh", fields: ["status": TonoOrderStyle.raw(order.status)])
        switch TonoTopupOrderDetailProtocol.classify(await TonoTopupTransport.client().get(path)) {
        case .order(let fresh):
            order = fresh
            errorText = nil
            onFresh(fresh)
        case .notFound:
            errorText = "云端没有找到这笔订单，请核对订单号是否属于当前账号。"
        case .signedOut, .unauthorized:
            errorText = "登录已失效，请重新登录后再查看。"
        case .rejected:
            errorText = "当前账号不能查看这笔订单。"
        case .protocolError:
            errorText = "订单状态格式无法识别，请稍后再试。"
        case .transient:
            errorText = "暂时无法刷新订单状态，请稍后再试。"
        }
        DebugTelemetry.result("wallet", "order_detail_refresh", ok: errorText == nil,
                              durationMs: DebugTelemetry.ms(since: startedAt), error: errorText,
                              fields: ["status": TonoOrderStyle.raw(order.status)])
    }
}

// MARK: - Formatting

/// §13.4: `status` is an open set. The four pages' own wording is 已到账 / 处理中 /
/// 待人工确认 / 已退款 / 测试未入账, and any unrecognised value is 处理中.
private enum TonoOrderStyle {
    static func label(_ status: TonoTopupOrderStatus) -> String {
        switch status {
        case .paid: return "已到账"
        case .refunded, .revoked: return "已退款"
        case .heldForReview: return "待人工确认"
        case .sandboxIgnored: return "测试未入账"
        case .created, .closed, .unknown: return "处理中"
        }
    }

    static func color(_ status: TonoTopupOrderStatus) -> Color {
        switch status {
        case .paid: return HomeSpec.success
        case .refunded, .revoked: return TonoWalletChrome.danger
        case .heldForReview: return TonoWalletChrome.warning
        case .sandboxIgnored, .created, .closed, .unknown: return HomeSpec.textSecondary
        }
    }

    static func raw(_ status: TonoTopupOrderStatus) -> String {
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

    static func createdText(_ order: TonoTopupOrder) -> String {
        let paid = order.paidAt.map { TonoCreditPresentation.dayTime($0) }
        let created = TonoCreditPresentation.dayTime(order.createdAt)
        guard let paid, paid != created else { return created }
        return "\(created) · 到账 \(paid)"
    }

    static func copy(_ value: String) {
        UIPasteboard.general.string = value
        UINotificationFeedbackGenerator().notificationOccurred(.success)
    }
}
