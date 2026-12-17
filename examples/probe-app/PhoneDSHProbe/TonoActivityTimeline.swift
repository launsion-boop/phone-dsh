// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 账户与用量 › 已用用量环形图卡（spec/v1/tono-account.md §13.8）。
//
// Reads a single 30-day `GET /v1/usage/summary` window and aggregates spending
// client-side for 今天 / 7天 / 30天 into a donut ring (total in the center) plus
// a compact right-hand legend (对话 / 语音 / 搜索 / 通话 / 其他). Tapping a
// legend row focuses that slice in the donut center; tapping again clears focus.

import PhoneDSH
import SwiftUI

/// Time window selectable inside the 已用用量 card's recessed segmented tab.
enum TonoUsageSpan: Int, CaseIterable, Identifiable {
    case today = 1
    case sevenDays = 7
    case thirtyDays = 30

    var id: Int { rawValue }

    var title: String {
        switch self {
        case .today: return "今天"
        case .sevenDays: return "7天"
        case .thirtyDays: return "30天"
        }
    }

    var tagSuffix: String {
        switch self {
        case .today: return "today"
        case .sevenDays: return "7d"
        case .thirtyDays: return "30d"
        }
    }
}

/// Service categories shown in the 已用用量 donut chart.
enum TonoUsageCategory: String, CaseIterable, Identifiable {
    case chat, voice, search, call, other

    var id: String { rawValue }

    var title: String {
        switch self {
        case .chat: return "对话"
        case .voice: return "语音"
        case .search: return "搜索"
        case .call: return "通话"
        case .other: return "其他"
        }
    }

    func color(for scheme: ColorScheme) -> Color {
        switch (self, scheme) {
        case (.chat, .dark):   return Color(red: 0x3B / 255, green: 0x82 / 255, blue: 0xF6 / 255)
        case (.chat, _):       return Color(red: 0x25 / 255, green: 0x63 / 255, blue: 0xEB / 255)
        case (.voice, .dark):  return Color(red: 0x34 / 255, green: 0xD3 / 255, blue: 0x99 / 255)
        case (.voice, _):      return Color(red: 0x10 / 255, green: 0xB9 / 255, blue: 0x81 / 255)
        case (.search, .dark): return Color(red: 0xFB / 255, green: 0xBF / 255, blue: 0x24 / 255)
        case (.search, _):     return Color(red: 0xF5 / 255, green: 0x9E / 255, blue: 0x0B / 255)
        case (.call, .dark):   return Color(red: 0xA7 / 255, green: 0x8B / 255, blue: 0xFA / 255)
        case (.call, _):       return Color(red: 0x8B / 255, green: 0x5C / 255, blue: 0xF6 / 255)
        case (.other, .dark):  return Color(red: 0x9C / 255, green: 0xA3 / 255, blue: 0xAF / 255)
        case (.other, _):      return Color(red: 0x6B / 255, green: 0x72 / 255, blue: 0x80 / 255)
        }
    }

    static func classify(route: String) -> TonoUsageCategory {
        let r = route.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if r == "chat" || r.hasPrefix("llm") { return .chat }
        if r.hasPrefix("tts") || r.hasPrefix("asr") || r.hasPrefix("stt") || r.hasPrefix("voice") { return .voice }
        if r.hasPrefix("search") || r.hasPrefix("web_search") { return .search }
        if r.hasPrefix("call") || r.hasPrefix("phone") || r.hasPrefix("telephony") { return .call }
        return .other
    }
}

/// Aggregated usage breakdown for one span — pure data so tests can verify it directly.
struct TonoUsageBreakdown: Equatable {
    struct Slice: Equatable, Identifiable {
        let category: TonoUsageCategory
        let microCredits: Int64
        let fraction: Double
        let percent: Int

        var id: TonoUsageCategory { category }
        var microCreditsString: String { String(microCredits) }
    }

    let totalMicroCredits: Int64
    let slices: [Slice]

    var isEmpty: Bool { totalMicroCredits <= 0 || slices.isEmpty }
    var totalMicroCreditsString: String { String(totalMicroCredits) }

    static let coreCategories: [TonoUsageCategory] = [.chat, .voice, .search, .call]

    static func compute(days: [TonoUsageDay], span: TonoUsageSpan, today: String?) -> TonoUsageBreakdown {
        let since: String? = today.flatMap { TonoUsageProtocol.sinceDate(lastDays: span.rawValue, until: $0) }
        var totals: [TonoUsageCategory: Int64] = [:]

        for day in days {
            if let since, day.date < since { continue }
            if let today, day.date > today { continue }
            var routeSum: Int64 = 0
            for route in day.routes {
                guard let charged = Int64(route.chargedMicroCredits), charged > 0 else { continue }
                let category = TonoUsageCategory.classify(route: route.route)
                totals[category, default: 0] &+= charged
                routeSum &+= charged
            }
            if routeSum == 0, let dayTotal = Int64(day.chargedMicroCredits), dayTotal > 0 {
                totals[.other, default: 0] &+= dayTotal
            }
        }

        let grandTotal = totals.values.reduce(Int64(0), &+)
        var categories = coreCategories
        if (totals[.other] ?? 0) > 0 { categories.append(.other) }

        let slices = categories.map { category -> Slice in
            let amount = totals[category] ?? 0
            guard grandTotal > 0, amount > 0 else {
                return Slice(category: category, microCredits: 0, fraction: 0, percent: 0)
            }
            let fraction = Double(amount) / Double(grandTotal)
            let pct = max(1, Int((fraction * 100).rounded()))
            return Slice(category: category, microCredits: amount, fraction: fraction, percent: min(100, pct))
        }
        return TonoUsageBreakdown(totalMicroCredits: grandTotal, slices: slices)
    }
}

/// 已用用量 card: recessed 今天/7天/30天 segmented tab + donut chart + compact legend.
struct TonoUsedUsageCard: View {
    var refreshNonce: Int = 0

    @Environment(\.colorScheme) private var colorScheme
    @State private var span: TonoUsageSpan = .thirtyDays
    @State private var usageDays: [TonoUsageDay] = []
    @State private var selectedCategory: TonoUsageCategory?
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var failed = false

    private static let windowDays = 30
    private static let donutSize: CGFloat = 124
    private static let ringStroke: CGFloat = 14
    private static let activeRingStroke: CGFloat = 16

    private var breakdown: TonoUsageBreakdown {
        TonoUsageBreakdown.compute(days: usageDays, span: span, today: TonoUsageProtocol.today())
    }

    private var focusedSlice: TonoUsageBreakdown.Slice? {
        guard let selectedCategory else { return nil }
        return breakdown.slices.first { $0.category == selectedCategory && $0.microCredits > 0 }
    }

    var body: some View {
        TonoCard(padding: 18, radius: TonoWalletChrome.heroRadius) {
            headerRow
                .padding(.bottom, 16)

            if !loadedOnce && loading {
                TonoSkeletonRows(count: 3)
            } else if failed && usageDays.isEmpty {
                errorRow
            } else {
                donutContent
            }
        }
        .task(id: refreshNonce) { await load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("usage.card")
    }

    // MARK: - Header with embedded subtle span tabs

    private var headerRow: some View {
        HStack(alignment: .center, spacing: 8) {
            Text("已用用量")
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(HomeSpec.textPrimary)
            Spacer(minLength: 8)
            recessedSpanTabs
        }
    }

    private var recessedSpanTabs: some View {
        HStack(spacing: 2) {
            ForEach(TonoUsageSpan.allCases) { item in
                let isSelected = item == span
                Button {
                    guard span != item else { return }
                    withAnimation(.easeInOut(duration: 0.16)) {
                        span = item
                        selectedCategory = nil
                    }
                    DebugTelemetry.action("wallet", "usage_span_select", fields: ["span": item.tagSuffix])
                } label: {
                    Text(item.title)
                        .font(.system(size: 11.5, weight: isSelected ? .semibold : .medium))
                        .foregroundStyle(isSelected ? HomeSpec.textPrimary : HomeSpec.textSecondary)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(
                            RoundedRectangle(cornerRadius: 6, style: .continuous)
                                .fill(isSelected ? selectedTabFill : Color.clear)
                                .shadow(color: isSelected ? Color.black.opacity(colorScheme == .dark ? 0.25 : 0.06) : .clear,
                                        radius: 1.5, x: 0, y: 1)
                        )
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("usage.span.\(item.tagSuffix)")
            }
        }
        .padding(2)
        .background(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(HomeSpec.textPrimary.opacity(colorScheme == .dark ? 0.06 : 0.045))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .strokeBorder(TonoWalletChrome.hairlineColor, lineWidth: TonoWalletChrome.hairline)
        )
    }

    private var selectedTabFill: Color {
        colorScheme == .dark ? Color.white.opacity(0.14) : TonoWalletChrome.cardFill
    }

    // MARK: - Donut + Legend

    private var donutContent: some View {
        let current = breakdown
        return HStack(alignment: .center, spacing: 18) {
            donutRing(current)
                .frame(width: Self.donutSize, height: Self.donutSize)
                .contentShape(Circle())
                .onTapGesture {
                    if selectedCategory != nil {
                        withAnimation(.easeInOut(duration: 0.15)) { selectedCategory = nil }
                    }
                }
                .accessibilityIdentifier("usage.donut")

            VStack(alignment: .leading, spacing: 10) {
                ForEach(current.slices) { slice in
                    legendRow(slice)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func donutRing(_ current: TonoUsageBreakdown) -> some View {
        let segments = ringSegments(for: current.slices)
        return ZStack {
            Circle()
                .stroke(HomeSpec.textPrimary.opacity(colorScheme == .dark ? 0.09 : 0.06),
                        lineWidth: Self.ringStroke)

            ForEach(segments, id: \.slice.id) { seg in
                let isFocused = selectedCategory == seg.slice.category
                let isDimmed = selectedCategory != nil && !isFocused
                Circle()
                    .trim(from: seg.start, to: seg.end)
                    .stroke(seg.slice.category.color(for: colorScheme),
                            style: StrokeStyle(lineWidth: isFocused ? Self.activeRingStroke : Self.ringStroke,
                                               lineCap: .butt))
                    .rotationEffect(.degrees(-90))
                    .opacity(isDimmed ? 0.25 : 1)
                    .animation(.easeInOut(duration: 0.18), value: selectedCategory)
            }

            VStack(spacing: 2) {
                if let focused = focusedSlice {
                    Text(TonoCreditPresentation.credits(focused.microCreditsString))
                        .font(.system(size: 18, weight: .bold, design: .rounded))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                    Text("\(focused.category.title) · \(focused.percent)%")
                        .font(.system(size: 11))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .lineLimit(1)
                } else {
                    Text(TonoCreditPresentation.credits(current.totalMicroCreditsString))
                        .font(.system(size: 18, weight: .bold, design: .rounded))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.6)
                        .accessibilityIdentifier("usage.total")
                    Text(current.isEmpty ? "暂无消耗" : "已用积分")
                        .font(.system(size: 11))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .lineLimit(1)
                }
            }
            .padding(.horizontal, 18)
        }
        .padding(Self.activeRingStroke / 2)
    }

    private struct RingSegment {
        let slice: TonoUsageBreakdown.Slice
        let start: CGFloat
        let end: CGFloat
    }

    private func ringSegments(for slices: [TonoUsageBreakdown.Slice]) -> [RingSegment] {
        let nonZero = slices.filter { $0.microCredits > 0 }
        guard !nonZero.isEmpty else { return [] }
        let gap: CGFloat = nonZero.count > 1 ? 0.008 : 0
        var cursor: CGFloat = 0
        return nonZero.map { slice in
            let spanLen = max(0, CGFloat(slice.fraction))
            let start = cursor
            let end = max(start, min(1, cursor + spanLen - gap))
            cursor += spanLen
            return RingSegment(slice: slice, start: start, end: end)
        }
    }

    private func legendRow(_ slice: TonoUsageBreakdown.Slice) -> some View {
        let hasUsage = slice.microCredits > 0
        let isFocused = hasUsage && selectedCategory == slice.category
        let isDimmed = selectedCategory != nil && !isFocused
        return Button {
            guard hasUsage else { return }
            withAnimation(.easeInOut(duration: 0.15)) {
                selectedCategory = isFocused ? nil : slice.category
            }
        } label: {
            HStack(spacing: 7) {
                RoundedRectangle(cornerRadius: 2.5, style: .continuous)
                    .fill(slice.category.color(for: colorScheme).opacity(hasUsage ? 1 : 0.45))
                    .frame(width: 8, height: 8)
                Text(slice.category.title)
                    .font(.system(size: 13, weight: isFocused ? .semibold : .regular))
                    .foregroundStyle(hasUsage ? HomeSpec.textPrimary : HomeSpec.textSecondary)
                    .lineLimit(1)
                Spacer(minLength: 4)
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(TonoCreditPresentation.credits(slice.microCreditsString))
                        .font(.system(size: 12.5, weight: .medium))
                        .monospacedDigit()
                        .foregroundStyle(hasUsage ? HomeSpec.textSecondary : HomeSpec.textTertiary)
                        .lineLimit(1)
                    Text("\(slice.percent)%")
                        .font(.system(size: 11.5))
                        .monospacedDigit()
                        .foregroundStyle(HomeSpec.textTertiary)
                        .lineLimit(1)
                }
            }
            .opacity(isDimmed ? 0.35 : 1)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!hasUsage)
        .accessibilityIdentifier("usage.category.\(slice.category.rawValue)")
    }

    private var errorRow: some View {
        HStack {
            Text("暂时无法读取用量")
                .font(.system(size: 14))
                .foregroundStyle(HomeSpec.textSecondary)
            Spacer(minLength: 8)
            Button("重试") { Task { await load() } }
                .font(.system(size: 14, weight: .medium))
                .accessibilityIdentifier("usage.retry")
        }
        .accessibilityIdentifier("usage.error")
    }

    // MARK: - Loading

    private func load() async {
        guard !loading else { return }
        loading = true
        defer { loading = false; loadedOnce = true }
        let startedAt = Date()
        let client = TonoTopupTransport.client()
        var ok = false
        if let today = TonoUsageProtocol.today(),
           let since = TonoUsageProtocol.sinceDate(lastDays: Self.windowDays, until: today),
           case .window(let window) = TonoUsageProtocol.window(since: since, until: today, today: today) {
            if case .summary(let summary) = TonoUsageProtocol.classify(
                await client.get(TonoUsageProtocol.path, query: window.query)) {
                usageDays = summary.days
                ok = true
            }
        }
        failed = !ok
        DebugTelemetry.result("wallet", "usage_donut_load", ok: ok,
                              durationMs: DebugTelemetry.ms(since: startedAt),
                              fields: ["days": usageDays.count])
    }
}
