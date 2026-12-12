// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 用量统计（spec/v1/tono-account.md §13.8）。
//
// The last 30 days by default, up to 92. The window is resolved and clamped by the
// shared protocol code **before** the request, and today's bucket is never cached:
// the cloud keeps reconciling it, so the screen holds it only for this appearance.
//
// Layout: range pills, one summary card (期间总消耗 / 活跃天数 / 日均消耗), then a
// native bar chart whose selected day shows that day's exact credits and requests.

import Charts
import PhoneDSH
import SwiftUI

struct TonoUsageSummaryPage: View {
    private enum Span: Int, CaseIterable, Identifiable {
        case week = 7
        case thirty = 30
        case ninety = 90

        var id: Int { rawValue }
        var title: String { "近 \(rawValue) 天" }
    }

    @State private var span: Span = .thirty
    @State private var summary: TonoUsageSummary?
    @State private var selectedDate: String?
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var errorText: String?

    private var isDevelopment: Bool { TonoAccountSession.shared.environment.isDevelopment }

    /// Oldest first, so the chart reads left to right like a calendar.
    private var chartDays: [TonoUsageDay] {
        (summary?.days ?? []).sorted { $0.date < $1.date }
    }

    private var selectedDay: TonoUsageDay? {
        guard let selectedDate else { return nil }
        return chartDays.first { $0.date == selectedDate }
    }

    private var maximumCharge: String {
        TonoCreditFormat.maximum(chartDays.map(\.chargedMicroCredits)) ?? "0"
    }

    private var activeDays: Int { chartDays.count }

    private var averagePerActiveDay: String {
        guard activeDays > 0, let total = summary?.totalMicroCredits,
              let totalValue = Double(total), totalValue > 0 else { return "0" }
        return TonoCreditPresentation.credits(String(Int((totalValue / Double(activeDays)).rounded())))
    }

    var body: some View {
        TonoWalletPage(refresh: { await load() }) {
            spanPicker
            if let summary, !summary.isEmpty {
                summaryCard(summary)
                chartCard
                if let selectedDay {
                    selectedDayCard(selectedDay)
                }
                dayList
            } else if loading && !loadedOnce {
                TonoCard { TonoSkeletonRows(count: 4) }
            } else {
                emptyCard
            }
        }
        .navigationTitle("用量统计")
        .navigationBarTitleDisplayMode(.inline)
        .task { if !loadedOnce { await load() } }
        .accessibilityIdentifier("tonoUsage.page")
        .trackDebugPage("tono_usage_summary_page")
    }

    // MARK: - Range

    private var spanPicker: some View {
        HStack(spacing: 8) {
            ForEach(Span.allCases) { value in
                Button {
                    guard span != value else { return }
                    span = value
                    selectedDate = nil
                    Task { await load() }
                } label: {
                    Text(value.title)
                        .font(.system(size: 13, weight: span == value ? .semibold : .regular))
                        .foregroundStyle(span == value ? TonoWalletChrome.accentInk : HomeSpec.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(height: 32)
                        .background(span == value ? TonoWalletChrome.accent : HomeSpec.textPrimary.opacity(0.06),
                                    in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("tonoUsage.span.\(value.rawValue)")
            }
            Spacer(minLength: 0)
        }
    }

    // MARK: - Summary

    private func summaryCard(_ summary: TonoUsageSummary) -> some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 12) {
                Text("期间总消耗")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                HStack(alignment: .firstTextBaseline, spacing: 5) {
                    Text(TonoCreditPresentation.credits(summary.totalMicroCredits))
                        .font(.system(size: 30, weight: .bold, design: .rounded))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                        .accessibilityIdentifier("tonoUsage.total")
                    Text("积分")
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
                HStack(spacing: 18) {
                    metric(title: "活跃天数", value: "\(activeDays) 天")
                    metric(title: "日均消耗", value: "\(averagePerActiveDay) 积分")
                }
                Text("\(TonoCreditPresentation.usageDay(summary.since)) 至 \(TonoCreditPresentation.usageDay(summary.until))")
                    .font(.system(size: 11.5))
                    .foregroundStyle(HomeSpec.textTertiary)
            }
        }
    }

    private func metric(title: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.system(size: 11.5))
                .foregroundStyle(HomeSpec.textTertiary)
            Text(value)
                .font(.system(size: 14, weight: .semibold))
                .monospacedDigit()
                .foregroundStyle(HomeSpec.textPrimary)
        }
    }

    // MARK: - Chart

    private var chartCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 10) {
                Text("按天消耗")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textSecondary)
                Chart(chartDays, id: \.date) { day in
                    BarMark(
                        x: .value("日期", shortDay(day.date)),
                        y: .value("积分", creditValue(day.chargedMicroCredits))
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 3, style: .continuous))
                    .foregroundStyle(
                        (selectedDate == nil || selectedDate == day.date)
                            ? TonoWalletChrome.accent
                            : TonoWalletChrome.accent.opacity(0.25)
                    )
                }
                .chartXSelection(value: $selectedDate)
                .chartXAxis {
                    AxisMarks(values: .automatic(desiredCount: 4)) { value in
                        AxisValueLabel {
                            if let label = value.as(String.self) {
                                Text(label)
                                    .font(.system(size: 10))
                                    .foregroundStyle(HomeSpec.textTertiary)
                            }
                        }
                        AxisGridLine().foregroundStyle(Color.clear)
                        AxisTick().foregroundStyle(Color.clear)
                    }
                }
                .chartYAxis {
                    AxisMarks(position: .trailing, values: .automatic(desiredCount: 3)) { value in
                        AxisGridLine(stroke: StrokeStyle(lineWidth: 0.5, dash: [2, 3]))
                            .foregroundStyle(TonoWalletChrome.hairlineColor)
                        AxisValueLabel {
                            if let number = value.as(Double.self) {
                                Text(TonoCreditPresentation.grouped(String(Int(number))))
                                    .font(.system(size: 10))
                                    .foregroundStyle(HomeSpec.textTertiary)
                            }
                        }
                    }
                }
                .frame(height: chartHeight)
                .accessibilityIdentifier("tonoUsage.chart")
                Text("点一下柱子查看当天的消耗与调用次数。今天的数据仍在对账，刷新后才更新。")
                    .font(.system(size: 11.5))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var chartHeight: CGFloat { chartDays.count > 40 ? 170 : 150 }

    private func selectedDayCard(_ day: TonoUsageDay) -> some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .firstTextBaseline) {
                    Text(TonoCreditPresentation.usageDay(day.date))
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Spacer(minLength: 8)
                    Text("\(TonoCreditPresentation.credits(day.chargedMicroCredits)) 积分")
                        .font(.system(size: 14, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                }
                Text(day.routes.isEmpty
                     ? "没有用量明细"
                     : day.routes.map { "\($0.route) × \($0.count)" }.joined(separator: "，"))
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityIdentifier("tonoUsage.selected")
    }

    // MARK: - List

    private var dayList: some View {
        VStack(alignment: .leading, spacing: 0) {
            TonoSectionLabel(text: "每天明细")
            TonoRowCard {
                ForEach(Array(chartDays.reversed().enumerated()), id: \.element.date) { index, day in
                    dayRow(day)
                    if index < chartDays.count - 1 {
                        TonoRowDivider(leadingInset: 16)
                    }
                }
            }
        }
    }

    private func dayRow(_ day: TonoUsageDay) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(TonoCreditPresentation.usageDay(day.date))
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(day.routes.isEmpty
                     ? "没有用量明细"
                     : day.routes.map { "\($0.route) × \($0.count)" }.joined(separator: "，"))
                    .font(.system(size: 11.5))
                    .foregroundStyle(HomeSpec.textTertiary)
                    .lineLimit(1)
            }
            Spacer(minLength: 8)
            Text("\(TonoCreditPresentation.credits(day.chargedMicroCredits)) 积分")
                .font(.system(size: 13, weight: .medium))
                .monospacedDigit()
                .foregroundStyle(HomeSpec.textPrimary)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 11)
        .accessibilityIdentifier("tonoUsage.day.\(day.date)")
    }

    private var emptyCard: some View {
        TonoCard {
            VStack(alignment: .leading, spacing: 8) {
                Text(errorText ?? "当前环境暂无用量记录")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(isDevelopment
                     ? "测试环境暂不产生模型与语音用量；切回生产环境后可查看真实用量。"
                     : "云端模型、语音或网页搜索产生用量后，这里会按天统计消耗。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Button("重新读取") { Task { await load() } }
                    .buttonStyle(TonoActionButtonStyle(emphasis: .outlined))
                    .accessibilityIdentifier("tonoUsage.retry")
            }
        }
        .accessibilityIdentifier("tonoUsage.empty")
    }

    // MARK: - Formatting

    private func creditValue(_ micro: String) -> Double {
        Double(TonoCreditFormat.amount(micro) ?? "0") ?? 0
    }

    /// `2026-12-11` → `12/11`; the axis stays short on a 90-day window.
    private func shortDay(_ text: String) -> String {
        let parts = text.split(separator: "-")
        guard parts.count == 3, let month = Int(parts[1]), let day = Int(parts[2]) else { return text }
        return "\(month)/\(day)"
    }

    // MARK: - Loading

    private func load() async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        guard let today = TonoUsageProtocol.today(),
              let since = TonoUsageProtocol.sinceDate(lastDays: span.rawValue, until: today),
              case .window(let window) = TonoUsageProtocol.window(
                since: since,
                until: today,
                timeZone: TonoUsageProtocol.defaultTimeZone,
                today: today) else {
            summary = nil
            loadedOnce = true
            errorText = "时间范围无效。"
            return
        }
        let startedAt = Date()
        DebugTelemetry.action("wallet", "usage_summary_load", fields: ["range": span.rawValue])
        let outcome = TonoUsageProtocol.classify(
            await TonoTopupTransport.client().get(TonoUsageProtocol.path, query: window.query))
        loadedOnce = true
        switch outcome {
        case .summary(let value):
            summary = value
            errorText = nil
            if let selectedDate, !value.days.contains(where: { $0.date == selectedDate }) {
                self.selectedDate = nil
            }
        case .rangeTooLarge:
            summary = nil
            errorText = "时间范围超过 92 天，请缩小范围。"
        case .invalidRequest:
            summary = nil
            errorText = "时间范围无效。"
        case .signedOut, .unauthorized:
            summary = nil
            errorText = "登录已失效，请重新登录。"
        case .rejected:
            summary = nil
            errorText = "当前账号不能查看用量。"
        case .protocolError:
            summary = nil
            errorText = "用量数据格式无法识别，请稍后再试。"
        case .transient:
            summary = nil
            errorText = "暂时无法读取用量，请稍后再试。"
        }
        DebugTelemetry.result("wallet", "usage_summary_load", ok: errorText == nil,
                              durationMs: DebugTelemetry.ms(since: startedAt), error: errorText,
                              fields: ["range": span.rawValue,
                                       "days": summary?.days.count ?? 0])
    }
}
