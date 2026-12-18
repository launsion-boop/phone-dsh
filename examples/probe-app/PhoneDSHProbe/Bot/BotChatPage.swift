// SPDX-License-Identifier: MIT

#if canImport(ProbeKit)
import ProbeKit
#endif
#if canImport(PhoneDSH)
import PhoneDSH
#endif
import PhoneDSHBLE
import PhoneDSHBot
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct BotChatPage: View {
    @ObservedObject var model: BotChatModel
    var cardActions: BotCardActions
    var onOpenInfo: () -> Void
    var onOpenInfoSection: (BotInfoSection) -> Void
    var hasOnlineDevices: Bool
    var onConnectDevice: () -> Void
    var onOpenSettings: (() -> Void)?
    var externalDocumentAction: ((BotUIRow) -> Void)?
    let isMainBot: Bool
    let onSelectBot: (String) -> Void
    let peerAppearance: (String) -> BotFishAppearance?
    let peerIsMainBot: (String) -> Bool
    let peerReaction: (String) -> BotFishReaction?
    let handleExternalDeepLink: (URL) -> Bool
    let openDrawer: (() -> Void)?
    /// Capture/test entry: focus the composer once so the keyboard-open layout
    /// can be reproduced without an XCUITest tap. Production pages leave this
    /// false; the interaction test still taps the field like a user.
    let initialComposerFocus: Bool
    /// Capture fixture: start with a multi-line draft so the composer is
    /// already at its grown height when the keyboard opens.
    let initialComposerText: String
    /// Fixture-only row-body counter; production pages pass nil.
    let transcriptProbe: BotTranscriptRenderProbe?
    private let initialAttachments: [BotDraftAttachment]
    private let initialAttachmentNotice: String?
    /// Optional runtime status banner rendered directly below the floating
    /// header so navigation chrome stays pinned to the top safe area.
    private let topBanner: AnyView?
    /// Suppresses the bottom bubble's duplicate `feedDegradedNotice` while a
    /// top runtime banner is already explaining the connection state.
    private let suppressFeedDegradedNotice: Bool

    @State private var sourceRow: BotUIRow?
    @State private var documentRow: BotUIRow?
    @State private var builtInBrowser = AppBrowserController.shared
    @State private var meetingStore = MeetingRecordingStore.shared
    @State private var timelineMeetingToOpen: MeetingDirectory?
    @State private var showingProviderSettings = false
    @State private var showingSetupSignIn = false
    @State private var needsModelSetup = false
    /// The attachment card's native preview. A path the host cannot resolve
    /// never reaches this state: `canOpenPath` hides the button instead.
    @State private var previewTarget: PreviewTarget?
    @State private var preservingHistoryPosition = false
    /// Height of the composer dock (notices + attachments + capsule), used to
    /// keep the newest transcript row above it on iOS 17.
    @State private var composerDockHeight: CGFloat = 0
    /// Bumped by the send button so the transcript can scroll after layout.
    @State private var sendScrollTick = 0
    /// A haptic turn is one this page sent; opening history must stay quiet.
    @State private var hapticTurnActive = false
    /// One coalesced autoscroll at a time. A streamed answer changes its
    /// height on every delta; calling `scrollTo` synchronously from every
    /// `onChange` keeps the stack re-measuring while the keyboard is also
    /// changing the viewport.
    @State private var transcriptScrollTask: Task<Void, Never>?
    /// The newest requested scroll target. A running task reads this box
    /// instead of cancelling and restarting for every delta; cancelling the
    /// previous 120ms sleep on each token starved the scroll until the stream
    /// paused, so a late Markdown/code/card height was never corrected.
    @State private var transcriptScrollRequest = BotTranscriptScrollRequest()
    /// Eager mode renders a bounded suffix of the loaded rows; this expands
    /// when the reader asks for older loaded rows.
    @State private var eagerRowLimit = 40
    /// Scroll metrics live in a plain class: the tail probe runs during layout
    /// and must not dirty the graph with `@State` writes on every scroll frame.
    @State private var scrollMetrics = BotTranscriptScrollMetrics()
    /// Only follow new content while the reader is at the tail. A drag away
    /// stops the autoscroll; coming back re-enables it.
    @State private var followsTail = true
    @State private var userScrolling = false
    /// The first tail placement after the page mounts is a plain jump, not
    /// an animated follow. A restored transcript used to slide into place on
    /// every launch because the coalesced follow animated its first two
    /// passes; corrections inside this window are unanimated too.
    @State private var initialTailPlacementPending = true
    @State private var initialTailPlacedAt: Date?
    /// In an eager stack the history loader is always mounted, so `onAppear`
    /// no longer means "the reader reached the top". A one-shot visibility
    /// check restores the old auto-page without paging off-screen history.
    @State private var historyAutoLoadScheduled = false
    /// The composer owns the draft, but the transcript's tap-to-dismiss needs
    /// to clear the same focus flag; otherwise the field can believe it is
    /// focused after the responder resigned and not reopen on the next tap.
    @FocusState private var composerFocused: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.botPageActive) private var botPageActive
    @ScaledMetric(relativeTo: .callout) private var activityLineHeight = BotActivityBubble.lineHeight

    init(model: BotChatModel, isMainBot: Bool = false,
         cardActions: BotCardActions = BotCardActions(),
         onOpenInfo: @escaping () -> Void = {},
         onOpenInfoSection: @escaping (BotInfoSection) -> Void = { _ in },
         onSelectBot: @escaping (String) -> Void = { _ in },
         peerAppearance: @escaping (String) -> BotFishAppearance? = { _ in nil },
         peerIsMainBot: @escaping (String) -> Bool = { _ in false },
         initialComposerFocus: Bool = false,
         initialComposerText: String = "",
         transcriptProbe: BotTranscriptRenderProbe? = nil,
         peerReaction: @escaping (String) -> BotFishReaction? = { _ in nil },
         openDrawer: (() -> Void)? = nil,
         hasOnlineDevices: Bool = false,
         onConnectDevice: @escaping () -> Void = {},
         onOpenSettings: (() -> Void)? = nil,
         handleExternalDeepLink: @escaping (URL) -> Bool = { _ in false },
         openDocument: ((BotUIRow) -> Void)? = nil,
         initialAttachments: [BotDraftAttachment] = [],
         initialAttachmentNotice: String? = nil,
         topBanner: AnyView? = nil,
         suppressFeedDegradedNotice: Bool = false) {
        self.model = model
        self.cardActions = cardActions
        self.onOpenInfo = onOpenInfo
        self.onOpenInfoSection = onOpenInfoSection
        self.hasOnlineDevices = hasOnlineDevices
        self.onConnectDevice = onConnectDevice
        self.onOpenSettings = onOpenSettings
        self.externalDocumentAction = openDocument
        self.isMainBot = isMainBot
        self.onSelectBot = onSelectBot
        self.initialComposerFocus = initialComposerFocus
        self.initialComposerText = initialComposerText
        self.transcriptProbe = transcriptProbe
        self.initialAttachments = initialAttachments
        self.initialAttachmentNotice = initialAttachmentNotice
        self.topBanner = topBanner
        self.suppressFeedDegradedNotice = suppressFeedDegradedNotice
        self.peerAppearance = peerAppearance
        self.peerIsMainBot = peerIsMainBot
        self.peerReaction = peerReaction
        self.handleExternalDeepLink = handleExternalDeepLink
        self.openDrawer = openDrawer
    }

    @Environment(\.homeInlineTopBar) private var inlineTopBar

    var body: some View {
        transcript
            .safeAreaInset(edge: .top, spacing: 0) {
                topChrome
            }
            .ignoresSafeArea(.container, edges: inlineTopBar != nil ? .top : [])
            .safeAreaInset(edge: .bottom, spacing: 0) {
                bottomChrome
            }
            .background(HomeSpec.page.ignoresSafeArea())
            .onPreferenceChange(BotComposerDockHeightKey.self) { height in
                composerDockHeight = height
            }
            .sheet(item: $sourceRow) { row in
                BotSourceSheet(row: row)
            }
            .sheet(item: $documentRow) { row in
                BotDocumentPreview(row: row)
            }
            .sheet(item: $previewTarget) { target in
                BotFilePreviewSheet(target: target)
            }
            .sheet(item: $timelineMeetingToOpen) { dir in
                NavigationStack {
                    MeetingDetailView(directory: dir)
                        .toolbar {
                            ToolbarItem(placement: .topBarLeading) {
                                Button(NativeText("完成", "Done")) {
                                    timelineMeetingToOpen = nil
                                }
                            }
                        }
                }
            }
            .sheet(isPresented: $showingProviderSettings, onDismiss: {
                model.refreshModelProviderPrompt()
                refreshModelSetupReadiness(wakeIfReady: true)
            }) {
                NavigationStack {
                    ModelProviderSettingsPage().homeSheetDone()
                }
                .homeSheetChrome()
            }
            .sheet(isPresented: $showingSetupSignIn, onDismiss: {
                model.refreshModelProviderPrompt()
                refreshModelSetupReadiness(wakeIfReady: true)
            }) {
                TonoSignInSheet()
            }
            .onAppear {
                refreshModelSetupReadiness(wakeIfReady: true)
            }
            .onChange(of: botPageActive) { _, active in
                if active {
                    refreshModelSetupReadiness(wakeIfReady: true)
                }
            }
            .task {
                #if canImport(UIKit) && !PDSH_PROBE_HOSTLESS_TESTS
                for await state in await TonoAccountSession.shared.states() {
                    updateModelSetupReadiness(signedIn: state.isSignedIn, wakeIfReady: true)
                }
                #endif
            }
            .alert("无法定位消息", isPresented: Binding(
                get: { model.deepLinkError != nil },
                set: { if !$0 { model.deepLinkError = nil } }
            )) {
                Button("好", role: .cancel) { model.deepLinkError = nil }
            } message: {
                Text(model.deepLinkError ?? "")
            }
            .onOpenURL { url in
                if !model.openDeepLink(url), handleExternalDeepLink(url) {
                    model.deepLinkError = nil
                }
            }
            .onAppear { model.noteInteraction() }
            .trackDebugPage("bot_chat_page")
    }

    /// Floating header and optional top banners over the full-height transcript.
    /// A soft vertical gradient veil behind the floating capsules keeps the
    /// status bar and pills legible while scrolled messages fade smoothly into
    /// view without a hard clip edge.
    private var topChrome: some View {
        VStack(spacing: 0) {
            header
            CloudCreditsBanner() // tono-account.md §11
        }
        // The runtime banner (e.g. "正在重新同步…" after returning from the
        // background) floats under the chrome instead of joining the safe-area
        // inset: as part of the inset its show/hide changed the transcript's
        // top inset by ~60pt and the rows visibly jumped up and back.
        .overlay(alignment: .bottom) {
            if let topBanner {
                topBanner
                    .alignmentGuide(.bottom) { $0[.top] }
                    .transition(.opacity)
            }
        }
        .background {
            HomeChromeEdgeFade(edge: .top)
                .padding(.bottom, -28)
                .ignoresSafeArea(edges: .top)
        }
    }

    /// Floating composer dock, activity bubble band, and conditional bottom
    /// banners over the full-height transcript. The composer carries a soft
    /// bottom-up gradient veil so scrolled messages gently fade behind the
    /// capsule while keeping the activity bubble and banners crisp above it.
    private var bottomChrome: some View {
        VStack(spacing: 0) {
            Color.clear
                .frame(height: 0)
                .allowsHitTesting(false)
                .modifier(XiaozhiChatProgressSlot(botID: model.context.botID))
                .modifier(BotSignInBannerSlot(suppressed: showingOnboardingSetupBubble))
                .zIndex(1)
            if let prompt = model.modelProviderPrompt {
                BotModelProviderPromptBanner(
                    prompt: prompt,
                    onConfigure: { showingProviderSettings = true },
                    onDismiss: { model.dismissModelProviderPrompt() }
                )
                .transition(.opacity.combined(with: .move(edge: .bottom)))
                .zIndex(1)
            }
            activityBubbleBand
                .zIndex(1)
            LiveVoiceCaptionDock(
                streamingOutputText: model.streamingText ?? "",
                horizontalInset: HomeSpec.chromeInset,
                bottomInset: 6
            )
            .zIndex(1)
            composerDock
                .background {
                    HomeChromeEdgeFade(edge: .bottom)
                        .padding(.top, -22)
                        .ignoresSafeArea(edges: .bottom)
                }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2),
                   value: model.modelProviderPrompt)
    }

    /// How far the header bust is lifted inside its 32pt frame.
    static let headerAvatarLift: CGFloat = 5.3

    /// Grok-style Bot header: one centered avatar+name capsule, and the DSH
    /// page's own 92×44 device/menu capsule on the trailing side. The leading
    /// spacer mirrors the trailing capsule so the Bot capsule is centered on
    /// the screen and can never grow under the menu. A hardware Bot shows its
    /// short name without the model suffix. The header has no activity line of
    /// its own; the one activity surface is the bottom bubble.

    private var header: some View {
        let topPad = inlineTopBar?.topPadding ?? HomeSpec.navTop
        let leadingPad = inlineTopBar?.leadingInset ?? HomeSpec.chromeInset
        let trailingPad = inlineTopBar?.trailingOcclusionWidth ?? HomeSpec.chromeInset
        let bottomPad: CGFloat = inlineTopBar != nil ? 6 : 0
        let totalHeight = topPad + HomeSpec.navButton + bottomPad

        let hardwareSpec = HardwareAvatarSpec.forBot(botID: model.context.botID, botName: model.botName)
        let capsuleName = hardwareSpec == nil ? model.botName : BotHeaderName.short(model.botName)
        let centerCapsule = Button {
            model.noteInteraction()
            onOpenInfo()
        } label: {
            HStack(spacing: 8) {
                // The only avatar on screen: its state, motion profile
                // and work style come from the same lifecycle as the
                // activity sentence in the bottom bubble.
                if let hardwareSpec {
                    HardwareAvatarView(spec: hardwareSpec, size: 32, circular: true)
                } else {
                    BotFishView(state: presence.fishState, size: 32, appearance: model.appearance,
                                crowned: isMainBot, reaction: model.reaction,
                                motionProfile: presence.motion,
                                workStyle: presence.workStyle)
                        // No disc: the bust's visible bounds sit ~5.3pt
                        // below the 32pt frame's centre; lift them onto the
                        // capsule's centre line. Mirrors Android
                        // `HEADER_AVATAR_LIFT_PT`.
                        .offset(y: -Self.headerAvatarLift)
                }
                Text(capsuleName)
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }
            .padding(.leading, 6)
            .padding(.trailing, 14)
            .frame(height: HomeSpec.navButton)
        }
        .buttonStyle(HomeFloatingSurfaceButtonStyle(shape: Capsule()))
        .accessibilityLabel("Bot 信息")
        .accessibilityIdentifier("bot.info.open")

        let trailingPill = HeaderActionPill(hasOnlineDevices: hasOnlineDevices,
                                            connectSymbol: "dot.radiowaves.left.and.right",
                                            connectAccessibilityLabel: NativeText("发现", "Discover"),
                                            showsConnectStatusDot: false,
                                            connectIdentifier: "bot.discover",
                                            trailingSymbol: "ellipsis",
                                            trailingAccessibilityLabel: onOpenSettings == nil ? nil : NativeText("设置", "Settings"),
                                            menuIdentifier: "bot.header.menu",
                                            showsMenuActivityDot: false,
                                            onConnect: {
                                                model.noteInteraction()
                                                onConnectDevice()
                                            },
                                            onTrailingAction: onOpenSettings.map { action in
                                                {
                                                    model.noteInteraction()
                                                    action()
                                                }
                                            }) {
            headerMenuItems
        }

        let drawerButton = openDrawer.map { openDrawer in
            Button(action: openDrawer) {
                VStack(alignment: .leading, spacing: 5) {
                    Capsule().frame(width: 18, height: 2.4)
                    Capsule().frame(width: 12, height: 2.4)
                }
                .foregroundStyle(HomeSpec.primaryButton)
                .frame(width: HomeSpec.navButton, height: HomeSpec.navButton)
            }
            .buttonStyle(HomeFloatingSurfaceButtonStyle(shape: Circle()))
            .accessibilityLabel("打开 Bot 列表")
            .accessibilityIdentifier("bot.drawer.open")
        }

        return Group {
            if let bar = inlineTopBar {
                BotInlineHeaderShell(bar: bar, leadingPad: leadingPad) {
                    if let drawerButton { drawerButton }
                } center: {
                    centerCapsule
                } trailing: {
                    trailingPill
                }
            } else {
                HStack(spacing: 0) {
                    if let drawerButton {
                        drawerButton
                        Color.clear
                            .frame(width: HomeSpec.navPillWidth - HomeSpec.navButton, height: 1)
                            .allowsHitTesting(false)
                            .accessibilityHidden(true)
                    } else {
                        Color.clear
                            .frame(width: HomeSpec.navPillWidth, height: 1)
                            .allowsHitTesting(false)
                            .accessibilityHidden(true)
                    }
                    centerCapsule
                        .frame(maxWidth: .infinity)
                    trailingPill
                }
                .padding(.horizontal, HomeSpec.chromeInset)
            }
        }
        .padding(.top, topPad)
        .padding(.bottom, bottomPad)
        .frame(height: totalHeight)
        .accessibilityElement(children: .contain)
    }

    /// Isolated leaf view that reads `\.homeShellTopBarMotion` so 120Hz shell
    /// drag updates only this 44pt header and never invalidates `BotChatPage.body`.
    private struct BotInlineHeaderShell<Leading: View, Center: View, Trailing: View>: View {
        @Environment(\.homeShellTopBarMotion) private var motion
        let bar: HomeInlineTopBar
        let leadingPad: CGFloat
        @ViewBuilder let leading: () -> Leading
        @ViewBuilder let center: () -> Center
        @ViewBuilder let trailing: () -> Trailing

        var body: some View {
            let layout = bar.resolvedLayout(for: motion, cardWidth: bar.windowWidth)
            ZStack {
                HStack(spacing: 0) {
                    leading()
                    Spacer(minLength: 0)
                    trailing()
                }
                .padding(.leading, leadingPad)
                .padding(.trailing, layout.effectiveTrailingPad)

                center()
                    .frame(maxWidth: layout.maxCenterWidth)
            }
        }
    }

    /// One lifecycle for the whole Bot page: fish state, motion and the
    /// activity bubble all read this value, so they always change together.
    private var presence: BotHeaderPresence {
        BotHeaderPresence.resolve(turnActive: model.showsActivityLine,
                                  lineActivity: model.lineActivity,
                                  pendingApprovals: model.pendingApprovalCount,
                                  fishState: model.fishState,
                                  problem: model.bubbleRuntimeNotice(
                                      suppressFeedDegraded: suppressFeedDegradedNotice))
    }

    /// The only activity surface: the bottom-leading bubble carries the
    /// lifecycle's short sentence with a restrained transition and glint
    /// immediately above the composer. It replaced the floating line under
    /// the header, so the page draws no separate status line.
    ///
    /// Layout is deliberately inert. The band is a sibling between the
    /// transcript's ScrollView and `BotComposerDock` — it is not in the scroll
    /// content, not inside `BotComposerDockHeightKey`, and not observed by
    /// `BotTranscriptViewportReader` or the tail preference. Its height is
    /// pinned to the scaled activity line box in both states, so a bubble
    /// appearing, disappearing or swapping to a longer sentence performs no
    /// vertical layout pass, moves no message and cannot re-trigger autoscroll.
    /// The cap is 94% of the transcript column; the bubble itself hugs its
    /// text. `allowsHitTesting(false)` keeps the reserved band from stealing a
    /// tap from the transcript or the composer.
    private var activityBubbleBand: some View {
        GeometryReader { proxy in
            let contentWidth = max(0, proxy.size.width)
            ZStack(alignment: .leading) {
                if let activity = presence.line {
                    BotActivityBubble(
                        activity: activity,
                        turnActive: presence.phase == BotHeaderPresence.Phase.working,
                        quiet: presence.lineIsQuiet,
                        problem: presence.lineIsProblem,
                        maxWidth: contentWidth > 0
                            ? contentWidth * BotActivityBubble.maxWidthRatio
                            : .infinity)
                        .transition(.opacity)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        }
        .frame(height: BotActivityBubble.bandHeight(forLineHeight: activityLineHeight))
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.top, 4)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2),
                   value: presence.showsActivityBubble)
        .allowsHitTesting(false)
    }

    @ViewBuilder
    private var headerMenuItems: some View {
        Text("跟进中 \(model.followingCount) · 需要你处理 \(model.needsAttentionCount)")
        Divider()
        Button("Bot 信息与设置", systemImage: "person.crop.circle") {
            openInfo(nil)
        }
        Button("记忆", systemImage: "brain") {
            openInfo(.memory)
        }
        Button("例行任务", systemImage: "repeat") {
            openInfo(.routines)
        }
        Button("审批记录", systemImage: "checkmark.shield") {
            openInfo(.approvals)
        }
    }

    private func openInfo(_ section: BotInfoSection?) {
        model.noteInteraction()
        if let section {
            onOpenInfoSection(section)
        } else {
            onOpenInfo()
        }
    }

    private var transcript: some View {
        ScrollViewReader { proxy in
            ScrollView {
                transcriptStack(proxy: proxy)
                    .background {
                        GeometryReader { content in
                            Color.clear.preference(
                                key: BotTranscriptContentHeightPreference.self,
                                value: content.size.height)
                        }
                    }
                    // The status line under the header was removed, so the
                    // transcript starts one block gap below the chrome; no
                    // empty band is reserved for a floating line any more.
                    .padding(.top, HomeSpec.blockGap)
                    // The 16pt bottom gap lives inside the stack, above the
                    // tail probe (see `transcriptContent`), so the probe is the
                    // true end of the content.
            }
            .coordinateSpace(name: "bot-transcript")
            // A short transcript (first send, a one-line reply) must sit at
            // the bottom like the main chat, not at the top with a huge blank
            // band between it and the composer. This is the layout half of
            // the "message pushed up / empty page" report; the short-content
            // scroll guard above is the other half.
            .defaultScrollAnchor(.bottom)
            // Relaunch jitter (2026-12-17 sim recording): a restored row above
            // the tail (routine card / Markdown) settles ~13pt taller after the
            // initial tail placement; without a size-change anchor the rows
            // dropped, then the follow pass animated them back in two steps.
            // While following the tail, keep the bottom edge fixed across
            // content size changes; reading history keeps the default anchor.
            .modifier(BotTranscriptSizeChangeAnchor(pinnedToTail: followsTail))
            .scrollDismissesKeyboard(.interactively)
            .modifier(BotTranscriptViewportReader(metrics: scrollMetrics) { height in
                // The keyboard is the dominant viewport change: it does not
                // alter the composer dock's own height, so the dock trigger
                // alone left the newest card under the keyboard. Follow the
                // tail when the visible transcript grows or shrinks.
                guard height > 0 else { return }
                followNewestContent(proxy: proxy)
            })
            .modifier(BotTranscriptScrollPhaseObserver { phase in
                switch phase {
                case .userDriven:
                    userScrolling = true
                case .settled:
                    // `onScrollPhaseChange` reports `.idle` for programmatic
                    // `scrollTo` too. Treating that as a user scroll away from
                    // the tail turned following off after the page's own
                    // scroll (e.g. to a question card), so the *next* card —
                    // the approval card — was never brought above the
                    // keyboard. Only a real gesture may move the flag.
                    let wasUserDriven = userScrolling
                    userScrolling = false
                    if wasUserDriven { updateFollowsTail(userDriven: true) }
                case .other:
                    break
                }
            })
            .onPreferenceChange(BotTranscriptContentHeightPreference.self) { height in
                guard height.isFinite, height >= 0,
                      abs(scrollMetrics.contentHeight - height) > 0.5 else { return }
                scrollMetrics.contentHeight = height
                // A card/list that changes height without a row id change still
                // needs to re-evaluate the short-transcript guard and follow.
                if followsTail { followNewestContent(proxy: proxy) }
            }
            .onPreferenceChange(BotTranscriptTailPreference.self) { tailY in
                guard tailY.isFinite else { return }
                scrollMetrics.tailY = tailY
                if userScrolling {
                    updateFollowsTail(userDriven: true)
                } else if !followsTail,
                          BotTranscriptLayoutSupport.isNearTail(
                              tailY: tailY,
                              viewportHeight: scrollMetrics.viewportHeight,
                              tolerance: 24) {
                    // A programmatic scroll can land on the tail without a
                    // user-driven settle. Re-arm following when the transcript
                    // is actually at the bottom again; otherwise a single
                    // stale false would silently stop all future streaming
                    // scrolls (the Bot page has no "back to latest" pill).
                    followsTail = true
                } else if followsTail, tailY < -1 {
                    // The viewport is past the content tail: the page is
                    // blank and the rows were pushed up. Re-anchor once the
                    // real content height is known, with a small retry cap so
                    // an unmeasured/unscrollable page cannot spin.
                    if abs(scrollMetrics.blankCorrectionContentHeight
                           - scrollMetrics.contentHeight) > 0.5 {
                        scrollMetrics.blankCorrectionContentHeight = scrollMetrics.contentHeight
                        scrollMetrics.blankCorrectionAttempts = 0
                    }
                    if scrollMetrics.blankCorrectionAttempts < 2,
                       Date().timeIntervalSince(scrollMetrics.lastBlankCorrectionAt) > 0.25 {
                        scrollMetrics.blankCorrectionAttempts += 1
                        scrollMetrics.lastBlankCorrectionAt = Date()
                        if BotTranscriptLayoutSupport.shouldScrollToTail(
                            contentHeight: scrollMetrics.contentHeight,
                            viewportHeight: scrollMetrics.viewportHeight) {
                            withAnimation(.easeOut(duration: 0.18)) {
                                proxy.scrollTo("bot-transcript-tail", anchor: .bottom)
                            }
                        } else if let first = model.displayRows.first?.id {
                            proxy.scrollTo(first, anchor: .top)
                        }
                    }
                } else if tailY >= -1 {
                    scrollMetrics.blankCorrectionAttempts = 0
                    scrollMetrics.blankCorrectionContentHeight = 0
                }
            }
            .onChange(of: model.visibleRows.last?.id) { _, last in
                guard !preservingHistoryPosition, model.scrollRequestID == nil,
                      last != nil else { return }
                followNewestContent(proxy: proxy)
            }
            .onChange(of: liveScrollKey) { _, key in
                guard key != nil else { return }
                followNewestContent(proxy: proxy)
            }
            .onChange(of: model.streamingText) { _, value in
                guard let value, !value.isEmpty else { return }
                followNewestContent(proxy: proxy)
            }
            // #132's two extra keep-the-newest-row triggers run through the
            // same tail guard and 120ms coalescing as the streaming path:
            // the composer growing and the send echo both scroll once.
            .onChange(of: composerDockHeight, initial: true) { _, _ in
                followNewestContent(proxy: proxy)
            }
            .onChange(of: sendScrollTick) { _, _ in
                // A send is an explicit "show me the new turn": re-arm the
                // tail even if a previous tap/drag had turned following off.
                followsTail = true
                hapticTurnActive = true
                PhoneHaptics.thinking()
                followNewestContent(proxy: proxy)
            }
            .onChange(of: model.runningTurnID) { _, running in
                if running == nil {
                    BotNextStepsMetrics.recordTurn(rows: model.displayRows)
                }
                if running != nil, hapticTurnActive {
                    // The send cue may have fired a moment earlier; the
                    // generator debounces it. If the send path missed, this
                    // turn-start observer is the reliable cue.
                    PhoneHaptics.thinking()
                } else if running == nil, hapticTurnActive {
                    hapticTurnActive = false
                    PhoneHaptics.completed()
                }
            }
            .onChange(of: model.pendingApprovalCount) { _, count in
                if count > 0 { PhoneHaptics.approval() }
            }
            // #132 settled cards: once a handled card collapses into its
            // one-line summary (or an older card is skipped by the next user
            // message) the content gets shorter. Wait for the 0.25s collapse
            // animation, then give the shorter transcript one more scroll
            // through the same coalesced tail path. The activity bubble lives
            // in its own fixed band outside the scroll content, so its
            // show/hide is deliberately not a scroll trigger.
            .onChange(of: model.settledRowIDs) { _, _ in
                followNewestContent(proxy: proxy,
                                    delay: reduceMotion ? 0 : 300_000_000)
            }
            .onChange(of: model.scrollRequestID) { _, rowID in
                guard let rowID else { return }
                followsTail = true
                withAnimation(.easeOut(duration: 0.16)) { proxy.scrollTo(rowID, anchor: .center) }
                model.scrollRequestID = nil
            }
            .onChange(of: model.hasMoreHistory) { _, hasMore in
                if !hasMore { historyAutoLoadScheduled = false }
            }
            .onChange(of: builtInBrowser.activeHandoff?.id) { _, id in
                guard id != nil else { return }
                followNewestContent(proxy: proxy)
            }
            .onAppear {
                builtInBrowser.isBotChatActive = botPageActive
            }
            .onChange(of: botPageActive) { _, active in
                builtInBrowser.isBotChatActive = active
            }
            .onDisappear {
                builtInBrowser.isBotChatActive = false
            }
        }
        // Same as DSH: a tap anywhere in the transcript, blank space
        // included, hands the keyboard back and wakes an idle fish.
        .contentShape(Rectangle())
        .simultaneousGesture(TapGesture().onEnded {
            model.noteInteraction()
            composerFocused = false
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),
                                            to: nil, from: nil, for: nil)
        })
        .accessibilityIdentifier("bot.chat.transcript")
        .onDisappear {
            transcriptScrollTask?.cancel()
            transcriptScrollTask = nil
        }
    }

    /// The default is an eager stack: exact row heights, no lazy estimate /
    /// placement feedback. `PDSH_BOT_TRANSCRIPT_STACK=lazy` keeps the old
    /// container for a same-build A/B sample.
    @ViewBuilder
    private func transcriptStack(proxy: ScrollViewProxy) -> some View {
        switch BotTranscriptStackMode.current {
        case .eager:
            VStack(spacing: 0) { transcriptContent(proxy: proxy) }
        case .lazy:
            LazyVStack(spacing: 0) { transcriptContent(proxy: proxy) }
        }
    }

    @ViewBuilder
    private func transcriptContent(proxy: ScrollViewProxy) -> some View {
        let window = transcriptWindow
        if window.hidden > 0 {
            historySentinel(proxy: proxy, expandWindow: true, anchor: window.rows.first?.id)
        } else if model.hasMoreHistory {
            // A passive top sentinel, not a button. It only pages when the
            // reader actually reaches the top; the eager VStack mounts it on
            // every launch, so visibility is the trigger, not `onAppear`.
            historySentinel(proxy: proxy, expandWindow: false,
                            anchor: model.visibleRows.first?.id)
        }
        if model.loadingInitialRows && model.displayRows.isEmpty && !hasVisibleLiveContent {
            // A cold-switched shell model is hydrating its durable rows: show a
            // lightweight placeholder instead of the empty-welcome state.
            VStack {
                ProgressView()
            }
            .frame(maxWidth: .infinity)
            .containerRelativeFrame(.vertical) { height, _ in
                max(0, height - HomeSpec.blockGap - 16)
            }
            .accessibilityIdentifier("bot.chat.loading")
        } else if isEmpty {
            // The old outer `GeometryReader` made the whole transcript subtree
            // depend on the keyboard/safe-area height just for this empty
            // state. `containerRelativeFrame` measures the container without
            // wrapping the scroll view in a geometry-invalidating layer.
            emptyState
                .containerRelativeFrame(.vertical) { height, _ in
                    max(0, height - HomeSpec.blockGap - 16)
                }
                .accessibilityIdentifier("bot.chat.empty")
        }
        // #126: the transcript only shows user messages, answers, cards and
        // agent-comm rows. Finished process rows and live tool rows are gone;
        // the activity bubble above the composer carries the running phase.
        //
        // The live turn's text sits between the rows that existed before it
        // and the rows it created after the text (a closing question/steps
        // card). Keeping the live view in its own block preserves the scroll
        // and identity behavior the dense-card fixtures pin.
        let sections = model.transcriptSections(from: window.rows)
        ForEach(sections.leading) { row in
            transcriptRow(row)
                .id(row.id)
        }
        if let live = model.live {
            BotLiveTurnView(live: live)
            Color.clear.frame(height: 1).id("bot-live-tail")
        }
        if let streaming = model.streamingText {
            BotStreamingRow(text: streaming)
                .id("bot-live-stream")
        }
        ForEach(sections.trailing) { row in
            transcriptRow(row)
                .id(row.id)
        }
        if let handoff = builtInBrowser.activeHandoff, !builtInBrowser.isPresented {
            BotContentWidth {
                BrowserHandoffChatCard(
                    handoff: handoff,
                    onOpenBrowser: { builtInBrowser.openBrowserUI() },
                    onComplete: { builtInBrowser.completeHandoff() },
                    onCancel: { builtInBrowser.cancelHandoff() }
                )
                .environment(\.botCardTheme, BotCardTheme(appearance: model.appearance))
                .tint(BotCardTheme(appearance: model.appearance).accent)
            }
            .padding(.horizontal, HomeSpec.contentInset)
            .padding(.vertical, HomeSpec.blockGap / 2)
            .id("browser-handoff-\(handoff.id)")
            .transition(.opacity)
        }
        ForEach(meetingStore.sessionTimelineMeetingIDs, id: \.self) { meetingID in
            let snap = meetingStore.timelineSnapshot(for: meetingID)
            let item = meetingStore.meetings.first(where: { $0.id == meetingID })
            if snap != nil || item != nil {
                BotContentWidth {
                    MeetingTimelineCardView(
                        meetingID: meetingID,
                        snapshot: snap,
                        item: item,
                        onOpenDetail: {
                            if let dir = meetingStore.directory(for: meetingID) {
                                timelineMeetingToOpen = dir
                            }
                        },
                        onRetry: {
                            if let dir = meetingStore.directory(for: meetingID) {
                                meetingStore.retryTranscriptionAndSummary(for: dir)
                            }
                        },
                        onDismiss: {
                            meetingStore.dismissTimelineCard(for: meetingID)
                        }
                    )
                    .environment(\.botCardTheme, BotCardTheme(appearance: model.appearance))
                    .tint(BotCardTheme(appearance: model.appearance).accent)
                }
                .padding(.horizontal, HomeSpec.contentInset)
                .padding(.vertical, HomeSpec.blockGap / 2)
                .id("meeting-timeline-\(meetingID)")
                .transition(.opacity)
            }
        }
        // The transcript's bottom gap sits *above* the probe. With the gap as
        // outer padding, `scrollTo(tail, .bottom)` stopped 16pt short of the
        // real end that `defaultScrollAnchor(.bottom)` had used, so every
        // relaunch dropped the rows 16pt a moment after they appeared.
        Color.clear.frame(height: 15)
        // One-point tail probe: its minY in the scroll container's coordinate
        // space tells the page whether the reader is still at the tail. It
        // writes a plain value in the preference callback, never view state.
        Color.clear
            .frame(height: 1)
            .id("bot-transcript-tail")
            .background {
                GeometryReader { tail in
                    Color.clear.preference(
                        key: BotTranscriptTailPreference.self,
                        value: tail.frame(in: .named("bot-transcript")).minY)
                }
            }
    }

    /// Eager mode is bounded: render the most recent loaded rows. Older loaded
    /// rows are still in the model, and the runtime paging (`hasMoreHistory`)
    /// is untouched; both stay reachable through the top affordance.
    private var transcriptWindow: (rows: [BotUIRow], hidden: Int) {
        BotTranscriptLayoutSupport.window(model.displayRows, limit: eagerRowLimit,
                                          eager: BotTranscriptStackMode.current == .eager)
    }

    /// Top sentinel. Scrolling it into view expands the rendered window or
    /// asks the runtime for one more history page; the user never has to tap
    /// a "load earlier" button. A batch stays bounded (40 rendered / 50
    /// runtime rows) so opening a long Bot session does not build the whole
    /// transcript.
    private func historySentinel(proxy: ScrollViewProxy, expandWindow: Bool,
                                 anchor: String?) -> some View {
        HStack(spacing: 6) {
            if model.loadingHistory || historyAutoLoadScheduled {
                ProgressView().controlSize(.mini)
            }
            Text(model.loadingHistory || historyAutoLoadScheduled
                 ? "正在加载更早消息"
                 : "上滑加载更早消息")
                .botCaptionFont()
                .foregroundStyle(HomeSpec.textTertiary)
        }
        .frame(maxWidth: .infinity, minHeight: 36)
        .accessibilityIdentifier("bot.history.loader")
        .onGeometryChange(for: CGFloat.self, of: { row in
            row.frame(in: .named("bot-transcript")).maxY
        }) { maxY in
            historyTopFrameChanged(maxY, proxy: proxy,
                                   expandWindow: expandWindow, anchor: anchor)
        }
    }

    /// Bring the newest *actionable* row (a pending approval or a question
    /// card) above the keyboard. In the ordered transcript a closing
    /// steps/question card sits below the answer, and an approval that
    /// prompted the explanation sits above it; in both cases a plain tail
    /// scroll can cover the card, so it wins over the tail. Only when there is
    /// no such card does the tail win.
    private func followNewestContent(proxy: ScrollViewProxy,
                                     delay: UInt64 = 120_000_000) {
        if let card = model.newestActionableCard {
            scheduleTranscriptScroll(proxy: proxy, to: AnyHashable(card.id),
                                     anchor: .bottom, delay: delay)
        } else {
            scheduleTranscriptScroll(proxy: proxy, to: AnyHashable("bot-transcript-tail"),
                                     anchor: .bottom, delay: delay)
        }
    }

    /// Coalesce live-height changes into at most one scroll per UI turn, and
    /// only while the reader is at the tail. The live key includes the buffer
    /// length, so without this every streamed character would start another
    /// placement pass; with the keyboard open that was enough to keep the
    /// transcript busy indefinitely. `delay` lets the settled-card collapse
    /// animation finish before the one post-collapse scroll.
    private func scheduleTranscriptScroll(proxy: ScrollViewProxy, to id: AnyHashable,
                                          anchor: UnitPoint,
                                          delay: UInt64 = 120_000_000) {
        guard followsTail, !preservingHistoryPosition, model.scrollRequestID == nil else { return }
        // A short transcript has nothing to scroll to: a bottom-anchored
        // scroll on it pushes the rows up under a blank band. This is the Bug
        // where sending the first message (or a short new turn) made the page
        // look empty. Wait until the content actually overflows.
        let hasRows = !model.displayRows.isEmpty || model.streamingText != nil || model.live != nil
        let overflows = BotTranscriptLayoutSupport.shouldScrollToTail(
            contentHeight: scrollMetrics.contentHeight,
            viewportHeight: scrollMetrics.viewportHeight,
            hasRows: hasRows)
        if !overflows {
            // A short transcript is already fully visible. It still counts as
            // the initial placement once the viewport has been measured, but
            // an empty page must keep the flag for the rows that arrive next.
            if hasRows, scrollMetrics.contentHeight > 0, scrollMetrics.viewportHeight > 0 {
                initialTailPlacementPending = false
                if initialTailPlacedAt == nil { initialTailPlacedAt = Date() }
            }
            return
        }
        // The newest trigger replaces the target, but it must not restart the
        // pending sleep. The run below reads this box on every pass, so a
        // continuous stream gets one scroll per settle window instead of a
        // sleep that is cancelled before it can fire.
        transcriptScrollRequest.target = id
        transcriptScrollRequest.anchor = anchor
        transcriptScrollRequest.generation &+= 1
        guard transcriptScrollTask == nil else { return }
        transcriptScrollTask = Task { @MainActor in
            defer { transcriptScrollTask = nil }
            var lastPass: BotTranscriptLayoutSupport.ScrollPass?
            var first = true
            while !Task.isCancelled {
                let wait = first ? delay : 180_000_000
                first = false
                if wait > 0 { try? await Task.sleep(nanoseconds: wait) }
                guard !Task.isCancelled, followsTail, !preservingHistoryPosition,
                      model.scrollRequestID == nil else { return }
                let target = transcriptScrollRequest.target
                let pass = BotTranscriptLayoutSupport.ScrollPass(
                    generation: transcriptScrollRequest.generation,
                    contentHeight: scrollMetrics.contentHeight,
                    target: String(describing: target))
                // A late Markdown/card height may need one correction, but a
                // pass with the same target and height must not animate the
                // same position again. The old unconditional second pass was
                // the launch slide/jitter.
                guard BotTranscriptLayoutSupport.shouldPerformScrollPass(
                    previous: lastPass, next: pass) else { return }
                lastPass = pass
                let initial = initialTailPlacementPending || isInitialTailSettling
                if initialTailPlacementPending {
                    initialTailPlacementPending = false
                    initialTailPlacedAt = Date()
                }
                if initial {
                    proxy.scrollTo(target, anchor: transcriptScrollRequest.anchor)
                } else {
                    withAnimation(.easeOut(duration: 0.18)) {
                        proxy.scrollTo(target, anchor: transcriptScrollRequest.anchor)
                    }
                }
            }
        }
    }

    /// The launch window in which corrections must not animate. A restored
    /// transcript can still settle a Markdown/card height in the first frames;
    /// animating those passes is what read as page jitter.
    private var isInitialTailSettling: Bool {
        guard let placedAt = initialTailPlacedAt else { return initialTailPlacementPending }
        return Date().timeIntervalSince(placedAt) < 0.6
    }

    /// Near means the tail probe sits at or just above the viewport bottom.
    /// The value is only applied on user-driven scroll transitions, so a
    /// keyboard/composer resize cannot turn following off.
    private func updateFollowsTail(userDriven: Bool) {
        guard let next = BotTranscriptLayoutSupport.updatedFollowsTail(
            current: followsTail,
            userDriven: userDriven,
            tailY: scrollMetrics.tailY,
            viewportHeight: scrollMetrics.viewportHeight
        ) else { return }
        if next != followsTail { followsTail = next }
    }

    private var isEmpty: Bool {
        !model.loadingInitialRows && model.displayRows.isEmpty && !hasVisibleLiveContent
    }

    private var hasVisibleLiveContent: Bool {
        if let streamingText = model.streamingText, BotAnswerBubbleContent.hasContent(streamingText) {
            return true
        }
        guard let live = model.live else { return false }
        if BotAnswerBubbleContent.hasContent(live.buffer) {
            return true
        }
        return live.segments.contains { segment in
            if case .text(let text) = segment {
                return BotAnswerBubbleContent.hasContent(text)
            }
            return false
        }
    }

    private var emptyState: some View {
        let hardwareSpec = HardwareAvatarSpec.forBot(botID: model.context.botID, botName: model.botName)
        let welcome = hardwareSpec.map { hardwareBotWelcome(for: $0.brand) }

        return VStack(spacing: 12) {
            if let hardwareSpec {
                HardwareAvatarView(spec: hardwareSpec, size: 76, circular: true)
            } else {
                BotFishView(state: model.fishState, size: showingOnboardingSetupBubble ? 80 : 96,
                            appearance: model.appearance,
                            crowned: isMainBot, allowsPoke: true, reaction: model.reaction)
            }
            Text(showingOnboardingSetupBubble
                 ? localizedBotName
                 : NativeText("嗨，我是 \(localizedBotName)", "Hi, I'm \(localizedBotName)"))
                .botFont(size: welcome != nil ? 18 : 15, lineHeight: welcome != nil ? 25 : 22, weight: .semibold, style: .body)
                .foregroundStyle(HomeSpec.textPrimary)

            if showingOnboardingSetupBubble {
                HStack(spacing: 0) {
                    BotOnboardingSetupBubble(
                        botName: localizedBotName,
                        isDeviceHub: model.context.botID == BotProfile.deviceHubPresetID,
                        onSignIn: { showingSetupSignIn = true },
                        onConfigureKey: { showingProviderSettings = true }
                    )
                    Spacer(minLength: 0)
                }
                .padding(.top, 6)
            } else {
                Text(
                    welcome?.description ?? (
                        model.context.botID == BotProfile.deviceHubPresetID
                            ? NativeText(
                                BotProfile.deviceHubDefaultDescription,
                                "Discover, pair, and manage your nearby smart hardware."
                            )
                            : NativeText(
                                "我可以处理任务、整理文件和查找资料。\n想让我帮你做什么？",
                                "I can handle tasks, organize files, and look things up.\nWhat can I help you with?"
                            )
                    )
                )
                    .botFont(size: 13.5, lineHeight: 20, style: .body)
                    .foregroundStyle(HomeSpec.textSecondary)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 296)

                if let prompts = welcome?.prompts, !prompts.isEmpty {
                    hardwarePromptGrid(prompts)
                        .padding(.top, 6)
                }
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.vertical, 24)
    }

    private var localizedBotName: String {
        model.botName
    }

    /// Shows the neutral onboarding setup bubble when a fresh/empty non-hardware
    /// Bot has neither a signed-in account nor a configured model API key.
    private var showingOnboardingSetupBubble: Bool {
        guard isEmpty, needsModelSetup, model.runningTurnID == nil else { return false }
        let hardwareSpec = HardwareAvatarSpec.forBot(botID: model.context.botID, botName: model.botName)
        return hardwareSpec == nil
    }

    private func refreshModelSetupReadiness(wakeIfReady: Bool) {
        #if canImport(UIKit) && !PDSH_PROBE_HOSTLESS_TESTS
        updateModelSetupReadiness(signedIn: TonoAccountSession.shared.hasSession, wakeIfReady: wakeIfReady)
        #endif
    }

    private func updateModelSetupReadiness(signedIn: Bool, wakeIfReady: Bool) {
        #if canImport(UIKit) && !PDSH_PROBE_HOSTLESS_TESTS
        let wasNeeded = needsModelSetup
        let nowNeeded = ModelProviderReadiness.needsSetup(signedIn: signedIn)
        needsModelSetup = nowNeeded
        if wakeIfReady && !nowNeeded && (wasNeeded || (isEmpty && model.runningTurnID == nil)) {
            let botID = model.context.botID
            Task { await ChatModel.shared.botRuntime?.wakePendingOnboardingsIfReady(preferredBotID: botID) }
        }
        #endif
    }

    private func hardwarePromptGrid(_ prompts: [String]) -> some View {
        let rows: [[String]] = stride(from: 0, to: prompts.count, by: 2).map { start in
            Array(prompts[start..<min(start + 2, prompts.count)])
        }
        return VStack(spacing: 8) {
            ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                HStack(spacing: 8) {
                    ForEach(row, id: \.self) { prompt in
                        hardwarePromptChip(prompt)
                    }
                }
            }
        }
    }

    private func hardwarePromptChip(_ prompt: String) -> some View {
        Button {
            sendScrollTick &+= 1
            model.send(text: prompt)
        } label: {
            Text(prompt)
                .font(.system(size: 13, weight: .regular))
                .foregroundStyle(HomeSpec.textPrimary)
                .lineLimit(1)
                .padding(.horizontal, 13)
                .padding(.vertical, 8)
                .background(HomeSpec.surface, in: Capsule())
                .overlay(Capsule().stroke(HomeSpec.borderList, lineWidth: 0.75))
        }
        .buttonStyle(.plain)
    }

    private func hardwareBotWelcome(for brand: HardwareAvatarBrand) -> (description: String, prompts: [String]) {
        switch brand {
        case .espressif:
            return (
                description: NativeText(
                    "已连上你的 Metalio 墨水屏。直接告诉我你想做的墨水屏应用，我来写 C 代码、离线编译成 ELF 并无线安装到设备。",
                    "Connected to your Metalio E-Ink 4 Plus. Tell me what e-ink app you'd like — I'll write C, compile an ESP32 ELF offline, and install it wirelessly."
                ),
                prompts: [
                    NativeText("看看墨水屏里装了哪些应用", "List installed Metalio apps"),
                    NativeText("帮我写个墨水屏番茄钟应用", "Build a Pomodoro e-ink app"),
                    NativeText("做一个墨水屏电子木鱼", "Make a wooden fish counter app"),
                    NativeText("查看墨水屏剩余存储", "Check Metalio storage"),
                ]
            )
        case .xiaozhiLink:
            return (
                description: NativeText(
                    "已连上你的小智Link 硬件。你可以直接语音唤醒我，或在对话里控制灯效、查看板子状态与联动手机。",
                    "Connected to your XiaoZhi Link. Wake me by voice or ask me to control lighting, inspect status, and assist on your phone."
                ),
                prompts: [
                    NativeText("打开呼吸灯效", "Turn on breathing LED"),
                    NativeText("查一下当前连接状态", "Check connection status"),
                    NativeText("看看板子支持哪些工具", "List board tools"),
                    NativeText("测试一次语音播报", "Run a voice prompt test"),
                ]
            )
        case .androidTV:
            return (
                description: NativeText(
                    "已连上你的 Android 电视。可以直接让我打开应用、调整音量，或用体感遥控操作电视。",
                    "Connected to your Android TV. Ask me to open apps, change volume, or drive it with motion remote."
                ),
                prompts: [
                    NativeText("打开 Netflix", "Open Netflix"),
                    NativeText("把音量调大一点", "Turn the volume up"),
                    NativeText("看看电视上装了哪些应用", "List installed TV apps"),
                    NativeText("打开体感遥控", "Open motion remote"),
                ]
            )
        default:
            return (
                description: NativeText(
                    "我是你的专属硬件助手，可以直接帮你查看设备状态、控制外设并联动手机任务。",
                    "I'm your dedicated hardware assistant. Ask me to check status, control your device, or run tasks on your phone."
                ),
                prompts: [
                    NativeText("查看当前设备状态", "Check device status"),
                    NativeText("重新连接一次", "Reconnect the device"),
                    NativeText("这台设备能做什么", "What can this device do"),
                    NativeText("帮我管理已绑定设备", "Manage bound devices"),
                ]
            )
        }
    }

    private var resolvedCardActions: BotCardActions {
        var actions = cardActions
        actions.openDocument = externalDocumentAction ?? { row in documentRow = row }
        // An injected handler owns a path only when it also declares the
        // capability. Otherwise the host's native preview is the fallback, and
        // a path it cannot resolve stays unrepresented instead of becoming a
        // dead button.
        let externalCanOpen = cardActions.canOpenPath
        let externalOpenPath = cardActions.openPath
        actions.canOpenPath = { path in
            externalCanOpen(path) || BotCardFileAccess.canOpen(path)
        }
        actions.openPath = { path in
            if externalCanOpen(path) {
                externalOpenPath(path)
            } else if BotCardFileAccess.canOpen(path) {
                previewTarget = .workspaceFile(path)
            }
        }
        return resolvedDeviceConnectActions(actions)
    }

    private var composerDock: some View {
        BotComposerDock(model: model,
                        focus: $composerFocused,
                        initialComposerFocus: initialComposerFocus,
                        initialComposerText: initialComposerText,
                        initialAttachments: initialAttachments,
                        initialAttachmentNotice: initialAttachmentNotice,
                        onSend: { sendScrollTick &+= 1 })
    }

    private var liveScrollKey: String? {
        model.live.map { live in
            "\(live.segments.count):\(live.buffer.count):\(live.ended)"
        }
    }

    private func transcriptRow(_ row: BotUIRow) -> some View {
        BotTranscriptRow(row: row, model: model, actions: resolvedCardActions,
                         sourceRow: $sourceRow, onSelectBot: onSelectBot,
                         peerAppearance: peerAppearance,
                         peerIsMainBot: peerIsMainBot,
                         peerReaction: peerReaction,
                         renderProbe: transcriptProbe)
    }

    /// One auto-page per top arrival. The small defer lets the viewport
    /// report its first height; the load itself runs outside layout. After a
    /// page/window step the old anchor is put back at the top, which moves the
    /// sentinel above the viewport and prevents a same-frame loop.
    private func historyTopFrameChanged(_ maxY: CGFloat, proxy: ScrollViewProxy,
                                        expandWindow: Bool, anchor: String?) {
        // Do not page older rows while the restored transcript is still
        // placing itself at the tail: the sentinel is visible for a frame and
        // its re-anchor would fight the initial jump.
        guard !initialTailPlacementPending,
              model.hasMoreHistory || expandWindow,
              !historyAutoLoadScheduled, !model.loadingHistory,
              maxY.isFinite, maxY >= -1,
              maxY <= scrollMetrics.viewportHeight + 1 else { return }
        historyAutoLoadScheduled = true
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 50_000_000)
            guard historyAutoLoadScheduled else { return }
            guard !model.loadingHistory else {
                historyAutoLoadScheduled = false
                return
            }
            if expandWindow {
                eagerRowLimit += 40
                if let anchor { proxy.scrollTo(anchor, anchor: .top) }
            } else {
                await model.loadHistory()
                // Let the prepended rows mount before re-anchoring the old
                // first row; otherwise the lazy placement can jump.
                try? await Task.sleep(nanoseconds: 30_000_000)
                if let anchor { proxy.scrollTo(anchor, anchor: .top) }
            }
            try? await Task.sleep(nanoseconds: 120_000_000)
            historyAutoLoadScheduled = false
        }
    }

}

/// The composer owns the draft, the focus and the attachment tray. Keeping
/// those in their own view is what stops a keystroke (and the field growing
/// from one to five lines) from re-evaluating the whole transcript subtree:
/// the field changes at typing speed, and the dense card rows are exactly the
/// work the page must not repeat per character.
private struct BotComposerDock: View {
    @ObservedObject var model: BotChatModel
    var focus: FocusState<Bool>.Binding
    let initialComposerFocus: Bool
    /// Main's #126 scroll contract: after a send, let the local echo and the
    /// activity bubble lay out, then scroll the transcript once.
    var onSend: () -> Void = {}

    @State private var draft: String
    /// Bumped on every send so the composer's `TextField` is rebuilt after the
    /// draft is cleared. A live Chinese IME keeps a `markedTextRange` in the
    /// underlying UITextView; clearing `$draft` while it is focused either gets
    /// ignored or is re-populated by the pending IME commit callback, leaving
    /// the sent text stuck in the composer.
    @State private var composerResetID = 0
    @State private var pendingAttachments: [BotDraftAttachment]
    @State private var attachmentNotice: String?
    @State private var photoItems: [PhotosPickerItem] = []
    @State private var showPhotos = false
    @State private var showFiles = false
    @State private var showingSignIn = false
    /// A send was held for sign-in; the sheet's dismissal retries it once.
    @State private var sendAfterSignIn = false

    init(model: BotChatModel, focus: FocusState<Bool>.Binding,
         initialComposerFocus: Bool, initialComposerText: String,
         initialAttachments: [BotDraftAttachment], initialAttachmentNotice: String?,
         onSend: @escaping () -> Void = {}) {
        self.model = model
        self.focus = focus
        self.initialComposerFocus = initialComposerFocus
        self.onSend = onSend
        _draft = State(initialValue: initialComposerText)
        _pendingAttachments = State(initialValue: initialAttachments)
        _attachmentNotice = State(initialValue: initialAttachmentNotice)
    }

    private var isExpanded: Bool {
        focus.wrappedValue || !draft.isEmpty || !pendingAttachments.isEmpty
    }

    private var attachMenu: some View {
        Menu {
            Button {
                model.noteInteraction()
                showPhotos = true
            } label: {
                Label("照片", systemImage: "photo.on.rectangle")
            }
            Button {
                model.noteInteraction()
                showFiles = true
            } label: {
                Label("文件", systemImage: "folder")
            }
        } label: {
            Image(systemName: "plus")
                .font(.system(size: 20, weight: .regular))
                .foregroundStyle(HomeSpec.textPrimary)
                .frame(width: 36, height: 36)
                .contentShape(Circle())
                .contentShape(.contextMenuPreview, Circle())
        }
        .buttonStyle(.plain)
        .hoverEffectDisabled()
        .accessibilityLabel("添加附件")
        .accessibilityIdentifier("bot.composer.attach")
    }

    var body: some View {
        let cornerRadius: CGFloat = isExpanded ? HomeSpec.composerOpenRadius : 26
        VStack(spacing: 8) {
            // Failures are reported once, in the activity bubble above this
            // dock; the composer carries no notice of its own.
            attachmentTray
            // Kimi-style expandable composer: compact single-row pill while
            // unfocused and empty; smoothly expands to a two-row rounded card
            // on focus / input / attachments (full-width text row on top,
            // transparent '+' + circular send/stop on the bottom right).
            VStack(spacing: 0) {
                HStack(alignment: .center, spacing: 8) {
                    if !isExpanded {
                        attachMenu
                    }
                    // bot-chat.md 输入区: the placeholder stays on one line with a tail
                    // ellipsis. A vertical-axis TextField wraps its own placeholder, so it
                    // is drawn as an overlay; the full text stays the field's label.
                    TextField("", text: $draft, axis: .vertical)
                        .font(.system(size: HomeSpec.bodySize))
                        .textFieldStyle(.plain)
                        .lineLimit(1...5)
                        .focused(focus)
                        .id(composerResetID)
                        .overlay(alignment: .leading) {
                            if draft.isEmpty {
                                Text("向 \(model.botName) 提问")
                                    .font(.system(size: HomeSpec.bodySize))
                                    .foregroundStyle(HomeSpec.inputPlaceholder)
                                    .lineLimit(1)
                                    .truncationMode(.tail)
                                    .allowsHitTesting(false)
                                    .accessibilityHidden(true)
                            }
                        }
                        .accessibilityLabel(Text("向 \(model.botName) 提问"))
                        .padding(.vertical, isExpanded ? 12 : 14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .accessibilityIdentifier("bot.composer.input")
                    if !isExpanded {
                        composerActionButton
                    }
                }
                .padding(.leading, isExpanded ? 16 : 8)
                .padding(.trailing, isExpanded ? 16 : 8)
                .padding(.top, isExpanded ? 2 : 0)

                if isExpanded {
                    HStack(spacing: 8) {
                        attachMenu
                        Spacer(minLength: 0)
                        composerActionButton
                    }
                    .padding(.horizontal, 10)
                    .padding(.bottom, 10)
                    .transition(.opacity)
                }
            }
            .frame(minHeight: isExpanded ? HomeSpec.composerOpenMinHeight : 52)
            .background(HomeSpec.surface,
                        in: RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
            .homeComposerShadow()
            .animation(.spring(response: 0.28, dampingFraction: 0.86), value: isExpanded)
            .simultaneousGesture(TapGesture().onEnded { model.noteInteraction() })
        }
        .padding(.horizontal, HomeSpec.chromeInset)
        .padding(.top, 8)
        .padding(.bottom, 8)
        .background(GeometryReader { proxy in
            Color.clear.preference(key: BotComposerDockHeightKey.self,
                                   value: proxy.size.height)
        })
        .accessibilityElement(children: .contain)
        .onChange(of: draft) { _, _ in model.noteInteraction() }
        .task {
            // Fixture-only keyboard precondition. The capture interaction test
            // taps the field itself; this hook exists so the keyboard-open
            // layout can be sampled from a plain simctl launch as well.
            guard initialComposerFocus else { return }
            try? await Task.sleep(for: .milliseconds(350))
            focus.wrappedValue = true
        }
        .photosPicker(isPresented: $showPhotos, selection: $photoItems,
                      maxSelectionCount: BotAttachmentPolicy.maxCount, matching: .images)
        .onChange(of: photoItems) { _, items in
            guard !items.isEmpty else { return }
            Task { await loadPhotos(items) }
        }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: [.data],
                      allowsMultipleSelection: true) { result in
            importPickedFiles(result)
        }
        // spec/ui/v1/pages/bot-chat.md 「需要登录」: a held send opens the Tono account page; when
        // the sheet closes signed in, the kept draft goes out without a second tap.
        .sheet(isPresented: $showingSignIn, onDismiss: {
            guard sendAfterSignIn else { return }
            sendAfterSignIn = false
            // Only a sign-in sends the kept draft: a newly chosen service of the user's own runs
            // once the engine restarts, so the draft waits in the composer for that.
            if BotSignInRequirement.sendsHeldDraft { send() }
        }) { TonoSignInSheet() }
    }

    /// Chips for the files waiting to be sent, plus the one-line refusal for a
    /// file that was too large, over the count limit, or unreadable.
    @ViewBuilder
    private var attachmentTray: some View {
        if !pendingAttachments.isEmpty || attachmentNotice != nil {
            VStack(alignment: .leading, spacing: 6) {
                if !pendingAttachments.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(pendingAttachments) { item in
                                attachmentChip(item, index: pendingAttachments.firstIndex(of: item) ?? 0)
                            }
                        }
                        .padding(.horizontal, 2)
                        .padding(.vertical, 1)
                    }
                    .frame(height: 46)
                }
                if let attachmentNotice {
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Image(systemName: "exclamationmark.circle")
                            .font(.system(size: 12))
                        Text(attachmentNotice)
                            .font(.system(size: 12))
                            .lineLimit(2)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Button { self.attachmentNotice = nil } label: {
                            Image(systemName: "xmark")
                                .font(.system(size: 10, weight: .semibold))
                                .frame(width: 28, height: 28)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("关闭附件提示")
                    }
                    .foregroundStyle(BotUIPalette.danger)
                    .padding(.horizontal, 4)
                    .accessibilityIdentifier("bot.composer.attachment.notice")
                }
            }
        }
    }

    private func attachmentChip(_ item: BotDraftAttachment, index: Int) -> some View {
        HStack(spacing: 6) {
            Image(systemName: item.attachment.iconName)
                .font(.system(size: 13))
                .foregroundStyle(HomeSpec.textSecondary)
                .frame(width: 18)
            VStack(alignment: .leading, spacing: 0) {
                Text(item.attachment.name)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Text("\(item.attachment.sizeLabel) · \(item.attachment.kindLabel)")
                    .font(.system(size: 11))
                    .foregroundStyle(HomeSpec.textTertiary)
            }
            .frame(maxWidth: 150, alignment: .leading)
            Button {
                pendingAttachments.removeAll { $0.id == item.id }
                model.noteInteraction()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .frame(width: 28, height: 28)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("移除附件 \(item.attachment.name)")
        }
        .padding(.leading, 10)
        .padding(.trailing, 2)
        .frame(height: 44)
        .background(HomeSpec.surface, in: Capsule())
        .overlay(Capsule().strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("bot.composer.attachment.\(index)")
    }

    private func importPickedFiles(_ result: Result<[URL], Error>) {
        switch result {
        case .failure(let error):
            attachmentNotice = "无法读取所选文件：\(error.localizedDescription)"
        case .success(let urls):
            var refusals: [String] = []
            for url in urls {
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                let directory = FileManager.default.temporaryDirectory
                    .appendingPathComponent("phone-dsh-bot-attachments", isDirectory: true)
                try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                let destination = directory.appendingPathComponent(
                    "\(UUID().uuidString.prefix(8))-\(url.lastPathComponent)")
                do {
                    try FileManager.default.copyItem(at: url, to: destination)
                } catch {
                    refusals.append("附件「\(url.lastPathComponent)」未附加：\(error.localizedDescription)")
                    continue
                }
                if let refusal = addDraftAttachment(url: destination, displayName: url.lastPathComponent) {
                    refusals.append(refusal)
                }
            }
            attachmentNotice = refusals.isEmpty ? nil : refusals.joined(separator: "\n")
        }
    }

    private func loadPhotos(_ items: [PhotosPickerItem]) async {
        var refusals: [String] = []
        let stamp = Int(Date().timeIntervalSince1970)
        for (offset, item) in items.enumerated() {
            guard let data = try? await item.loadTransferable(type: Data.self) else {
                refusals.append("附件「照片 \(offset + 1)」未附加：无法读取所选照片。")
                continue
            }
            let type = item.supportedContentTypes.first
            let ext = type?.preferredFilenameExtension ?? "jpg"
            let name = "photo-\(stamp)-\(offset + 1).\(ext)"
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(name)
            do {
                try data.write(to: url)
            } catch {
                refusals.append("附件「\(name)」未附加：\(error.localizedDescription)")
                continue
            }
            if let refusal = addDraftAttachment(url: url, displayName: name,
                                                fallbackMIMEType: type?.preferredMIMEType) {
                refusals.append(refusal)
            }
        }
        attachmentNotice = refusals.isEmpty ? nil : refusals.joined(separator: "\n")
        photoItems = []
    }

    /// Returns a refusal message instead of appending when the count or size
    /// limit is exceeded; the message is shown immediately and the item is not
    /// added, matching the DSH Bot composer.
    private func addDraftAttachment(url: URL, displayName: String,
                                    fallbackMIMEType: String? = nil) -> String? {
        guard pendingAttachments.count < BotAttachmentPolicy.maxCount else {
            return "附件「\(displayName)」未附加：每条消息最多 \(BotAttachmentPolicy.maxCount) 个附件。"
        }
        guard let attachment = BotUIAttachment.local(url: url, fallbackMIMEType: fallbackMIMEType) else {
            return "附件「\(displayName)」未附加：文件为空或无法读取。"
        }
        guard attachment.size <= BotAttachmentPolicy.maxBytes else {
            return "附件「\(displayName)」未附加：文件超过 25 MiB（\(attachment.sizeLabel)）。"
        }
        var named = attachment
        named.name = displayName
        pendingAttachments.append(BotDraftAttachment(url: url, attachment: named))
        model.noteInteraction()
        return nil
    }

    /// Exactly one round button with three states: send (idle, disabled when
    /// empty), stop (running with an empty draft), send-and-steer (running
    /// with text). The send id is stable so the capture tests can drive it.
    @ViewBuilder
    private var composerActionButton: some View {
        if model.runningTurnID != nil && !canSend {
            Button { model.stop() } label: {
                BotComposerGlyph(systemImage: "stop.fill")
            }
            .buttonStyle(.plain)
            .accessibilityLabel("停止当前回合")
            .accessibilityIdentifier("bot.composer.stop")
        } else {
            Button(action: send) {
                BotComposerGlyph(systemImage: "arrow.up", enabled: canSend)
            }
            .buttonStyle(.plain)
            .disabled(!canSend)
            .accessibilityLabel(model.runningTurnID != nil ? "发送并 steering" : "发送消息")
            .accessibilityIdentifier("bot.composer.send")
        }
    }

    private var canSend: Bool {
        !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !pendingAttachments.isEmpty
    }

    private func send() {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let files = pendingAttachments.map(\.url)
        guard !text.isEmpty || !files.isEmpty else { return }
        // A cloud model service without a Tono session or stored key cannot answer: ask for the
        // sign-in instead of admitting a turn that can only fail. The draft and files stay.
        if BotSignInRequirement.current().holdsSend {
            focus.wrappedValue = false
            sendAfterSignIn = true
            showingSignIn = true
            return
        }
        // Keep the user's draft and attachments intact when no model provider
        // is configured yet (or its API key is missing/unreadable) so they can
        // send right after configuring one.
        guard model.ensureModelProviderReadyForSend() else { return }
        // Dismiss the keyboard and end any active IME composition (e.g. a
        // Pinyin `markedTextRange`) before clearing the draft; otherwise the
        // UITextView can ignore the empty-string write while focused, or commit
        // buffered text back into `$draft` on resign. Bumping `composerResetID`
        // discards the old field so no deferred IME callback can repopulate it.
        focus.wrappedValue = false
        _ = UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),
                                           to: nil, from: nil, for: nil)
        draft = ""
        pendingAttachments = []
        attachmentNotice = nil
        composerResetID &+= 1
        // Fire on the gesture itself: waiting for the runtime's accepted-send
        // callback made this cue depend on a round trip (and feel like it was
        // missing), while approval haptics already proved the generator works.
        PhoneHaptics.thinking()
        DebugTelemetry.action("bot_chat", "send", fields: [
            "chars": text.count,
            "files": files.count,
            "preview": DebugTelemetry.text(text, maxChars: 80),
        ])
        model.send(text: text, files: files)
        onSend()
    }
}

/// HomeSpec prompt banner shown directly above the composer when the user tries
/// to send a Bot message without a configured/usable model provider, matching
/// DSH's 「还差一步：配好模型服务」 setup entry.
private struct BotModelProviderPromptBanner: View {
    let prompt: BotModelProviderPrompt
    let onConfigure: () -> Void
    let onDismiss: () -> Void

    var body: some View {
        HStack(alignment: .center, spacing: 10) {
            Image(systemName: "cpu")
                .font(.system(size: 18, weight: .semibold))
                .foregroundStyle(.orange)
            VStack(alignment: .leading, spacing: 2) {
                Text(prompt.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(prompt.detail)
                    .font(.caption)
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 4)
            Button(action: onConfigure) {
                Text(prompt.actionTitle)
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 14)
                    .padding(.vertical, 7)
                    .background(HomeSpec.textPrimary, in: Capsule())
                    .foregroundStyle(HomeSpec.page)
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityIdentifier("bot.provider.configure")
            Button(action: onDismiss) {
                Image(systemName: "xmark")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .frame(width: 28, height: 28)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .hoverEffectDisabled()
            .accessibilityLabel("关闭提示")
            .accessibilityIdentifier("bot.provider.dismiss")
        }
        .padding(.leading, 14)
        .padding(.trailing, 8)
        .padding(.vertical, 10)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 0.5)
        )
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.top, 6)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("bot.provider.prompt")
    }
}

/// The composer dock's rendered height (notices and attachments included), so the
/// transcript can scroll when it grows or shrinks. Measured with
/// GeometryReader + PreferenceKey to stay on iOS 17.
private struct BotComposerDockHeightKey: PreferenceKey {
    static let defaultValue: CGFloat = 0

    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

/// Single-line capsule: the text field and the 36pt button share a center, so
/// the first text baseline and the button center line up. Once the field grows
/// past the 52pt capsule the button sticks to the bottom 8pt instead.
private struct BotComposerLayout: Layout {
    typealias Cache = Void

    private let inset: CGFloat = 8
    private let attachButton: CGFloat = 36
    private let gap: CGFloat = 4

    func makeCache(subviews: Subviews) -> Void {}

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        guard subviews.count == 3 else { return .zero }
        let width = proposal.width ?? 0
        let inputWidth = max(0, width - inset - attachButton - gap - gap
                             - HomeSpec.sendButton - inset)
        let input = subviews[1].sizeThatFits(ProposedViewSize(width: inputWidth, height: nil))
        return CGSize(width: width, height: max(52, input.height))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize,
                       subviews: Subviews, cache: inout Void) {
        guard subviews.count == 3 else { return }
        let inputWidth = max(0, bounds.width - inset - attachButton - gap - gap
                             - HomeSpec.sendButton - inset)
        let input = subviews[1].sizeThatFits(ProposedViewSize(width: inputWidth, height: nil))
        let singleLine = input.height <= 52
        let controlY = singleLine
            ? bounds.minY + (bounds.height - attachButton) / 2
            : bounds.maxY - attachButton - inset
        let inputY = bounds.minY + max(0, (bounds.height - input.height) / 2)
        subviews[0].place(
            at: CGPoint(x: bounds.minX + inset, y: controlY),
            proposal: ProposedViewSize(width: attachButton, height: attachButton))
        subviews[1].place(
            at: CGPoint(x: bounds.minX + inset + attachButton + gap, y: inputY),
            proposal: ProposedViewSize(width: inputWidth, height: input.height))
        subviews[2].place(
            at: CGPoint(x: bounds.maxX - inset - HomeSpec.sendButton, y: controlY),
            proposal: ProposedViewSize(width: HomeSpec.sendButton, height: HomeSpec.sendButton))
    }
}

/// One picked file waiting for the send button. `attachment` is the metadata
/// the transcript card and the import action use; `url` is the readable local
/// copy handed to `BotAttachmentImporting`.
struct BotDraftAttachment: Identifiable, Equatable {
    let id: UUID
    let url: URL
    var attachment: BotUIAttachment

    init(id: UUID = UUID(), url: URL, attachment: BotUIAttachment) {
        self.id = id
        self.url = url
        self.attachment = attachment
    }

    static func fixture(name: String, size: Int64, mimeType: String, kind: String) -> BotDraftAttachment {
        BotDraftAttachment(
            url: URL(fileURLWithPath: "/tmp/phone-dsh-fixture/\(name)"),
            attachment: BotUIAttachment(name: name, size: size, mimeType: mimeType, kind: kind))
    }
}

private struct BotTranscriptRow: View {
    let row: BotUIRow
    @ObservedObject var model: BotChatModel
    let actions: BotCardActions
    @Binding var sourceRow: BotUIRow?
    let onSelectBot: (String) -> Void
    let peerAppearance: (String) -> BotFishAppearance?
    let peerIsMainBot: (String) -> Bool
    let peerReaction: (String) -> BotFishReaction?
    let renderProbe: BotTranscriptRenderProbe?

    var body: some View {
        let _ = renderProbe?.note(row.id)
        Group {
            if row.role == "user", XiaozhiTeamBridge.isFromXiaozhi(nonce: row.chatActionNonce) {
                // The user's own message, said to 小智 instead of typed.
                BotTextRow(row: row, sentFrom: XiaozhiTeamBridge.agentName)
            } else if let sender = BotAgentCommRendering.incomingSender(for: row) {
                // What another agent (a teammate, or 小智 for the user) sent
                // this Bot: the message itself, signed in the corner.
                BotTextRow(row: row, sentFrom: sender)
            } else if let comm = BotAgentCommRendering.presentation(for: row) {
                BotAgentCommRow(presentation: comm,
                                appearance: comm.peerID.flatMap(peerAppearance),
                                crowned: comm.peerID.map(peerIsMainBot) ?? false,
                                reaction: comm.peerID.flatMap(peerReaction),
                                onSelectBot: onSelectBot)
                    .padding(.horizontal, HomeSpec.contentInset)
                    .padding(.vertical, HomeSpec.blockGap / 2)
            } else if row.body.type == "text" {
                BotTextRow(row: row,
                           queued: model.actionStates["chat:\(row.id)"] == .queued)
            } else if let card = BotUICardContent.parse(row: row) {
                BotCardView(row: row, card: card, model: model, actions: actions)
                    .padding(.horizontal, HomeSpec.contentInset)
                    .padding(.vertical, HomeSpec.blockGap / 2)
            }
        }
        .contextMenu {
            Button("复制") { UIPasteboard.general.string = BotUIRendering.copyText(row) }
            Button("查看来源") { sourceRow = row }
        }
    }
}

/// The minimal agent-comm line. Outbound/reply/inbound rows from
/// `agent.comm` collapse into one readable sentence plus a small peer avatar;
/// tapping the peer switches to that Bot. Full visuals are the sidebar wave.
private struct BotAgentCommRow: View {
    let presentation: BotAgentCommPresentation
    let appearance: BotFishAppearance?
    let crowned: Bool
    let reaction: BotFishReaction?
    let onSelectBot: (String) -> Void

    private var icon: String {
        switch presentation.tone {
        case .outbound: return "arrow.up.right"
        case .inbound: return "arrow.down.left"
        case .incoming: return "tray.and.arrow.down"
        case .reply: return "arrowshape.turn.up.left"
        case .failed: return "exclamationmark.triangle"
        }
    }

    private var tint: Color {
        presentation.tone == .failed ? BotUIPalette.danger : HomeSpec.textSecondary
    }

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            if let appearance {
                BotFishView(state: .idle, size: 28, appearance: appearance,
                            crowned: crowned, still: true, reaction: reaction)
            } else {
                Image(systemName: "person.2")
                    .font(.system(size: 12))
                    .foregroundStyle(tint)
                    .frame(width: 28, height: 28)
                    .background(HomeSpec.userBubble, in: Circle())
            }
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 5) {
                    Image(systemName: icon)
                        .font(.system(size: 11, weight: .medium))
                    Text(presentation.text)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                }
                if let detail = presentation.detail {
                    Text(detail)
                        .font(.system(size: 13))
                        .foregroundStyle(tint)
                        .lineLimit(2)
                }
            }
            Spacer(minLength: 0)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .onTapGesture {
            if let id = presentation.peerID { onSelectBot(id) }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel([presentation.text, presentation.detail ?? ""].joined(separator: "，"))
        .accessibilityIdentifier("bot.agent-comm.row")
    }
}

private struct BotTextRow: View {
    let row: BotUIRow
    /// The durable pending-action row exists but the Bot unit/engine is not up
    /// yet; the local echo stays visible with this label until unit-start
    /// replay turns it into the durable user row.
    var queued: Bool = false
    /// Set for a message another agent sent: shown as "来自 <name>" in the
    /// bubble's lower-right corner.
    var sentFrom: String? = nil
    private var isUser: Bool { row.role == "user" || sentFrom != nil }
    private var text: String { row.body["text"]?.string ?? "" }
    private var attachments: [BotUIAttachment] {
        isUser ? BotUIAttachment.parseList(row.body["attachments"]) : []
    }

    /// DSH message rows: the user's words in the gray bubble (80% width,
    /// top-trailing corner square), the Bot's answer as the DSH markdown body;
    /// rows sit 20pt apart. Attached files are cards under the user's words,
    /// inside the same bubble and column.
    var body: some View {
        Group {
            if isUser {
                VStack(alignment: .trailing, spacing: 4) {
                BotAdaptiveBubbleLayout(ratio: 0.8, trailing: true) {
                    VStack(alignment: .leading, spacing: 8) {
                        if !text.isEmpty {
                            Text(text)
                                .font(NativeChatTheme.bodyFont())
                                .lineSpacing(NativeChatTheme.bodyLineSpacing)
                                .foregroundStyle(HomeSpec.textPrimary)
                                .textSelection(.enabled)
                        }
                        ForEach(attachments) { attachment in
                            BotUserAttachmentCard(attachment: attachment)
                        }
                        if queued {
                            HStack(spacing: 4) {
                                Image(systemName: "clock")
                                Text("待发送，引擎就绪后自动发出")
                            }
                            .font(.system(size: 11))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .accessibilityElement(children: .combine)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                    .background(HomeSpec.userBubble, in: HomeSpec.bubbleShape)
                }
                    // Who sent it, under the bubble's lower-right corner.
                    if let sentFrom {
                        Text(String(format: NativeText("来自 %@", "From %@"), sentFrom))
                            .font(.system(size: 11))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .lineLimit(1)
                            .frame(maxWidth: .infinity, alignment: .trailing)
                            .accessibilityIdentifier("bot.message.sentFrom")
                    }
                }
            } else {
                BotAnswerBubbleContent(text: text, streaming: false)
            }
        }
        .padding(.horizontal, HomeSpec.contentInset)
        .padding(.vertical, HomeSpec.blockGap / 2)
    }
}

/// The user row's attached-file card: name, size and kind, matching the DSH
/// Bot transcript attachment row without adding a second card style.
private struct BotUserAttachmentCard: View {
    let attachment: BotUIAttachment

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: attachment.iconName)
                .font(.system(size: 15))
                .foregroundStyle(HomeSpec.textPrimary)
                .frame(width: 32, height: 32)
                .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 8))
            VStack(alignment: .leading, spacing: 1) {
                Text(attachment.name)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Text("\(attachment.sizeLabel) · \(attachment.kindLabel)")
                    .font(.system(size: 11))
                    .foregroundStyle(HomeSpec.textSecondary)
            }
            Spacer(minLength: 0)
        }
        .padding(8)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 10))
        .overlay(RoundedRectangle(cornerRadius: 10)
            .strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(attachment.name)，\(attachment.sizeLabel)，\(attachment.kindLabel)")
        .accessibilityIdentifier("bot.message.attachment")
    }
}

/// The Bot's own words: the DSH markdown body inside a white bubble on the
/// leading side (top-leading corner square, hairline edge), capped at the same
/// 86% content width every Bot card uses.
private struct BotAnswerBubbleContent: View {
    let text: String
    let streaming: Bool

    /// An empty or whitespace-only chunk (the first delta is often just a
    /// newline) must not flash an empty bubble under the transcript.
    static func hasContent(_ text: String) -> Bool {
        !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        BotContentWidth {
            NativeMarkdownBody(markdown: text, streaming: streaming, onOpenFile: { _ in })
                .font(NativeChatTheme.bodyFont())
                .lineSpacing(NativeChatTheme.bodyLineSpacing)
                .foregroundStyle(HomeSpec.textPrimary)
                .textSelection(.enabled)
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                .background(HomeSpec.surface, in: HomeSpec.botBubbleShape)
                .overlay(HomeSpec.botBubbleShape.strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
        }
    }
}

/// The running turn in arrival order: committed text bubbles, then the text
/// still streaming. Tool calls are not rendered in the Bot transcript; they
/// exist only as the activity bubble's category/phrase.
private struct BotLiveTurnView: View {
    let live: BotLiveTurn

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ForEach(Array(live.segments.enumerated()), id: \.offset) { _, segment in
                if case .text(let text) = segment, BotAnswerBubbleContent.hasContent(text) {
                    BotAnswerBubbleContent(text: text, streaming: false)
                        .padding(.horizontal, HomeSpec.contentInset)
                        .padding(.vertical, HomeSpec.blockGap / 2)
                        .accessibilityIdentifier("bot.live.answer.text")
                }
            }
            if BotAnswerBubbleContent.hasContent(live.buffer) {
                BotAnswerBubbleContent(text: live.buffer, streaming: true)
                    .padding(.horizontal, HomeSpec.contentInset)
                    .padding(.vertical, HomeSpec.blockGap / 2)
                    .accessibilityIdentifier("bot.streaming.text")
            }
        }
    }
}

private struct BotStreamingRow: View {
    let text: String

    var body: some View {
        BotAnswerBubbleContent(text: text, streaming: true)
            .padding(.horizontal, HomeSpec.contentInset)
            .padding(.vertical, HomeSpec.blockGap / 2)
            .accessibilityIdentifier("bot.streaming.text")
    }
}

/// The 36pt send / stop circle, as in DSH: black when it can act, the
/// bubble gray with a muted glyph when it cannot.
private struct BotComposerGlyph: View {
    let systemImage: String
    var enabled = true

    var body: some View {
        Image(systemName: systemImage)
            .font(.system(size: 15, weight: .bold))
            .foregroundStyle(enabled ? HomeSpec.primaryButtonInk : HomeSpec.iconMuted)
            .frame(width: HomeSpec.sendButton, height: HomeSpec.sendButton)
            .background(enabled ? HomeSpec.primaryButton : HomeSpec.userBubble, in: Circle())
            .contentShape(Circle())
    }
}

private struct BotSourceSheet: View {
    let row: BotUIRow
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("行") {
                    LabeledContent("rowID", value: row.id)
                    LabeledContent("botID", value: row.botID)
                    LabeledContent("表面", value: BotUIRendering.surface(row))
                    LabeledContent("序号", value: "\(row.seq) / \(row.updatedSeq)")
                }
                Section("来源") {
                    LabeledContent("信任", value: row.provenance.trust)
                    LabeledContent("外部内容", value: row.provenance.tainted ? "是" : "否")
                    ForEach(row.provenance.eventIDs, id: \.self) { eventID in
                        Text(eventID).textSelection(.enabled)
                    }
                }
            }
            .homeGroupedList()
            .navigationTitle("消息来源")
            .toolbar { Button("完成") { dismiss() } }
        }
        .trackDebugPage("bot_source_sheet")
    }
}

/// Scroll metrics for the transcript tail. This is a plain reference box, not
/// `@State`: the tail probe and viewport reader fire during layout, and writing
/// observable state there would dirty the graph that is measuring the rows.
private final class BotTranscriptScrollMetrics {
    var tailY: CGFloat = .greatestFiniteMagnitude
    var viewportHeight: CGFloat = 0
    /// Measured transcript height (before the page's top/bottom padding), so
    /// the follow pass can skip a bottom-anchored scroll on a short page.
    var contentHeight: CGFloat = 0
    /// Blank-viewport correction state. A tail preference change proves the
    /// viewport went past the real content; two attempts per height are enough
    /// to let layout settle without spinning forever.
    var blankCorrectionContentHeight: CGFloat = 0
    var blankCorrectionAttempts = 0
    var lastBlankCorrectionAt = Date.distantPast
}

private struct BotTranscriptTailPreference: PreferenceKey {
    static var defaultValue: CGFloat = .greatestFiniteMagnitude

    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = nextValue()
    }
}

private struct BotTranscriptContentHeightPreference: PreferenceKey {
    static var defaultValue: CGFloat = 0

    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

/// Reads the scroll viewport height without wrapping the transcript in a
/// `GeometryReader`. The action runs after a real size change (keyboard,
/// composer growth, rotation), updates the plain metrics box and lets the page
/// follow the newest content with the new viewport.
private struct BotTranscriptViewportReader: ViewModifier {
    let metrics: BotTranscriptScrollMetrics
    var onChange: (CGFloat) -> Void = { _ in }

    func body(content: Content) -> some View {
        content.onGeometryChange(for: CGFloat.self, of: { proxy in
            proxy.size.height
        }) { height in
            metrics.viewportHeight = height
            onChange(height)
        }
    }
}

private enum BotTranscriptScrollPhase {
    case userDriven
    case settled
    case other
}

/// iOS 18 scroll phases distinguish a person dragging the transcript from a
/// keyboard/composer resize or a programmatic scroll. On iOS 17 this is a
/// no-op and the transcript keeps the pre-existing follow behavior.
private struct BotTranscriptScrollPhaseObserver: ViewModifier {
    let onChange: (BotTranscriptScrollPhase) -> Void

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.onScrollPhaseChange { _, phase in
                switch phase {
                case .interacting, .decelerating, .tracking:
                    onChange(.userDriven)
                case .idle:
                    onChange(.settled)
                default:
                    onChange(.other)
                }
            }
        } else {
            content
        }
    }
}


/// Latest requested transcript scroll. Mutated only on the main actor; a
/// running coalescing task reads it each pass so a new row/card can replace
/// the target without cancelling the sleep that is already in flight.
@MainActor
private final class BotTranscriptScrollRequest {
    var target: AnyHashable = AnyHashable("bot-transcript-tail")
    var anchor: UnitPoint = .bottom
    var generation: UInt64 = 0
}

private extension BotChatPage {
    func resolvedDeviceConnectActions(_ base: BotCardActions) -> BotCardActions {
        var actions = base
        actions.selectBot = onSelectBot
        actions.openDiscoverDevices = onConnectDevice
        return actions
    }
}

/// Neutral onboarding reminder bubble shown when a fresh Bot has neither a
/// signed-in account nor a configured model API key (`spec/ui/v1/pages/bot-chat.md`).
/// Uses a quiet bulleted feature-jump list instead of heavy action buttons.
private struct BotOnboardingSetupBubble: View {
    let botName: String
    let isDeviceHub: Bool
    let onSignIn: () -> Void
    let onConfigureKey: () -> Void

    private var introText: String {
        if isDeviceHub {
            return NativeText(
                "嗨，我是\(botName)。配好账号或模型密钥就能帮你发现、配对和管理附近的智能硬件，点下面任一项直接设置：",
                "Hi, I'm \(botName). Sign in or add a model API key so I can discover, pair, and manage your nearby devices:"
            )
        }
        return NativeText(
            "嗨，我是\(botName)。配好账号或模型密钥就能开始干活，也可以帮你连上附近的设备，点下面任一项直接设置：",
            "Hi, I'm \(botName). Sign in or add a model API key so I can get started and help connect your nearby devices:"
        )
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(introText)
                .font(.system(size: 15))
                .lineSpacing(4)
                .foregroundStyle(HomeSpec.textPrimary)
                .fixedSize(horizontal: false, vertical: true)

            VStack(alignment: .leading, spacing: 2) {
                jumpRow(
                    title: NativeText("登录账号", "Sign in"),
                    systemImage: "person.crop.circle",
                    accessibilityID: "bot.chat.onboarding.setup.login",
                    action: onSignIn
                )
                jumpRow(
                    title: NativeText("配置 API Key", "Configure API Key"),
                    systemImage: "gearshape",
                    accessibilityID: "bot.chat.onboarding.setup.apikey",
                    action: onConfigureKey
                )
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 13)
        .frame(maxWidth: 320, alignment: .leading)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .strokeBorder(HomeSpec.borderList, lineWidth: 0.75)
        )
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("bot.chat.onboarding.setup_bubble")
    }

    private func jumpRow(
        title: String,
        systemImage: String,
        accessibilityID: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 9) {
                Circle()
                    .fill(HomeSpec.textSecondary.opacity(0.6))
                    .frame(width: 5, height: 5)
                    .padding(.leading, 3)
                Image(systemName: systemImage)
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(HomeSpec.textPrimary.opacity(0.85))
                    .frame(width: 18, alignment: .center)
                Text(title)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                Spacer(minLength: 0)
            }
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(accessibilityID)
    }
}

/// Header-capsule name for a hardware Bot (bot-chat.md §6): the Bot keeps its
/// full stored name everywhere else; the capsule drops the model/serial
/// suffix after the first separator so the header stays short.
enum BotHeaderName {
    static func short(_ name: String) -> String {
        let separators: Set<Character> = ["-", "(", "（", "·", "_", "/"]
        let head = name.split(whereSeparator: { separators.contains($0) }).first.map(String.init) ?? name
        let trimmed = head.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? name : trimmed
    }
}

/// iOS 18+ `defaultScrollAnchor(_:for: .sizeChanges)`; a no-op on iOS 17.
private struct BotTranscriptSizeChangeAnchor: ViewModifier {
    let pinnedToTail: Bool

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.defaultScrollAnchor(pinnedToTail ? .bottom : nil, for: .sizeChanges)
        } else {
            content
        }
    }
}
