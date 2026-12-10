// SPDX-License-Identifier: MIT

import SwiftUI
import UIKit

/// The one activity surface in the Bot chat: a compact Bot bubble at the
/// bottom-leading corner immediately above the composer when concrete status
/// text, an approval prompt, or a failure notice is present.
///
/// Visibility is owned jointly by `BotChatPage` (`presence.showsActivityBubble`)
/// and placeholder suppression (`BotActivityPhrases.bubbleDisplayText`):
/// generic thinking/replying placeholders (`"等待响应"`, `"思考中…"`, `"正在回复…"`,
/// etc.) resolve to `""` and render nothing at all inside the page's reserved
/// band. Once concrete task progress, `"等你确认"`, or a problem notice arrives,
/// the Bot bubble (`HomeSpec.surface` + `0.5pt` `HomeSpec.borderList` +
/// `HomeSpec.botBubbleShape`) fades in smoothly up to `maxWidth`.
struct BotActivityBubble: View {
    static let height: CGFloat = 38
    static let lineHeight: CGFloat = 22
    static let fontSize: CGFloat = 15
    /// Room for a normal 4–19-character task sentence at the larger type size.
    static let maxWidthRatio: CGFloat = 0.94
    static func bandHeight(forLineHeight value: CGFloat) -> CGFloat {
        max(height, value + 16)
    }
    /// The lifecycle's sentence, exactly what `BotHeaderPresence.line` carries.
    let activity: BotActivity?
    /// Whether the Bot turn is actively working right now (enables the 800ms gap hold).
    var turnActive = true
    /// Waiting for the user or reporting a failure: no glint.
    var quiet = false
    /// A failure: danger tint.
    var problem = false
    /// Width cap from the page; `.infinity` (unmeasured) leaves the bubble
    /// uncapped.
    var maxWidth: CGFloat = .infinity

    @ScaledMetric(relativeTo: .callout) private var scaledFontSize = BotActivityBubble.fontSize
    @ScaledMetric(relativeTo: .callout) private var scaledLineHeight = BotActivityBubble.lineHeight
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.botPageActive) private var pageActive
    @Environment(\.legibilityWeight) private var legibilityWeight
    @Environment(\.botActivityPrefersCrossFade) private var crossFadeOverride
    /// Grok-Bot-parity pacing: 800ms dwell, 800ms gap hold, 2.5s thinking /
    /// 5s generic quiet window, 220ms exit freeze, 60s timer.
    @State private var pacer: BotActivityPacer
    @State private var clockTask: Task<Void, Never>?

    init(
        activity: BotActivity?,
        turnActive: Bool = true,
        quiet: Bool = false,
        problem: Bool = false,
        maxWidth: CGFloat = .infinity
    ) {
        self.activity = activity
        self.turnActive = turnActive
        self.quiet = quiet
        self.problem = problem
        self.maxWidth = maxWidth
        var initial = BotActivityPacer()
        initial.receive(
            activity,
            turnActive: turnActive,
            urgent: quiet || problem,
            problem: problem,
            at: BotActivityLineState.now
        )
        _pacer = State(initialValue: initial)
    }

    private var animated: Bool { !reduceMotion && pageActive && !quiet && !problem }
    private var animatesGeometry: Bool {
        animated && !(crossFadeOverride ?? UIAccessibility.prefersCrossFadeTransitions)
    }
    private var measurementFont: Font {
        .system(size: scaledFontSize,
                weight: legibilityWeight == .bold ? .semibold : .regular)
    }

    /// The pacer publishes synchronously only when its inputs change; an urgent
    /// (waiting/problem) presentation must never show a stale queued sentence.
    private var presentedPacer: BotActivityPacer {
        guard quiet || problem,
              let activity,
              !BotActivityPacer.isSameStep(pacer.shown, activity) else {
            return pacer
        }
        var current = pacer
        current.receive(activity, turnActive: turnActive, urgent: true, problem: problem,
                        at: BotActivityLineState.now)
        return current
    }

    var body: some View {
        let resolved = presentedPacer
        let displayText = resolved.displayText
        let showsBubble = resolved.isVisible && (problem || !displayText.isEmpty)

        ZStack(alignment: .leading) {
            if showsBubble || (resolved.isExiting && !displayText.isEmpty) {
                bubbleSurface(text: displayText)
                    .opacity(showsBubble ? 1 : 0)
                    .accessibilityHidden(!showsBubble)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(displayText)
                    .accessibilityIdentifier("bot.activity.bubble")
            }
        }
        .frame(height: Self.bandHeight(forLineHeight: scaledLineHeight))
        .frame(maxWidth: maxWidth, alignment: .leading)
        .animation(animated ? .easeOut(duration: 0.22) : nil, value: showsBubble)
        .animation(animatesGeometry ? .easeOut(duration: 0.22) : nil, value: displayText)
        .onAppear { receiveInput() }
        .onDisappear {
            clockTask?.cancel()
            clockTask = nil
        }
        .onChange(of: activity) { _, _ in receiveInput() }
        .onChange(of: turnActive) { _, _ in receiveInput() }
        .onChange(of: quiet) { _, _ in receiveInput() }
        .onChange(of: problem) { _, _ in receiveInput() }
        .onChange(of: pageActive) { _, _ in
            clockTask?.cancel()
            clockTask = nil
            if pageActive { receiveInput() }
        }
    }

    private func receiveInput() {
        pacer.receive(
            activity,
            turnActive: turnActive,
            urgent: quiet || problem,
            problem: problem,
            at: BotActivityLineState.now
        )
        scheduleClock()
    }

    /// One task that wakes at the pacer's single earliest deadline, so the
    /// bubble never runs a per-frame timer and never rotates mid-step.
    private func scheduleClock() {
        clockTask?.cancel()
        clockTask = nil
        guard pageActive, pacer.nextDeadline != nil else { return }
        clockTask = Task { @MainActor in
            while !Task.isCancelled {
                guard let target = pacer.nextDeadline else { return }
                let delay = max(0, target - BotActivityLineState.now)
                try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000)
                guard !Task.isCancelled else { return }
                pacer.tick(at: BotActivityLineState.now)
            }
        }
    }

    private func bubbleSurface(text: String) -> some View {
        measurement(text: text)
            .overlay(alignment: .leading) {
                BotActivityShimmerText(
                    text: text, quiet: quiet || problem,
                    ink: problem ? BotActivityShimmerText.failureInk : BotActivityShimmerText.silver,
                    staticInk: problem ? BotActivityShimmerText.failureInk : BotActivityShimmerText.quietInk,
                    fillsWidth: false, animatesSwap: true,
                    height: scaledLineHeight, fontSize: scaledFontSize)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .clipped()
            .padding(.horizontal, 12)
            .frame(height: Self.bandHeight(forLineHeight: scaledLineHeight))
            .background(HomeSpec.surface, in: HomeSpec.botBubbleShape)
            .overlay(HomeSpec.botBubbleShape.strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
            // The cap comes after the surface: this flexible wrapper only
            // narrows the sentence's proposed width, so the visible bubble
            // still hugs short text instead of filling the 94% column.
            .frame(maxWidth: maxWidth, alignment: .leading)
    }

    /// Only current content measures the surface, mirroring
    /// `BotActivityShimmerText`'s split between the main body and the
    /// non-shimmering tabular-digit ` · N 分钟` suffix.
    private func measurement(text: String) -> some View {
        let parts = BotActivityPhrases.splitDurationSuffix(text)
        return HStack(spacing: 0) {
            Text(parts.body)
                .font(measurementFont)
                .lineLimit(1)
                .truncationMode(.tail)
            if let suffix = parts.suffix {
                Text(suffix)
                    .font(measurementFont.monospacedDigit())
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
            }
        }
        .hidden()
        .frame(height: scaledLineHeight)
    }
}
