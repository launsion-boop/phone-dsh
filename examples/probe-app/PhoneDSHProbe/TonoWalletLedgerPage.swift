// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 积分明细：消耗明细 + 变动流水（spec/v1/tono-account.md
// §13.3、§13.8）。
//
// The person's question is「积分流水为什么不显示消耗情况」, so the page has two
// tabs over the two endpoints the contract actually defines:
//
//  * 消耗明细 — `GET /v1/usage/summary` (§13.8): per local day and per route, with
//    the request count and the exact charged micro-credits.
//  * 变动流水 — `GET /v1/wallet/ledger` (§13.3): newest first, `next_cursor`
//    paged, `kind` an open set (an unknown value shows 其他变动).
//
// There is no per-request usage list endpoint in §13, so this page never calls
// one: inventing `GET /v1/usage` would be a contract change, not a UI fix.

import PhoneDSH
import SwiftUI

struct TonoWalletLedgerPage: View {
    /// Rendered inside the account page: no page chrome.
    var embedded = false
    private enum Segment: String, CaseIterable, Identifiable {
        case usage
        case ledger

        var id: String { rawValue }
        var title: String {
            switch self {
            case .usage: return "消耗明细"
            case .ledger: return "变动流水"
            }
        }
        var identifier: String {
            switch self {
            case .usage: return "ledger.tab.usage"
            case .ledger: return "ledger.tab.ledger"
            }
        }
    }

    @State private var segment: Segment = .usage

    // 变动流水 (§13.3)
    @State private var entries: [TonoLedgerEntry] = []
    @State private var nextCursor: String?
    @State private var ledgerLoading = false
    @State private var ledgerLoadedOnce = false
    @State private var ledgerError: String?

    // 消耗明细 (§13.8)
    @State private var usageSummary: TonoUsageSummary?
    @State private var usageSpanDays = 30
    @State private var usageLoading = false
    @State private var usageLoadedOnce = false
    @State private var usageError: String?

    private var isDevelopment: Bool { TonoAccountSession.shared.environment.isDevelopment }

    var body: some View {
        if embedded {
            VStack(alignment: .leading, spacing: 14) { content }
                .task { if !usageLoadedOnce { await loadUsage() } }
        } else {
            pageBody
        }
    }

    private var pageBody: some View {
        TonoWalletPage(refresh: { await refresh() }) { content }
        .navigationTitle("积分明细")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            if !usageLoadedOnce { await loadUsage() }
        }
        .accessibilityIdentifier("tonoLedger.page")
        .trackDebugPage("tono_wallet_ledger_page")
    }

    @ViewBuilder private var content: some View {
            Picker("", selection: $segment) {
                ForEach(Segment.allCases) { value in
                    Text(value.title)
                        .tag(value)
                        .accessibilityIdentifier(value.identifier)
                }
            }
            .pickerStyle(.segmented)
            .accessibilityIdentifier("ledger.tabs")
            .onChange(of: segment) { _, value in
                Task {
                    switch value {
                    case .usage: if !usageLoadedOnce { await loadUsage() }
                    case .ledger: if !ledgerLoadedOnce { await loadLedger() }
                    }
                }
            }

            switch segment {
            case .usage: usageSection
            case .ledger: ledgerSection
            }
    }

    // MARK: - 消耗明细

    @ViewBuilder
    private var usageSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                ForEach([7, 30, 90], id: \.self) { days in
                    Button {
                        guard usageSpanDays != days else { return }
                        usageSpanDays = days
                        Task { await loadUsage() }
                    } label: {
                        Text("近 \(days) 天")
                            .font(.system(size: 13, weight: usageSpanDays == days ? .semibold : .regular))
                            .foregroundStyle(usageSpanDays == days ? TonoWalletChrome.accentInk : HomeSpec.textPrimary)
                            .padding(.horizontal, 14)
                            .frame(height: 32)
                            .background(usageSpanDays == days ? TonoWalletChrome.accent : HomeSpec.textPrimary.opacity(0.06),
                                        in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("ledger.usage.span.\(days)")
                }
                Spacer(minLength: 0)
            }

            if let summary = usageSummary, !summary.isEmpty {
                TonoCard {
                    HStack(alignment: .firstTextBaseline) {
                        Text("期间总消耗")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                        Spacer(minLength: 8)
                        HStack(alignment: .firstTextBaseline, spacing: 4) {
                            Text(TonoCreditPresentation.credits(summary.totalMicroCredits))
                                .font(.system(size: 20, weight: .bold))
                                .monospacedDigit()
                                .foregroundStyle(HomeSpec.textPrimary)
                            Text("积分")
                                .font(.system(size: 12))
                                .foregroundStyle(HomeSpec.textSecondary)
                        }
                    }
                    .accessibilityIdentifier("ledger.usage.total")
                }

                ForEach(summary.days, id: \.date) { day in
                    usageDayCard(day)
                }
            } else if usageLoading && !usageLoadedOnce {
                TonoCard { TonoSkeletonRows(count: 3) }
            } else {
                emptyUsageCard
            }
        }
    }

    private func usageDayCard(_ day: TonoUsageDay) -> some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 10) {
                HStack(alignment: .firstTextBaseline) {
                    Text(TonoCreditPresentation.usageDay(day.date))
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                    Text("-\(TonoCreditPresentation.credits(day.chargedMicroCredits)) 积分")
                        .font(.system(size: 14, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                if day.routes.isEmpty {
                    Text("这一天没有用量明细")
                        .font(.system(size: 12.5))
                        .foregroundStyle(HomeSpec.textTertiary)
                } else {
                    ForEach(Array(day.routes.enumerated()), id: \.offset) { _, route in
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            TonoIconBadge(symbol: routeSymbol(route.route),
                                          tint: HomeSpec.textSecondary)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(routeLabel(route.route))
                                    .font(.system(size: 13.5))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                Text(routeSummary(route))
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(HomeSpec.textSecondary)
                            }
                            Spacer(minLength: 8)
                            Text("-\(TonoCreditPresentation.credits(route.chargedMicroCredits))")
                                .font(.system(size: 13, weight: .medium))
                                .monospacedDigit()
                                .foregroundStyle(HomeSpec.textSecondary)
                        }
                    }
                }
            }
        }
        .accessibilityIdentifier("ledger.usage.day.\(day.date)")
    }

    private var emptyUsageCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 8) {
                Text(usageError ?? "当前环境暂无消耗记录")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(isDevelopment
                     ? "测试环境暂不产生模型与语音用量；切回生产环境后可查看真实消耗。"
                     : "云端模型、语音或网页搜索产生用量后，这里会按天列出每次调用的消耗。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button("重新读取") { Task { await loadUsage() } }
                    .buttonStyle(TonoActionButtonStyle(emphasis: .outlined))
                    .accessibilityIdentifier("ledger.usage.retry")
            }
        }
        .accessibilityIdentifier("tonoLedger.empty")
    }

    private func routeLabel(_ route: String) -> String {
        switch route {
        case "llm", "chat": return "模型对话"
        case "asr", "stt": return "语音识别"
        case "tts": return "语音合成"
        case "search", "web_search": return "网页搜索"
        default: return route
        }
    }

    private func routeSymbol(_ route: String) -> String {
        switch route {
        case "llm", "chat": return "bubble.left.and.bubble.right.fill"
        case "asr", "stt": return "waveform"
        case "tts": return "speaker.wave.2.fill"
        case "search", "web_search": return "magnifyingglass"
        default: return "bolt.fill"
        }
    }

    /// `12 次 · 3,200 tokens` — only counts and quantity buckets the cloud sent.
    private func routeSummary(_ route: TonoUsageRoute) -> String {
        var parts = ["\(route.count) 次"]
        let quantities = route.quantity
            .sorted { $0.key < $1.key }
            .map { key, value in "\(quantityLabel(key)) \(groupedCount(value))" }
        parts.append(contentsOf: quantities)
        return parts.joined(separator: " · ")
    }

    private func quantityLabel(_ key: String) -> String {
        switch key {
        case "input_tokens", "tokens", "total_tokens": return "tokens"
        case "output_tokens": return "输出 tokens"
        case "characters": return "字符"
        case "seconds": return "秒"
        default: return key
        }
    }

    private func groupedCount(_ value: Int) -> String {
        TonoCreditPresentation.grouped(String(value))
    }

    // MARK: - 变动流水

    @ViewBuilder
    private var ledgerSection: some View {
        if entries.isEmpty {
            TonoCard {
                VStack(alignment: .leading, spacing: 8) {
                    Text(ledgerError ?? (ledgerLoadedOnce ? "当前环境暂无积分流水" : "正在读取积分流水…"))
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(isDevelopment
                         ? "领取、充值与扣除都会记录在这里；测试环境的记录只属于测试账号。"
                         : "领取、赠送、充值和每次对话扣除都会记录在这里。")
                        .font(.system(size: 12.5))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Button("重新读取") { Task { await loadLedger() } }
                        .buttonStyle(TonoActionButtonStyle(emphasis: .outlined))
                        .accessibilityIdentifier("ledger.ledger.retry")
                }
            }
            .accessibilityIdentifier("tonoLedger.empty")
        } else {
            TonoRowCard {
                ForEach(Array(entries.enumerated()), id: \.element.id) { index, entry in
                    ledgerRow(entry)
                    if index < entries.count - 1 {
                        TonoRowDivider(leadingInset: 60)
                    }
                }
            }
            if nextCursor != nil {
                Button {
                    Task { await loadLedger(more: true) }
                } label: {
                    Text(ledgerLoading ? "正在加载…" : "加载更多")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                }
                .buttonStyle(.plain)
                .disabled(ledgerLoading)
                .accessibilityIdentifier("tonoLedger.more")
            }
        }
    }

    private func ledgerRow(_ entry: TonoLedgerEntry) -> some View {
        HStack(alignment: .center, spacing: 12) {
            TonoIconBadge(symbol: ledgerSymbol(entry.kind), tint: ledgerTint(entry.kind))
            VStack(alignment: .leading, spacing: 2) {
                Text(entry.kind.label)
                    .font(.system(size: 14.5, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(ledgerTimestamp(entry))
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textTertiary)
            }
            Spacer(minLength: 8)
            Text(TonoCreditPresentation.delta(entry.deltaMicroCredits))
                .font(.system(size: 15, weight: .semibold))
                .monospacedDigit()
                .foregroundStyle(entry.deltaMicroCredits.hasPrefix("-") ? TonoWalletChrome.danger : HomeSpec.success)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .accessibilityIdentifier("tonoLedger.row.\(entry.id)")
    }

    /// `2027-05-22T02:11:55Z` or an already-parsed `Date`, always in Chinese.
    private func ledgerTimestamp(_ entry: TonoLedgerEntry) -> String {
        if let date = entry.occurredAtDate { return TonoCreditPresentation.dayTime(date) }
        return TonoCreditPresentation.dayTime(entry.occurredAt)
    }

    private func ledgerSymbol(_ kind: TonoLedgerKind) -> String {
        switch kind {
        case .claim: return "gift.fill"
        case .grant: return "sparkles"
        case .purchase: return "creditcard.fill"
        case .refund: return "arrow.uturn.backward"
        case .refundReversed: return "arrow.uturn.forward"
        case .adjust: return "slider.horizontal.3"
        case .unknown: return "ellipsis"
        }
    }

    private func ledgerTint(_ kind: TonoLedgerKind) -> Color {
        switch kind {
        case .claim, .grant, .purchase: return HomeSpec.success
        case .refund, .refundReversed: return TonoWalletChrome.danger
        case .adjust, .unknown: return HomeSpec.textSecondary
        }
    }

    // MARK: - Loading

    private func refresh() async {
        DebugTelemetry.action("wallet", "refresh", fields: ["segment": segment.rawValue])
        switch segment {
        case .usage: await loadUsage()
        case .ledger: await loadLedger()
        }
    }

    private func loadUsage() async {
        guard !usageLoading else { return }
        usageLoading = true
        defer { usageLoading = false }
        guard let today = TonoUsageProtocol.today(),
              let since = TonoUsageProtocol.sinceDate(lastDays: usageSpanDays, until: today),
              case .window(let window) = TonoUsageProtocol.window(
                since: since,
                until: today,
                timeZone: TonoUsageProtocol.defaultTimeZone,
                today: today) else {
            usageLoadedOnce = true
            usageSummary = nil
            usageError = "时间范围无效。"
            return
        }
        let startedAt = Date()
        let outcome = TonoUsageProtocol.classify(
            await TonoTopupTransport.client().get(TonoUsageProtocol.path, query: window.query))
        usageLoadedOnce = true
        var errorKind = ""
        switch outcome {
        case .summary(let value):
            usageSummary = value
            usageError = nil
        case .rangeTooLarge:
            usageSummary = nil
            usageError = "时间范围超过 92 天，请缩小范围。"
            errorKind = "range_too_large"
        case .invalidRequest:
            usageSummary = nil
            usageError = "时间范围无效。"
            errorKind = "invalid_request"
        case .signedOut, .unauthorized:
            usageSummary = nil
            usageError = "登录已失效，请重新登录。"
            errorKind = "signed_out"
        case .rejected:
            usageSummary = nil
            usageError = "当前账号不能查看用量。"
            errorKind = "rejected"
        case .protocolError:
            usageSummary = nil
            usageError = "用量数据格式无法识别，请稍后再试。"
            errorKind = "protocol"
        case .transient:
            usageSummary = nil
            usageError = "暂时无法读取用量，请稍后再试。"
            errorKind = "transient"
        }
        DebugTelemetry.result("wallet", "usage_load", ok: errorKind.isEmpty,
                              durationMs: DebugTelemetry.ms(since: startedAt), error: errorKind,
                              fields: ["days": usageSpanDays, "error_kind": errorKind])
    }

    private func loadLedger(more: Bool = false) async {
        guard !ledgerLoading else { return }
        ledgerLoading = true
        defer { ledgerLoading = false }
        if !more { nextCursor = nil }
        let startedAt = Date()
        DebugTelemetry.action("wallet", "ledger_load", fields: ["more": more, "page_from_cursor": more])
        let outcome = TonoLedgerProtocol.classify(
            await TonoTopupTransport.client().get(TonoLedgerProtocol.path,
                                                 query: TonoLedgerProtocol.request(cursor: more ? nextCursor : nil)))
        ledgerLoadedOnce = true
        switch outcome {
        case .page(let page):
            entries = more ? entries + page.entries : page.entries
            nextCursor = page.nextCursor
            ledgerError = nil
        case .invalidCursor:
            // §13.3: an invalid cursor restarts from the first page, never retries.
            entries = []
            nextCursor = nil
            ledgerError = "流水游标已失效，已从第一页重新加载。"
            if more { await loadLedger() }
        case .signedOut, .unauthorized:
            entries = []
            nextCursor = nil
            ledgerError = "登录已失效，请重新登录。"
        case .rejected:
            ledgerError = "当前账号不能查看积分流水。"
        case .protocolError:
            ledgerError = "流水格式无法识别，请稍后再试。"
        case .transient:
            ledgerError = "暂时无法读取积分流水，请稍后再试。"
        }
        DebugTelemetry.result("wallet", "ledger_load", ok: ledgerError == nil,
                              durationMs: DebugTelemetry.ms(since: startedAt),
                              error: ledgerError,
                              fields: ["more": more, "rows": entries.count,
                                       "has_next": nextCursor != nil])
    }
}
