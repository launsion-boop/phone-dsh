// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 账户与用量 › 明细: one timeline (spec/v1/tono-account.md
// §13.3, §13.4, §13.8).
//
// Top-ups, spending and every other balance change in one list, newest day
// first. It reads the three endpoints the contract defines and adds no new one:
//
//  * top-ups — `GET /v1/topup/orders`; a row opens the order detail sheet.
//  * spending — `GET /v1/usage/summary`, one row per day with its routes.
//  * other changes — `GET /v1/wallet/ledger`: claims, grants, refunds,
//    adjustments. Its `purchase` rows are left out because the order rows
//    already show those top-ups.
//
// Days follow `TonoUsageProtocol.defaultTimeZone`, the zone usage is summed in.

import PhoneDSH
import SwiftUI

/// Which part of 明细 to show: everything, or one service's spending.
enum TonoActivityFilter: String, CaseIterable, Identifiable {
    case all, llm, tts, asr, call
    var id: String { rawValue }
    var title: String {
        switch self {
        case .all: "全部"
        case .llm: "对话"
        case .tts: "语音合成"
        case .asr: "语音识别"
        case .call: "通话"
        }
    }

    /// The usage routes (`llm.anthropic`, `tts`, …) that belong to this service.
    func matches(_ route: String) -> Bool {
        let r = route.lowercased()
        switch self {
        case .all: return true
        case .llm: return r == "chat" || r.hasPrefix("llm")
        case .tts: return r.hasPrefix("tts")
        case .asr: return r.hasPrefix("asr") || r.hasPrefix("stt")
        case .call: return r.hasPrefix("call") || r.hasPrefix("phone") || r.hasPrefix("telephony")
        }
    }

    /// The 模型服务 tab where this service can use the person's own key.
    var modelKind: ModelServiceKind {
        switch self {
        case .tts: .tts
        case .asr: .asr
        case .all, .llm, .call: .chat
        }
    }
}

struct TonoActivityTimeline: View {
    var filter: TonoActivityFilter = .all
    @State private var orders: [TonoTopupOrder] = []
    @State private var ordersCursor: String?
    @State private var entries: [TonoLedgerEntry] = []
    @State private var ledgerCursor: String?
    @State private var usageDays: [TonoUsageDay] = []
    /// The oldest day the usage windows read so far; older windows load on 加载更多.
    @State private var usageSince: String?
    @State private var usageWindows = 0
    /// A usage window with no spending: nothing older to page through.
    @State private var usageDone = false
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var failed = false
    @State private var detailOrder: TonoTopupOrder?

    private static let windowDays = 30
    private static let maxWindows = 6
    private static let zone = TimeZone(identifier: TonoUsageProtocol.defaultTimeZone) ?? .current

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if days.isEmpty {
                emptyState
            } else {
                ForEach(Array(days.enumerated()), id: \.element.key) { index, day in
                    dayGroup(day, first: index == 0)
                }
                if canLoadMore {
                    Button { Task { await load(more: true) } } label: {
                        Text(loading ? "正在加载…" : "加载更多")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .frame(maxWidth: .infinity)
                            .frame(height: 40)
                    }
                    .buttonStyle(.plain)
                    .disabled(loading)
                    .accessibilityIdentifier("activity.more")
                }
            }
        }
        .task { if !loadedOnce { await load() } }
        .sheet(item: $detailOrder) { order in
            TonoOrderDetailSheet(order: order) { fresh in
                if let index = orders.firstIndex(where: { $0.id == fresh.id }) { orders[index] = fresh }
            }
            .presentationDetents([.medium, .large])
        }
        .accessibilityIdentifier("activity.timeline")
    }

    func reload() async { await load() }

    // MARK: - Model

    private enum Item {
        case order(TonoTopupOrder, Date)
        case change(TonoLedgerEntry, Date)
        case usage(TonoUsageDay)
    }

    private struct Day {
        let key: String
        let items: [Item]
    }

    /// Newest day first; inside a day the timed rows newest first, the day's
    /// spending last.
    private var days: [Day] {
        var buckets: [String: [Item]] = [:]
        if filter != .all {
            return usageDays.compactMap { day -> (String, TonoUsageDay)? in
                let routes = day.routes.filter { filter.matches($0.route) }
                let total = routes.reduce(Int64(0)) { $0 + (Int64($1.chargedMicroCredits) ?? 0) }
                guard total > 0 else { return nil }
                var only = day
                only.routes = routes
                only.chargedMicroCredits = String(total)
                return (day.date, only)
            }
            .sorted { $0.0 > $1.0 }
            .map { Day(key: $0.0, items: [.usage($0.1)]) }
        }
        for order in orders {
            guard let date = Self.date(order.paidAt ?? order.createdAt) else { continue }
            buckets[Self.dayKey(date), default: []].append(.order(order, date))
        }
        for entry in entries where entry.kind != .purchase {
            guard let date = entry.occurredAtDate ?? Self.date(entry.occurredAt) else { continue }
            buckets[Self.dayKey(date), default: []].append(.change(entry, date))
        }
        for day in usageDays where (Int64(day.chargedMicroCredits) ?? 0) > 0 {
            buckets[day.date, default: []].append(.usage(day))
        }
        return buckets.keys.sorted(by: >).map { key in
            let items = buckets[key] ?? []
            let timed = items.compactMap { item -> (Item, Date)? in
                switch item {
                case .order(_, let date), .change(_, let date): return (item, date)
                case .usage: return nil
                }
            }.sorted { $0.1 > $1.1 }.map(\.0)
            let usage = items.filter { if case .usage = $0 { return true } else { return false } }
            return Day(key: key, items: timed + usage)
        }
    }

    private var canLoadMore: Bool {
        ordersCursor != nil || ledgerCursor != nil || (!usageDone && usageWindows < Self.maxWindows)
    }

    // MARK: - Rows

    private func dayGroup(_ day: Day, first: Bool) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(TonoCreditPresentation.usageDay(day.key))
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                Spacer(minLength: 8)
                if first { configureModelLink }
            }
            .padding(.horizontal, 4)
            TonoRowCard {
                ForEach(Array(day.items.enumerated()), id: \.offset) { index, item in
                    row(item)
                    if index < day.items.count - 1 { TonoRowDivider(leadingInset: 60) }
                }
            }
        }
        .accessibilityIdentifier("activity.day.\(day.key)")
    }

    @ViewBuilder
    private func row(_ item: Item) -> some View {
        switch item {
        case .order(let order, let date):
            Button { detailOrder = order } label: {
                line(symbol: "plus", tint: HomeSpec.success,
                     title: "充值",
                     detail: Self.time(date),
                     status: order.status == .paid ? nil : (TonoOrderStyle.label(order.status), TonoOrderStyle.color(order.status)),
                     amount: "+\(TonoCreditPresentation.credits(order.creditsMicroCredits))",
                     amountTint: order.status == .paid ? HomeSpec.success : HomeSpec.textTertiary)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("activity.order.\(order.id)")
        case .change(let entry, let date):
            let negative = entry.deltaMicroCredits.hasPrefix("-")
            line(symbol: Self.symbol(entry.kind), tint: negative ? TonoWalletChrome.danger : HomeSpec.success,
                 title: entry.kind.label,
                 detail: Self.time(date),
                 status: nil,
                 amount: TonoCreditPresentation.delta(entry.deltaMicroCredits),
                 amountTint: negative ? TonoWalletChrome.danger : HomeSpec.success)
                .accessibilityIdentifier("activity.change.\(entry.id)")
        case .usage(let day):
            line(symbol: "bolt.fill", tint: HomeSpec.textSecondary,
                 title: filter == .all ? "用量" : filter.title,
                 detail: Self.routes(day),
                 status: nil,
                 amount: "-\(TonoCreditPresentation.credits(day.chargedMicroCredits))",
                 amountTint: HomeSpec.textPrimary)
                .accessibilityIdentifier("activity.usage.\(day.date)")
        }
    }

    private func line(symbol: String, tint: Color, title: String, detail: String,
                      status: (String, Color)?, amount: String, amountTint: Color) -> some View {
        HStack(alignment: .center, spacing: 12) {
            TonoIconBadge(symbol: symbol, tint: tint)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(title)
                        .font(.system(size: 14.5, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    if let status { TonoPill(text: status.0, tint: status.1) }
                }
                Text(detail)
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .lineLimit(1)
            }
            Spacer(minLength: 8)
            Text(amount)
                .font(.system(size: 15, weight: .semibold))
                .monospacedDigit()
                .foregroundStyle(amountTint)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .contentShape(Rectangle())
    }

    /// 配置模型, on the first date's line: the 模型服务 tab for this filter.
    private var configureModelLink: some View {
        NavigationLink { ModelProviderSettingsPage(initialKind: filter.modelKind) } label: {
            HStack(spacing: 3) {
                Text("配置模型")
                    .font(.system(size: 13, weight: .medium))
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
            }
            .foregroundStyle(HomeSpec.textPrimary)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("activity.configureModel.\(filter.rawValue)")
    }

    @ViewBuilder
    private var emptyState: some View {
        if !loadedOnce {
            TonoCard { TonoSkeletonRows(count: 3) }
        } else {
            HStack {
                Text(failed ? "暂时无法读取明细" : "暂无记录")
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textSecondary)
                Spacer(minLength: 8)
                if failed {
                    Button("重试") { Task { await load() } }
                        .font(.system(size: 14, weight: .medium))
                        .accessibilityIdentifier("activity.retry")
                } else {
                    configureModelLink
                }
            }
            .padding(.horizontal, 4)
            .accessibilityIdentifier("activity.empty")
        }
    }

    // MARK: - Loading

    private func load(more: Bool = false) async {
        guard !loading else { return }
        loading = true
        defer { loading = false; loadedOnce = true }
        let startedAt = Date()
        if !more {
            ordersCursor = nil; ledgerCursor = nil; usageSince = nil; usageWindows = 0; usageDone = false
        }
        let client = TonoTopupTransport.client()
        var okCount = 0
        var tried = 0

        if !more || ordersCursor != nil {
            tried += 1
            if case .page(let page) = TonoTopupOrdersProtocol.classify(
                await client.get(TonoTopupOrdersProtocol.path,
                                 query: TonoTopupOrdersProtocol.request(cursor: more ? ordersCursor : nil))) {
                orders = more ? orders + page.orders : page.orders
                ordersCursor = page.nextCursor
                okCount += 1
            } else if more { ordersCursor = nil }
        }
        if !more || ledgerCursor != nil {
            tried += 1
            if case .page(let page) = TonoLedgerProtocol.classify(
                await client.get(TonoLedgerProtocol.path,
                                 query: TonoLedgerProtocol.request(cursor: more ? ledgerCursor : nil))) {
                entries = more ? entries + page.entries : page.entries
                ledgerCursor = page.nextCursor
                okCount += 1
            } else if more { ledgerCursor = nil }
        }
        if !usageDone, usageWindows < Self.maxWindows, let today = TonoUsageProtocol.today() {
            let until = usageSince.flatMap { TonoUsageProtocol.sinceDate(lastDays: 2, until: $0) } ?? today
            if let since = TonoUsageProtocol.sinceDate(lastDays: Self.windowDays, until: until),
               case .window(let window) = TonoUsageProtocol.window(since: since, until: until, today: today) {
                tried += 1
                if case .summary(let summary) = TonoUsageProtocol.classify(
                    await client.get(TonoUsageProtocol.path, query: window.query)) {
                    usageDays = more ? usageDays + summary.days : summary.days
                    okCount += 1
                    usageDone = !summary.days.contains { (Int64($0.chargedMicroCredits) ?? 0) > 0 }
                }
                usageSince = since
                usageWindows += 1
            }
        }
        failed = tried > 0 && okCount == 0
        DebugTelemetry.result("wallet", "activity_load", ok: !failed,
                              durationMs: DebugTelemetry.ms(since: startedAt),
                              fields: ["more": more, "orders": orders.count, "changes": entries.count,
                                       "usage_days": usageDays.count, "ok_sources": okCount])
    }

    // MARK: - Formatting

    private static func dayKey(_ date: Date) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.year, .month, .day], from: date)
        return String(format: "%04d-%02d-%02d", parts.year ?? 0, parts.month ?? 0, parts.day ?? 0)
    }

    private static func time(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.timeZone = zone
        formatter.dateFormat = "HH:mm"
        return formatter.string(from: date)
    }

    private static func date(_ iso: String) -> Date? {
        let fractional = ISO8601DateFormatter()
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return fractional.date(from: iso) ?? ISO8601DateFormatter().date(from: iso)
    }

    private static func routes(_ day: TonoUsageDay) -> String {
        let parts = day.routes.map { "\(routeLabel($0.route)) \($0.count) 次" }
        return parts.isEmpty ? "云端服务" : parts.joined(separator: " · ")
    }

    private static func routeLabel(_ route: String) -> String {
        for kind in [TonoActivityFilter.llm, .tts, .asr, .call] where kind.matches(route) {
            return kind.title
        }
        let r = route.lowercased()
        return r.hasPrefix("search") || r.hasPrefix("web_search") ? "搜索" : route
    }

    private static func symbol(_ kind: TonoLedgerKind) -> String {
        switch kind {
        case .claim: return "gift.fill"
        case .grant: return "sparkles"
        case .purchase: return "plus"
        case .refund: return "arrow.uturn.backward"
        case .refundReversed: return "arrow.uturn.forward"
        case .adjust: return "slider.horizontal.3"
        case .unknown: return "ellipsis"
        }
    }
}
