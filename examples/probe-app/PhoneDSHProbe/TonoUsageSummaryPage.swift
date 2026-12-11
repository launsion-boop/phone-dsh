// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 用量统计（spec/v1/tono-account.md §13.8）。
//
// The last 30 days by default, up to 92. The window is resolved and clamped by the
// shared protocol code **before** the request, and today's bucket is never cached:
// the cloud keeps reconciling it, so the screen holds it only for this appearance.

import PhoneDSH
import SwiftUI

struct TonoUsageSummaryPage: View {
    private enum Span: Int, CaseIterable, Identifiable {
        case thirty = 30
        case ninetyTwo = 92

        var id: Int { rawValue }
        var title: String { self == .thirty ? "最近 30 天" : "最近 92 天" }
    }

    @State private var span: Span = .thirty
    @State private var summary: TonoUsageSummary?
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var errorText: String?

    var body: some View {
        List {
            Section {
                Picker("时间范围", selection: $span) {
                    ForEach(Span.allCases) { span in
                        Text(span.title).tag(span)
                    }
                }
                .pickerStyle(.segmented)
                .onChange(of: span) { _, _ in Task { await load() } }
                .accessibilityIdentifier("tonoUsage.span")
            } footer: {
                Text("用量按当地日期汇总，今天的数据仍在对账，刷新后才更新。")
            }

            if let summary, !summary.isEmpty {
                Section {
                    LabeledContent("合计", value: "\(summary.displayTotal) 积分")
                        .accessibilityIdentifier("tonoUsage.total")
                    ForEach(summary.days, id: \.date) { day in
                        dayRow(day, maximum: maximumCharge)
                    }
                } header: {
                    Text("\(summary.since) 至 \(summary.until)")
                }
            } else {
                Section {
                    Text(statusText)
                        .font(.subheadline)
                        .foregroundStyle(HomeSpec.textSecondary)
                        .accessibilityIdentifier("tonoUsage.empty")
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("用量统计")
        .navigationBarTitleDisplayMode(.inline)
        .task { if !loadedOnce { await load() } }
        .refreshable { await load() }
        .accessibilityIdentifier("tonoUsage.page")
    }

    private var maximumCharge: String {
        TonoCreditFormat.maximum(summary?.days.map(\.chargedMicroCredits) ?? []) ?? "0"
    }

    private var statusText: String {
        if let errorText { return errorText }
        return loadedOnce ? "当前环境暂无用量记录" : "正在读取用量…"
    }

    /// A plain bar row: the ratio is presentation only, the amount beside it is the
    /// exact integer micro-credit value from the cloud.
    private func dayRow(_ day: TonoUsageDay, maximum: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(alignment: .firstTextBaseline) {
                Text(day.date)
                    .font(.caption)
                    .foregroundStyle(HomeSpec.textSecondary)
                Spacer(minLength: 8)
                Text("\(day.displayCharged) 积分")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(HomeSpec.textPrimary)
            }
            GeometryReader { proxy in
                let fraction = TonoCreditFormat.barFraction(day.chargedMicroCredits, of: maximum) ?? 0
                ZStack(alignment: .leading) {
                    Capsule().fill(HomeSpec.borderList)
                    Capsule().fill(HomeSpec.textPrimary)
                        .frame(width: max(proxy.size.width * fraction, fraction > 0 ? 3 : 0))
                }
            }
            .frame(height: 8)
            if day.routes.isEmpty {
                Text("没有用量明细")
                    .font(.caption2)
                    .foregroundStyle(HomeSpec.textTertiary)
            } else {
                Text(day.routes.map { "\($0.route) × \($0.count)" }.joined(separator: "，"))
                    .font(.caption2)
                    .foregroundStyle(HomeSpec.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 2)
        .accessibilityIdentifier("tonoUsage.day.\(day.date)")
    }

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
        let outcome = TonoUsageProtocol.classify(
            await TonoTopupTransport.client().get(TonoUsageProtocol.path, query: window.query))
        loadedOnce = true
        switch outcome {
        case .summary(let value):
            // §13.8: an answer that carries today's bucket is shown but not kept.
            summary = value
            errorText = nil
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
    }
}
