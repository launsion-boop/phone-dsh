// SPDX-License-Identifier: MIT

import Contacts
import EventKit
import PhoneDSH
import PhoneDSHBot
import SwiftUI
import UIKit
import UserNotifications

enum OnboardingAuthMode: String, CaseIterable {
    case signIn
    case apiKey
}

/// Persists in-progress onboarding state across iOS TCC process restarts.
/// On iOS, toggling Calendar or Contacts in system Settings sends SIGKILL to the
/// app; storing the active step before opening Settings ensures reopening the
/// app lands straight back on the permissions page instead of the home screen.
enum OnboardingResumeStore {
    struct Snapshot {
        var step: Int
        var authMode: OnboardingAuthMode
        var botName: String
        var appearance: BotFishAppearance
        var isDark: Bool
        var awaitingSettingsReturn: Bool
        var preSettingsCalendar: Bool
        var preSettingsNotifications: Bool
        var preSettingsContacts: Bool
    }

    private enum Keys {
        static let completed = "phoneDSH.onboarding.completed"
        static let active = "phoneDSH.onboarding.resumeActive"
        static let step = "phoneDSH.onboarding.resumeStep"
        static let authMode = "phoneDSH.onboarding.resumeAuthMode"
        static let botName = "phoneDSH.onboarding.resumeBotName"
        static let fishColor = "phoneDSH.onboarding.resumeFishColor"
        static let fishHair = "phoneDSH.onboarding.resumeFishHairstyle"
        static let isDark = "phoneDSH.onboarding.resumeIsDark"
        static let awaitingSettings = "phoneDSH.onboarding.awaitingSettingsReturn"
        static let preCal = "phoneDSH.onboarding.preSettingsCalendar"
        static let preNotif = "phoneDSH.onboarding.preSettingsNotifications"
        static let preContacts = "phoneDSH.onboarding.preSettingsContacts"
    }

    static var hasCompleted: Bool {
        UserDefaults.standard.bool(forKey: Keys.completed)
    }

    static func markCompleted(flushImmediately: Bool = false) {
        let d = UserDefaults.standard
        d.set(true, forKey: Keys.completed)
        clear()
        if flushImmediately { d.synchronize() }
    }

    static var isAutomatedOrPreviewLaunch: Bool {
        let info = ProcessInfo.processInfo
        if info.arguments.contains("-uiPreview") || info.arguments.contains("-PDSHSkipOnboarding") {
            return true
        }
        let env = info.environment
        for key in [
            "PDSH_PCLINK_SCREEN",
            "PDSH_SELF_TEST",
            "PDSH_SKIP_ONBOARDING",
            "XCTestConfigurationFilePath",
            "XCTestBundlePath",
            "XCTestSessionIdentifier",
            "PDSH_OFFICE_WORKSPACE_NAME",
            "PDSH_OFFICE_FIXTURE_DIR",
            "PDSH_OFFICE_ARTIFACT_NAMESPACE",
            "PDSH_CHAT_AUTOSTART",
            "PDSH_CHAT_AUTOPROMPT",
        ] {
            if let value = env[key], !value.isEmpty { return true }
        }
        return false
    }

    static func hasExistingProviderKey() -> Bool {
        let settings = PhoneModelProviderSettings.shared
        guard let snapshot = try? settings.load() else { return false }
        for profile in snapshot.profiles {
            if (try? settings.hasAPIKey(for: profile.id)) == true {
                return true
            }
        }
        return false
    }

    static var shouldResume: Bool {
        guard !isAutomatedOrPreviewLaunch else { return false }
        let d = UserDefaults.standard
        guard d.bool(forKey: Keys.active) else { return false }
        let savedStep = d.integer(forKey: Keys.step)
        return (0...4).contains(savedStep)
    }

    static func snapshot() -> Snapshot {
        let d = UserDefaults.standard
        let savedStep = max(0, min(4, d.integer(forKey: Keys.step)))
        let auth = d.string(forKey: Keys.authMode).flatMap(OnboardingAuthMode.init(rawValue:)) ?? .signIn
        let name = d.string(forKey: Keys.botName) ?? BotProfile.defaultMainName
        let color = d.string(forKey: Keys.fishColor).flatMap(BotFishColor.init(rawValue:)) ?? .blue
        let hair = d.string(forKey: Keys.fishHair).flatMap(BotFishHairstyle.init(rawValue:)) ?? .long
        let dark = d.object(forKey: Keys.isDark) == nil ? true : d.bool(forKey: Keys.isDark)
        return Snapshot(
            step: savedStep,
            authMode: auth,
            botName: name,
            appearance: BotFishAppearance(color: color, hairstyle: hair, autoColor: false, autoHairstyle: false),
            isDark: dark,
            awaitingSettingsReturn: d.bool(forKey: Keys.awaitingSettings),
            preSettingsCalendar: d.bool(forKey: Keys.preCal),
            preSettingsNotifications: d.bool(forKey: Keys.preNotif),
            preSettingsContacts: d.bool(forKey: Keys.preContacts)
        )
    }

    static func save(
        step: Int,
        authMode: OnboardingAuthMode,
        botName: String,
        appearance: BotFishAppearance,
        isDark: Bool,
        awaitingSettingsReturn: Bool? = nil,
        preSettingsCalendar: Bool? = nil,
        preSettingsNotifications: Bool? = nil,
        preSettingsContacts: Bool? = nil,
        flushImmediately: Bool = false
    ) {
        let d = UserDefaults.standard
        d.set(true, forKey: Keys.active)
        d.set(step, forKey: Keys.step)
        d.set(authMode.rawValue, forKey: Keys.authMode)
        d.set(botName, forKey: Keys.botName)
        d.set(appearance.color.rawValue, forKey: Keys.fishColor)
        d.set(appearance.hairstyle.rawValue, forKey: Keys.fishHair)
        d.set(isDark, forKey: Keys.isDark)
        if let awaitingSettingsReturn { d.set(awaitingSettingsReturn, forKey: Keys.awaitingSettings) }
        if let preSettingsCalendar { d.set(preSettingsCalendar, forKey: Keys.preCal) }
        if let preSettingsNotifications { d.set(preSettingsNotifications, forKey: Keys.preNotif) }
        if let preSettingsContacts { d.set(preSettingsContacts, forKey: Keys.preContacts) }
        if flushImmediately { d.synchronize() }
    }

    static func consumeAwaitingSettingsReturn() {
        UserDefaults.standard.set(false, forKey: Keys.awaitingSettings)
    }

    static func clear() {
        let d = UserDefaults.standard
        d.set(false, forKey: Keys.active)
        d.set(false, forKey: Keys.awaitingSettings)
        d.removeObject(forKey: Keys.step)
        d.removeObject(forKey: Keys.authMode)
        d.removeObject(forKey: Keys.botName)
        d.removeObject(forKey: Keys.fishColor)
        d.removeObject(forKey: Keys.fishHair)
        d.removeObject(forKey: Keys.isDark)
        d.removeObject(forKey: Keys.preCal)
        d.removeObject(forKey: Keys.preNotif)
        d.removeObject(forKey: Keys.preContacts)
    }
}

/// Spatial Liquid Onboarding flow: sign in or enter API key, customize Bot,
/// enable device permissions (surviving Settings trips / TCC relaunches).
struct OnboardingTestFlowView: View {
    let restoringFromResume: Bool
    let isFirstRun: Bool

    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL

    // MARK: - Onboarding State
    @State private var step: Int // 0: Awaken, 1: Sign In / Key, 2: Studio, 3: Constellation, 4: Ready
    @State private var isDark: Bool
    @State private var authMode: OnboardingAuthMode
    @State private var apiKey: String = ""
    @State private var apiKeySaved: Bool = false
    @State private var apiKeyNotice: String? = nil
    @State private var apiKeyVisible: Bool = false
    @State private var selectedModel: String = "deepseek-flash"
    @State private var botName: String
    @State private var appearance: BotFishAppearance
    @State private var customizedBot: Bool = false

    // MARK: - Tono Account Sign-In State
    @State private var accountState: TonoAccountState = .signedOut(notice: nil)
    @State private var phoneNumber: String = ""
    @State private var smsCode: String = ""
    @State private var smsChallenge: TonoAccountChallenge?
    @State private var authBusy: Bool = false
    @State private var authErrorText: String?

    // MARK: - System Permission State
    @State private var calendarOn: Bool = false
    @State private var notificationsOn: Bool = false
    @State private var contactsOn: Bool = false
    @State private var calendarDenied: Bool = false
    @State private var notificationsDenied: Bool = false
    @State private var contactsDenied: Bool = false
    @State private var preSettingsCalendar: Bool = false
    @State private var preSettingsNotifications: Bool = false
    @State private var preSettingsContacts: Bool = false
    @State private var pendingSettingsReturnPulse: Bool = false

    // MARK: - Living Motion & FX State
    @State private var wasIgnited: Bool = false
    @State private var fishBounce: Bool = false
    @State private var fishPoked: Bool = false
    @State private var pokeCount: Int = 0
    @State private var fishFloatPhase: Bool = false
    @State private var fxEngine = SpatialFXEngine()
    @State private var lastViewportSize: CGSize = .zero
    /// Drives the constellation `TimelineView` pause: no frames while off screen.
    @State private var isVisible: Bool = false
    @FocusState private var keyFieldFocused: Bool
    @FocusState private var nameFieldFocused: Bool
    @FocusState private var phoneFieldFocused: Bool
    @FocusState private var codeFieldFocused: Bool

    init(restoringFromResume: Bool = false, isFirstRun: Bool = false) {
        self.restoringFromResume = restoringFromResume
        self.isFirstRun = isFirstRun
        if restoringFromResume, OnboardingResumeStore.shouldResume {
            let snap = OnboardingResumeStore.snapshot()
            _step = State(initialValue: snap.step)
            _isDark = State(initialValue: snap.isDark)
            _authMode = State(initialValue: snap.authMode)
            _botName = State(initialValue: snap.botName)
            _appearance = State(initialValue: snap.appearance)
            _preSettingsCalendar = State(initialValue: snap.preSettingsCalendar)
            _preSettingsNotifications = State(initialValue: snap.preSettingsNotifications)
            _preSettingsContacts = State(initialValue: snap.preSettingsContacts)
            _pendingSettingsReturnPulse = State(initialValue: snap.awaitingSettingsReturn)
        } else {
            _step = State(initialValue: 0)
            _isDark = State(initialValue: true)
            _authMode = State(initialValue: .signIn)
            _botName = State(initialValue: BotProfile.defaultMainName)
            _appearance = State(initialValue: BotFishAppearance(
                color: BotFishAppearance.classic.color,
                hairstyle: .long,
                autoColor: false,
                autoHairstyle: false
            ))
        }
    }

    private let models = ["deepseek-flash", "deepseek-v4-pro"]

    /// Builds an explicit model definition for the preset list.
    ///
    /// Capabilities are never guessed for custom/unknown ids: only the DeepSeek
    /// vision whitelist merged in #270 (`deepseek-flash*`, `deepseek-vl*`,
    /// `deepseek-ocr*`) advertises `imageInput: true`; everything else is text-only.
    /// Keep this list in sync with `ModelCapabilityDefaults.defaultImageInput`.
    private static func presetModelDefinition(id: String) -> ProviderModelDefinition {
        let bareModel = id.split(separator: "/").last.map(String.init) ?? id
        let isVisionModel = bareModel == "deepseek-flash"
            || bareModel.hasPrefix("deepseek-flash-")
            || bareModel.hasPrefix("deepseek-vl")
            || bareModel.hasPrefix("deepseek-ocr")
        return ProviderModelDefinition(
            id: id,
            textInput: true,
            imageInput: isVisionModel
        )
    }

    /// The first preset is the canonical default Bot name (a proper noun, same as the roster default).
    private var namePresets: [String] {
        [BotProfile.defaultMainName, NativeText("首席助理", "Chief Assistant"), NativeText("极客搭子", "Geek Buddy")]
    }
    private let orderedColors: [BotFishColor] = [
        .blue, .teal, .purple, .magenta, .orange, .amber, .green,
        .sky, .red, .peach, .silver, .white, .brown, .gray, .black
    ]
    private var pokeHints: [String] {
        [
            NativeText("✦ 轻点小智互动", "✦ Tap your bot to say hi"),
            NativeText("✦ 小智对你眨了眨眼", "✦ Your bot just winked at you"),
            NativeText("✦ 哇，好痒！再点一下试试", "✦ Hey, that tickles! Tap again"),
            NativeText("✦ 已感受到你的指尖温度", "✦ It can feel your fingertip"),
            NativeText("✦ 随时准备好陪你出发", "✦ Ready to go whenever you are")
        ]
    }

    // MARK: - Status Inks
    // Chosen by the onboarding's own `isDark` flag (it pins `preferredColorScheme`).
    // Warning / danger are the registered `pageWarning` / `pageDanger` token values
    // (`NativePagePalette.warning` / `.danger`); success keeps #33D499 on the dark ground and
    // uses #15803D on the light #F7F8FA ground, where #33D499 is only 1.79:1.
    private var warningInk: Color { isDark ? Self.rgb(0xF5B45A) : Self.rgb(0xB45309) }
    private var dangerInk: Color { isDark ? Self.rgb(0xF25A5A) : Self.rgb(0xC0392B) }
    private var successInk: Color { isDark ? Self.rgb(0x33D499) : Self.rgb(0x15803D) }

    private static func rgb(_ value: UInt32) -> Color {
        Color(
            red: Double((value >> 16) & 0xFF) / 255,
            green: Double((value >> 8) & 0xFF) / 255,
            blue: Double(value & 0xFF) / 255
        )
    }

    /// The provider console page where a user creates an API key, or nil when none is known
    /// (the "Where do I find it?" link is then hidden). Mirrors Android
    /// `onboardingProviderKeyPageUrl` (allow-listed in `scripts/ci/hygiene-allow.txt`).
    private static let providerKeyPages: [String: String] = [
        "deepseek": "https://platform.deepseek.com/api_keys"
    ]

    static func providerKeyPageURL(forModel model: String) -> URL? {
        providerKeyPages.first { model.hasPrefix($0.key) }.flatMap { URL(string: $0.value) }
    }

    /// Continuous motion runs only when Reduce Motion is off.
    private func startFishFloat() {
        guard !reduceMotion else { return }
        withAnimation(.easeInOut(duration: 2.8).repeatForever(autoreverses: true)) {
            fishFloatPhase = true
        }
    }

    private func stopFishFloat() {
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) { fishFloatPhase = false }
    }

    // MARK: - Palette Helpers
    private var accentColor: Color {
        Self.color(for: appearance.color)
    }

    private var secondaryAccent: Color {
        Self.secondaryColor(for: appearance.color)
    }

    private var groundColor: Color {
        isDark ? Color(red: 0.035, green: 0.039, blue: 0.047) : Color(red: 0.969, green: 0.973, blue: 0.980)
    }

    private var inkPrimary: Color {
        isDark ? Color(red: 0.973, green: 0.980, blue: 0.988) : Color(red: 0.047, green: 0.063, blue: 0.090)
    }

    private var inkSecondary: Color {
        inkPrimary.opacity(isDark ? 0.62 : 0.58)
    }

    private var inkTertiary: Color {
        inkPrimary.opacity(isDark ? 0.36 : 0.38)
    }

    private var glassFill: Color {
        isDark ? Color.white.opacity(0.07) : Color.white.opacity(0.72)
    }

    private var glassBorder: Color {
        isDark ? Color.white.opacity(0.14) : Color.black.opacity(0.08)
    }

    private var glassTopHighlight: Color {
        isDark ? Color.white.opacity(0.28) : Color.white.opacity(0.96)
    }

    private var isKeyValid: Bool {
        apiKey.trimmingCharacters(in: .whitespacesAndNewlines).count >= 8
    }

    private var isSignedIn: Bool {
        if case .signedIn = accountState { return true }
        return false
    }

    private var signedInPhoneHint: String? {
        if case .signedIn(let summary) = accountState { return summary.phoneHint }
        return nil
    }

    private var isStep1Ready: Bool {
        switch authMode {
        case .signIn: return isSignedIn
        case .apiKey: return isKeyValid
        }
    }

    private var activeFishState: BotFishLifecycle {
        if step == 1 && (keyFieldFocused || phoneFieldFocused || codeFieldFocused) { return .thinking }
        if fishBounce || fishPoked { return .streaming }
        return .idle
    }

    private var isKeyboardActive: Bool {
        keyFieldFocused || nameFieldFocused || phoneFieldFocused || codeFieldFocused
    }

    private func dismissAllFields() {
        keyFieldFocused = false
        nameFieldFocused = false
        phoneFieldFocused = false
        codeFieldFocused = false
    }

    private func persistResumeState(
        awaitingSettingsReturn: Bool? = nil,
        flushImmediately: Bool = false
    ) {
        guard !OnboardingResumeStore.isAutomatedOrPreviewLaunch else { return }
        OnboardingResumeStore.save(
            step: step,
            authMode: authMode,
            botName: botName,
            appearance: appearance,
            isDark: isDark,
            awaitingSettingsReturn: awaitingSettingsReturn,
            preSettingsCalendar: awaitingSettingsReturn == true ? calendarOn : nil,
            preSettingsNotifications: awaitingSettingsReturn == true ? notificationsOn : nil,
            preSettingsContacts: awaitingSettingsReturn == true ? contactsOn : nil,
            flushImmediately: flushImmediately
        )
    }

    private func finishAndDismiss() {
        dismissAllFields()
        OnboardingResumeStore.markCompleted(flushImmediately: true)
        Task {
            if authMode == .apiKey, isKeyValid, !apiKeySaved {
                _ = saveApiKeyIfNeeded()
            }
            if customizedBot {
                await persistBotCustomization()
            }
        }
        dismiss()
    }

    @discardableResult
    private func saveApiKeyIfNeeded() -> Bool {
        let trimmedKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmedKey.count >= 8 else { return false }
        let settings = PhoneModelProviderSettings.shared
        let baseURL = "https://api.deepseek.com/anthropic"
        let modelDefs = models.map(Self.presetModelDefinition(id:))
        do {
            let snapshot = (try? settings.load()) ?? ModelProviderSettingsSnapshot(profiles: [], selectedID: nil)
            let existing = snapshot.profiles.first { profile in
                profile.id == "deepseek" || URL(string: profile.baseURL)?.host?.lowercased() == "api.deepseek.com"
            }
            let saved: ProviderProfile
            if var profile = existing {
                profile.model = selectedModel
                if profile.models == nil || profile.models?.isEmpty == true {
                    profile.models = modelDefs
                } else if profile.models?.contains(where: { $0.id == selectedModel }) == false {
                    profile.models?.append(Self.presetModelDefinition(id: selectedModel))
                }
                saved = try settings.upsert(profile, apiKey: trimmedKey)
            } else {
                let profile = ProviderProfile(
                    id: "deepseek",
                    displayName: "DeepSeek",
                    baseURL: baseURL,
                    model: selectedModel,
                    credentialRef: "provider.deepseek",
                    models: modelDefs
                )
                saved = try settings.create(profile, apiKey: trimmedKey)
            }
            try settings.select(id: saved.id)
            apiKeySaved = true
            apiKeyNotice = nil
            Task { await ChatModel.shared.reloadModelProvider() }
            return true
        } catch {
            apiKeyNotice = error.localizedDescription
            return false
        }
    }

    private func persistBotCustomization() async {
        guard let runtime = ChatModel.shared.botRuntime else { return }
        let trimmed = botName.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedName = trimmed.isEmpty ? BotProfile.defaultMainName : trimmed
        guard let roster = try? await runtime.profileStore.roster(),
              let targetID = roster.mainBotID ?? roster.bots.first?.id else {
            return
        }
        let patch = BotProfilePatch(
            name: resolvedName,
            fishColor: .some(appearance.color),
            fishHairstyle: .some(appearance.hairstyle)
        )
        _ = try? await runtime.profileStore.upsert(id: targetID, patch: patch)
        await runtime.rosterModel.refresh()
    }

    // MARK: - Body
    var body: some View {
        GeometryReader { geo in
            let size = geo.size
            let fishY = fishCenterY(for: step, height: size.height, keyboardActive: isKeyboardActive)
            let fishScale = fishScale(for: step, keyboardActive: isKeyboardActive)

            ZStack {
                // 1. Base Spatial Ground (tap empty background to dismiss keyboard without swallowing button taps)
                groundColor
                    .ignoresSafeArea()
                    .animation(.easeInOut(duration: 0.45), value: isDark)
                    .onTapGesture {
                        dismissAllFields()
                    }

                // 2. Whisper-quiet studio key light + Step 3 subtle connector filaments
                RadialGradient(
                    colors: [
                        accentColor.opacity(isDark ? 0.09 : 0.07),
                        Color.clear
                    ],
                    center: UnitPoint(x: 0.5, y: 0.22),
                    startRadius: 10,
                    endRadius: size.width * 0.85
                )
                .ignoresSafeArea()
                .allowsHitTesting(false)
                .animation(.easeInOut(duration: 0.55), value: appearance.color)

                if step == 3 {
                    TimelineView(
                        .animation(
                            minimumInterval: 1.0 / 30,
                            paused: reduceMotion || !isVisible || scenePhase != .active
                        )
                    ) { timeline in
                        Canvas { ctx, canvasSize in
                            let now = timeline.date.timeIntervalSinceReferenceDate
                            fxEngine.step(now: now)
                            fxEngine.drawConstellationBeams(
                                in: &ctx,
                                size: canvasSize,
                                now: now,
                                fishCenter: CGPoint(x: canvasSize.width * 0.5, y: fishY),
                                accent: accentColor,
                                connectorStates: [calendarOn, notificationsOn, contactsOn]
                            )
                        }
                        .ignoresSafeArea()
                        .allowsHitTesting(false)
                    }
                    .transition(.opacity)
                }

                // 4. ONE Continuous Living Hero BotFish across all steps
                fishHeroView(size: 210)
                    .scaleEffect(fishScale)
                    .position(x: size.width * 0.5, y: fishY)
                    .animation(.spring(response: 0.55, dampingFraction: 0.84), value: step)
                    .animation(.spring(response: 0.42, dampingFraction: 0.86), value: isKeyboardActive)
                    .onTapGesture {
                        pokeFish(at: CGPoint(x: size.width * 0.5, y: fishY))
                    }

                // 5. Foreground Step Content
                VStack(spacing: 0) {
                    topNavBar(size: size)
                        .padding(.top, 8)
                        .padding(.horizontal, 20)

                    Spacer(minLength: 0)

                    Group {
                        switch step {
                        case 0:
                            step0Welcome(size: size, fishY: fishY)
                        case 1:
                            step1ConnectChoice(size: size, fishY: fishY)
                        case 2:
                            step2LivingStudio(size: size, fishY: fishY)
                        case 3:
                            step3Constellation(size: size, fishY: fishY)
                        default:
                            step4Ready(size: size, fishY: fishY)
                        }
                    }
                    .id(step)
                    .transition(
                        .asymmetric(
                            insertion: .opacity.combined(with: .offset(y: 22)),
                            removal: .opacity.combined(with: .offset(y: -14))
                        )
                    )
                    .padding(.horizontal, 24)
                    .padding(.bottom, max(24, geo.safeAreaInsets.bottom > 0 ? 12 : 24))
                }
            }
            .onAppear { lastViewportSize = size }
            .onChange(of: size) { _, next in lastViewportSize = next }
        }
        .preferredColorScheme(isDark ? .dark : .light)
        .task {
            for await value in await TonoAccountSession.shared.states() {
                let wasSignedIn = isSignedIn
                accountState = value
                if !wasSignedIn, isSignedIn, step == 1, authMode == .signIn {
                    triggerIgnitionCelebration(size: lastViewportSize)
                }
            }
        }
        .onAppear {
            isVisible = true
            startFishFloat()
            if !restoringFromResume,
               let mainBot = ChatModel.shared.botRuntime?.rosterModel.entries.first(where: \.isMainBot)
                    ?? ChatModel.shared.botRuntime?.rosterModel.entries.first {
                botName = mainBot.name
                appearance = mainBot.appearance
            }
            persistResumeState()
            Task {
                await refreshSystemPermissionStates(
                    detectNewlyGranted: pendingSettingsReturnPulse && step == 3,
                    compareAgainstPreSettings: pendingSettingsReturnPulse
                )
                if pendingSettingsReturnPulse {
                    pendingSettingsReturnPulse = false
                    OnboardingResumeStore.consumeAwaitingSettingsReturn()
                }
            }
        }
        .onDisappear { isVisible = false }
        .onChange(of: reduceMotion) { _, reduced in
            if reduced { stopFishFloat() } else { startFishFloat() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
            if step == 3 {
                preSettingsCalendar = calendarOn
                preSettingsNotifications = notificationsOn
                preSettingsContacts = contactsOn
                persistResumeState(awaitingSettingsReturn: true, flushImmediately: true)
            } else {
                persistResumeState(flushImmediately: true)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
            Task {
                await refreshSystemPermissionStates(detectNewlyGranted: step == 3)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in
            Task {
                await refreshSystemPermissionStates(detectNewlyGranted: step == 3)
            }
        }
        .onChange(of: step) { _, _ in persistResumeState() }
        .onChange(of: authMode) { _, _ in persistResumeState() }
        .onChange(of: botName) { _, _ in persistResumeState() }
        .onChange(of: appearance) { _, _ in persistResumeState() }
        .onChange(of: isDark) { _, _ in persistResumeState() }
        .trackDebugPage("onboarding_test_flow_page")
    }

    // MARK: - Top Navigation Bar
    private func topNavBar(size: CGSize) -> some View {
        HStack {
            if step > 0 && step < 4 {
                Button {
                    haptic(.light)
                    dismissAllFields()
                    withAnimation(.spring(response: 0.52, dampingFraction: 0.84)) {
                        step -= 1
                    }
                } label: {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                        .frame(width: 36, height: 36)
                        .background(glassCircleBackground)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("返回", "Back"))
            } else {
                // Theme toggle pill in top-left on Welcome / Ready
                Button {
                    haptic(.light)
                    withAnimation(.easeInOut(duration: 0.35)) {
                        isDark.toggle()
                    }
                } label: {
                    Image(systemName: isDark ? "sun.max.fill" : "moon.stars.fill")
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                        .frame(width: 36, height: 36)
                        .background(glassCircleBackground)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(
                    isDark
                        ? NativeText("浅色模式", "Light Mode")
                        : NativeText("深色模式", "Dark Mode")
                )
            }

            Spacer()

            if step > 0 && step < 4 {
                HStack(spacing: 6) {
                    ForEach(0..<4, id: \.self) { idx in
                        Capsule()
                            .fill(
                                idx == step
                                    ? inkPrimary
                                    : (idx < step ? accentColor.opacity(0.8) : inkTertiary)
                            )
                            .frame(width: idx == step ? 24 : 6, height: 6)
                            .shadow(color: idx == step ? accentColor.opacity(0.65) : .clear, radius: 6)
                            .animation(.spring(response: 0.42, dampingFraction: 0.8), value: step)
                    }
                }
            }

            Spacer()

            HStack(spacing: 8) {
                if step == 1 || step == 3 {
                    Button {
                        haptic(.light)
                        dismissAllFields()
                        withAnimation(.spring(response: 0.52, dampingFraction: 0.84)) {
                            step += 1
                        }
                    } label: {
                        Text(NativeText("跳过", "Skip"))
                            .font(.system(size: 13.5, weight: .medium))
                            .foregroundStyle(inkSecondary)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }

                Button {
                    haptic(.light)
                    finishAndDismiss()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(inkSecondary)
                        .frame(width: 36, height: 36)
                        .background(glassCircleBackground)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("跳过引导", "Skip onboarding"))
            }
        }
        .frame(height: 44)
    }

    private var glassCircleBackground: some View {
        Circle()
            .fill(glassFill)
            .background(.ultraThinMaterial, in: Circle())
            .overlay(
                Circle()
                    .strokeBorder(
                        LinearGradient(
                            colors: [glassTopHighlight, glassBorder],
                            startPoint: .top,
                            endPoint: .bottom
                        ),
                        lineWidth: 0.9
                    )
            )
    }

    // MARK: - Living Hero Fish (Pure Apple Studio Cyclorama: zero rings, zero gimmicks)
    private func fishHeroView(size: CGFloat) -> some View {
        ZStack {
            // Soft realistic studio contact shadow beneath the floating fish
            Ellipse()
                .fill(
                    RadialGradient(
                        colors: [
                            Color.black.opacity(isDark ? 0.42 : 0.14),
                            Color.clear
                        ],
                        center: .center,
                        startRadius: 4,
                        endRadius: size * 0.42
                    )
                )
                .frame(width: size * 0.76, height: size * 0.16)
                .scaleEffect(fishFloatPhase ? 0.90 : 1.04)
                .offset(y: size * 0.54)
                .blur(radius: 6)
                .allowsHitTesting(false)

            // Real native layered BotFishView — 100% visual focus
            BotFishView(
                state: activeFishState,
                size: size,
                appearance: appearance,
                crowned: true,
                allowsPoke: true
            )
            .offset(y: fishFloatPhase ? -5 : 3)
            .scaleEffect(
                x: fishPoked ? 1.08 : (fishBounce ? 1.05 : 1.0),
                y: fishPoked ? 0.92 : (fishBounce ? 1.05 : 1.0)
            )
            .offset(y: fishBounce ? -7 : (fishPoked ? 3 : 0))
            .animation(.spring(response: 0.34, dampingFraction: 0.58), value: fishPoked)
            .animation(.spring(response: 0.38, dampingFraction: 0.60), value: fishBounce)
        }
    }

    // MARK: - Step 0: Awakening
    private func step0Welcome(size: CGSize, fishY: CGFloat) -> some View {
        VStack(spacing: 0) {
            Text(pokeHints[pokeCount % pokeHints.count])
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(inkSecondary)
                .padding(.horizontal, 14)
                .padding(.vertical, 7)
                .background(
                    Capsule()
                        .fill(glassFill)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(
                            Capsule().strokeBorder(glassBorder, lineWidth: 0.8)
                        )
                )
                .padding(.bottom, 22)

            Text(NativeText("认识你的\n私人小智", "Meet Your\nPersonal Bot"))
                .font(.system(size: 36, weight: .bold, design: .default))
                .tracking(-1.0)
                .multilineTextAlignment(.center)
                .lineSpacing(3)
                .foregroundStyle(inkPrimary)
                .padding(.bottom, 12)

            Text(NativeText("常驻手机的 AI 伙伴，随时响应你的想法与日常。", "Your on-device AI companion, ready whenever you are."))
                .font(.system(size: 15.5, weight: .regular))
                .multilineTextAlignment(.center)
                .foregroundStyle(inkSecondary)
                .padding(.bottom, 28)

            primaryCTA(title: NativeText("开始唤醒", "Begin Awakening"), icon: "arrow.right") {
                haptic(.medium)
                fxEngine.spawnRipple(at: CGPoint(x: size.width * 0.5, y: fishY), maxRadius: 290)
                withAnimation(.spring(response: 0.58, dampingFraction: 0.84)) {
                    step = 1
                }
            }
        }
    }

    // MARK: - Step 1: Choose Sign In or API Key
    private func step1ConnectChoice(size: CGSize, fishY: CGFloat) -> some View {
        VStack(spacing: isKeyboardActive ? 10 : 14) {
            VStack(spacing: isKeyboardActive ? 4 : 6) {
                if !isKeyboardActive {
                    eyebrowBadge(authMode == .signIn ? "TONO ACCOUNT" : "DEEPSEEK ENGINE")
                }
                Text(NativeText("连接模型服务", "Connect AI Service"))
                    .font(.system(size: isKeyboardActive ? 23 : 27, weight: .bold))
                    .tracking(-0.7)
                    .foregroundStyle(inkPrimary)
                if !isKeyboardActive {
                    Text(
                        authMode == .signIn
                            ? NativeText("登录 Tono 账号即刻使用，或切换填写自有 Key。", "Sign in with Tono to start right away, or use your own key.")
                            : NativeText("仅存于本机 Keychain，直连官方端点。", "Stored only in local Keychain, direct to DeepSeek.")
                    )
                    .font(.system(size: 14))
                    .foregroundStyle(inkSecondary)
                }
            }
            .multilineTextAlignment(.center)
            .animation(.easeInOut(duration: 0.25), value: isKeyboardActive)

            // Liquid Glass Two-Option Mode Switcher: 账号登录 / 填写 Key
            HStack(spacing: 4) {
                authModeTabButton(
                    mode: .signIn,
                    title: NativeText("账号登录", "Sign In"),
                    icon: "person.crop.circle"
                )
                authModeTabButton(
                    mode: .apiKey,
                    title: NativeText("填写 Key", "API Key"),
                    icon: "key.fill"
                )
            }
            .padding(4)
            .background(
                Capsule()
                    .fill(glassFill)
                    .background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().strokeBorder(glassBorder, lineWidth: 0.85))
            )

            if authMode == .signIn {
                step1SignInSection(size: size, fishY: fishY)
            } else {
                step1ApiKeySection(size: size, fishY: fishY)
            }

            primaryCTA(title: NativeText("继续", "Continue"), enabled: isStep1Ready) {
                haptic(.medium)
                dismissAllFields()
                if authMode == .apiKey {
                    guard saveApiKeyIfNeeded() else { return }
                }
                withAnimation(.spring(response: 0.56, dampingFraction: 0.84)) {
                    step = 2
                }
            }
            .padding(.top, 2)
        }
    }

    private func authModeTabButton(mode: OnboardingAuthMode, title: String, icon: String) -> some View {
        let selected = authMode == mode
        return Button {
            guard authMode != mode else { return }
            haptic(.light)
            dismissAllFields()
            authErrorText = nil
            withAnimation(.spring(response: 0.36, dampingFraction: 0.82)) {
                authMode = mode
            }
        } label: {
            HStack(spacing: 6) {
                Image(systemName: icon)
                    .font(.system(size: 13.5, weight: .semibold))
                Text(title)
                    .font(.system(size: 13.5, weight: selected ? .semibold : .medium))
            }
            .foregroundStyle(selected ? inkPrimary : inkSecondary)
            .frame(maxWidth: .infinity)
            .frame(height: 40)
            .background(
                Capsule()
                    .fill(selected ? (isDark ? Color.white.opacity(0.14) : Color.white.opacity(0.95)) : Color.white.opacity(0.001))
                    .overlay(
                        Capsule().strokeBorder(
                            selected ? (isDark ? Color.white.opacity(0.22) : Color.black.opacity(0.08)) : Color.clear,
                            lineWidth: 0.8
                        )
                    )
                    .shadow(color: selected ? Color.black.opacity(isDark ? 0.25 : 0.08) : .clear, radius: 6, y: 2)
            )
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .contentShape(Capsule())
        .accessibilityIdentifier(mode == .signIn ? "onboarding.auth.signin" : "onboarding.auth.apikey")
    }

    @ViewBuilder
    private func step1SignInSection(size: CGSize, fishY: CGFloat) -> some View {
        if isSignedIn {
            HStack(spacing: 12) {
                ZStack {
                    Circle()
                        .fill(successInk.opacity(0.20))
                        .frame(width: 40, height: 40)
                    Image(systemName: "checkmark.circle.fill")
                        .font(.system(size: 20, weight: .semibold))
                        .foregroundStyle(successInk)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(NativeText("Tono 账号已登录", "Signed in to Tono"))
                        .font(.system(size: 15.5, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                    Text(
                        signedInPhoneHint.map { NativeText("手机号尾号 \($0)", "Phone ending \($0)") }
                            ?? NativeText("已自动启用云端模型与联网搜索", "Cloud model & web search ready")
                    )
                    .font(.system(size: 12.5))
                    .foregroundStyle(inkSecondary)
                }
                Spacer(minLength: 4)
                Button {
                    haptic(.light)
                    performOnboardingSignOut()
                } label: {
                    Text(NativeText("切换", "Switch"))
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(inkSecondary)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Capsule().fill(glassFill))
                }
                .buttonStyle(.plain)
                .disabled(authBusy)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
            .background(
                RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .fill(accentColor.opacity(isDark ? 0.13 : 0.10))
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 22, style: .continuous)
                            .strokeBorder(accentColor.opacity(0.68), lineWidth: 1.1)
                    )
                    .shadow(color: accentColor.opacity(0.26), radius: 18, y: 8)
            )
        } else {
            VStack(spacing: 10) {
                HStack(spacing: 10) {
                    TextField(
                        "",
                        text: $phoneNumber,
                        prompt: Text(NativeText("输入手机号", "Phone number")).foregroundColor(inkTertiary)
                    )
                    .font(.system(size: 15.5))
                    .foregroundStyle(inkPrimary)
                    .keyboardType(.phonePad)
                    .textContentType(.telephoneNumber)
                    .focused($phoneFieldFocused)
                    .accessibilityIdentifier("onboarding.signin.phone")

                    Button {
                        requestOnboardingCode()
                    } label: {
                        Group {
                            if authBusy && smsChallenge == nil {
                                ProgressView()
                                    .controlSize(.small)
                                    .tint(inkPrimary)
                            } else {
                                Text(smsChallenge == nil ? NativeText("获取验证码", "Get Code") : NativeText("重发", "Resend"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(inkPrimary)
                            }
                        }
                        .padding(.horizontal, 14)
                        .frame(height: 38)
                        .background(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .fill(isDark ? Color.white.opacity(0.11) : Color.black.opacity(0.06))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                                        .strokeBorder(glassBorder, lineWidth: 0.8)
                                )
                        )
                    }
                    .buttonStyle(.plain)
                    .disabled(authBusy || phoneNumber.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .accessibilityIdentifier("onboarding.signin.requestCode")
                }
                .padding(.leading, 18)
                .padding(.trailing, 8)
                .frame(height: 54)
                .background(
                    RoundedRectangle(cornerRadius: 20, style: .continuous)
                        .fill(glassFill)
                        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 20, style: .continuous)
                                .strokeBorder(phoneFieldFocused ? accentColor.opacity(0.65) : glassBorder, lineWidth: 0.9)
                        )
                )

                if smsChallenge != nil {
                    HStack(spacing: 10) {
                        TextField(
                            "",
                            text: $smsCode,
                            prompt: Text(NativeText("输入短信验证码", "SMS verification code")).foregroundColor(inkTertiary)
                        )
                        .font(.system(size: 15.5, design: .monospaced))
                        .foregroundStyle(inkPrimary)
                        .keyboardType(.numberPad)
                        .textContentType(.oneTimeCode)
                        .focused($codeFieldFocused)
                        .accessibilityIdentifier("onboarding.signin.code")

                        Button {
                            performOnboardingSignIn(size: size, fishY: fishY)
                        } label: {
                            Group {
                                if authBusy {
                                    ProgressView()
                                        .controlSize(.small)
                                        .tint(Color.white)
                                } else {
                                    Text(NativeText("登录", "Sign In"))
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(Color.white)
                                }
                            }
                            .padding(.horizontal, 16)
                            .frame(height: 38)
                            .background(
                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                    .fill(accentColor)
                            )
                        }
                        .buttonStyle(.plain)
                        .disabled(authBusy || smsCode.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        .accessibilityIdentifier("onboarding.signin.submit")
                    }
                    .padding(.leading, 18)
                    .padding(.trailing, 8)
                    .frame(height: 54)
                    .background(
                        RoundedRectangle(cornerRadius: 20, style: .continuous)
                            .fill(glassFill)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 20, style: .continuous)
                                    .strokeBorder(codeFieldFocused ? accentColor.opacity(0.7) : glassBorder, lineWidth: 0.9)
                            )
                    )
                    .transition(.opacity.combined(with: .move(edge: .top)))
                }

                if let authErrorText {
                    Text(authErrorText)
                        .font(.system(size: 12))
                        .foregroundStyle(dangerInk)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 4)
                } else if let hint = smsChallenge?.phoneHint {
                    Text(NativeText("验证码已发送至尾号 \(hint) 的手机", "Code sent to phone ending \(hint)"))
                        .font(.system(size: 12))
                        .foregroundStyle(inkSecondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 4)
                }
            }
            .animation(.easeOut(duration: 0.24), value: smsChallenge != nil)
        }
    }

    private func step1ApiKeySection(size: CGSize, fishY: CGFloat) -> some View {
        VStack(spacing: 12) {
            // Single Floating Liquid Glass Key Capsule
            HStack(spacing: 10) {
                Group {
                    if apiKeyVisible {
                        TextField(
                            "",
                            text: $apiKey,
                            prompt: Text(NativeText("粘贴 API 密钥", "Paste API key")).foregroundColor(inkTertiary)
                        )
                    } else {
                        SecureField(
                            "",
                            text: $apiKey,
                            prompt: Text(NativeText("粘贴 API 密钥", "Paste API key")).foregroundColor(inkTertiary)
                        )
                    }
                }
                .font(.system(size: 15, design: .monospaced))
                .foregroundStyle(inkPrimary)
                // Keep the key out of autocorrect / the keyboard's learned dictionary.
                .keyboardType(.asciiCapable)
                .textContentType(.password)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .focused($keyFieldFocused)
                .onChange(of: apiKey) { _, _ in
                    apiKeySaved = false
                    apiKeyNotice = nil
                    handleKeyUpdated(size: size, fishY: fishY)
                }

                if !apiKey.isEmpty {
                    Button {
                        haptic(.light)
                        apiKeyVisible.toggle()
                    } label: {
                        Image(systemName: apiKeyVisible ? "eye.slash" : "eye")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(inkSecondary)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(
                        apiKeyVisible
                            ? NativeText("隐藏密钥", "Hide key")
                            : NativeText("显示密钥", "Show key")
                    )
                }

                Button {
                    haptic(.medium)
                    if let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                       !clip.isEmpty {
                        apiKey = clip
                        apiKeyNotice = nil
                        keyFieldFocused = false
                        handleKeyUpdated(size: size, fishY: fishY)
                    } else {
                        apiKeyNotice = NativeText("剪贴板为空，请先复制 API Key", "Clipboard is empty — copy your API key first")
                    }
                } label: {
                    Text(NativeText(apiKey.isEmpty ? "粘贴 Key" : "重贴", apiKey.isEmpty ? "Paste Key" : "Paste"))
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(inkPrimary)
                        .padding(.horizontal, 14)
                        .frame(height: 38)
                        .background(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .fill(isDark ? Color.white.opacity(0.11) : Color.black.opacity(0.06))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                                        .strokeBorder(glassBorder, lineWidth: 0.8)
                                )
                        )
                }
                .buttonStyle(.plain)
            }
            .padding(.leading, 18)
            .padding(.trailing, 8)
            .frame(height: 58)
            .background(
                RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .fill(isKeyValid ? accentColor.opacity(isDark ? 0.13 : 0.10) : glassFill)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 22, style: .continuous)
                            .strokeBorder(
                                isKeyValid
                                    ? accentColor.opacity(0.8)
                                    : (keyFieldFocused ? accentColor.opacity(0.6) : glassBorder),
                                lineWidth: isKeyValid ? 1.2 : 0.9
                            )
                    )
                    .shadow(color: isKeyValid ? accentColor.opacity(0.35) : Color.black.opacity(isDark ? 0.45 : 0.10), radius: 22, y: 10)
            )
            .animation(.easeOut(duration: 0.28), value: isKeyValid)

            // Whisper-quiet DeepSeek model strip
            HStack(spacing: 6) {
                HStack(spacing: 6) {
                    ForEach(models, id: \.self) { model in
                        let selected = selectedModel == model
                        Button {
                            haptic(.light)
                            selectedModel = model
                        } label: {
                            Text(model)
                                .font(.system(size: 11.5, weight: selected ? .semibold : .medium, design: .monospaced))
                                .lineLimit(1)
                                .fixedSize(horizontal: true, vertical: false)
                                .foregroundStyle(selected ? inkPrimary : inkSecondary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(
                                    Capsule()
                                        .fill(selected ? accentColor.opacity(0.20) : glassFill)
                                        .overlay(
                                            Capsule().strokeBorder(
                                                selected ? accentColor.opacity(0.6) : glassBorder,
                                                lineWidth: 0.8
                                            )
                                        )
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .layoutPriority(1)
                Spacer(minLength: 4)
                Text("api.deepseek.com")
                    .font(.system(size: 11, design: .monospaced))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .truncationMode(.tail)
                    .foregroundStyle(inkTertiary)
            }
            .padding(.horizontal, 2)

            if let keyPage = Self.providerKeyPageURL(forModel: selectedModel) {
                Button {
                    openURL(keyPage)
                } label: {
                    Text(NativeText("去哪里获取？", "Where do I find it?"))
                        .font(.system(size: 12))
                        .underline()
                        .foregroundStyle(inkSecondary)
                        .padding(.horizontal, 4)
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(.isLink)
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            if let apiKeyNotice {
                Text(apiKeyNotice)
                    .font(.system(size: 12))
                    .foregroundStyle(warningInk)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 4)
            }
        }
    }

    private func requestOnboardingCode() {
        let trimmed = phoneNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !authBusy else { return }
        haptic(.medium)
        authBusy = true
        authErrorText = nil
        let startedAt = Date()
        DebugTelemetry.action("onboarding", "otp_request", fields: ["step": step])
        Task {
            defer { authBusy = false }
            do {
                let challenge = try await TonoAccountSession.shared.requestCode(phone: trimmed)
                smsChallenge = challenge
                smsCode = ""
                await TonoAccountSession.shared.clearNotice()
                phoneFieldFocused = false
                codeFieldFocused = true
                DebugTelemetry.result("onboarding", "otp_request", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt))
            } catch {
                authErrorText = error.localizedDescription
                DebugTelemetry.result("onboarding", "otp_request", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription)
            }
        }
    }

    private func performOnboardingSignIn(size: CGSize, fishY: CGFloat) {
        guard let challenge = smsChallenge, !authBusy else { return }
        let code = smsCode.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !code.isEmpty else { return }
        haptic(.medium)
        authBusy = true
        authErrorText = nil
        Task {
            defer { authBusy = false }
            do {
                try await TonoAccountSession.shared.signIn(challenge, code: code)
                phoneNumber = ""
                smsCode = ""
                smsChallenge = nil
                dismissAllFields()
                triggerIgnitionCelebration(size: size, fishY: fishY)
            } catch {
                authErrorText = error.localizedDescription
            }
        }
    }

    private func performOnboardingSignOut() {
        guard !authBusy else { return }
        authBusy = true
        authErrorText = nil
        Task {
            defer { authBusy = false }
            await CloudTaskCenter.shared.accountWillSignOut()
            await TonoAccountSession.shared.signOut()
            await CloudTaskCenter.shared.accountDidSignOut()
            wasIgnited = false
        }
    }

    // MARK: - Step 2: Living Studio (Name + Real Hair + Chromatic Tide)
    private func step2LivingStudio(size: CGSize, fishY: CGFloat) -> some View {
        VStack(spacing: 16) {
            // Direct Borderless Inline Name Editor
            VStack(spacing: 8) {
                TextField(
                    "",
                    text: $botName,
                    prompt: Text(NativeText("给它起个名字", "Name your bot")).foregroundColor(inkTertiary)
                )
                .font(.system(size: 30, weight: .bold))
                .tracking(-0.8)
                .multilineTextAlignment(.center)
                .foregroundStyle(inkPrimary)
                .tint(accentColor)
                .focused($nameFieldFocused)

                Capsule()
                    .fill(
                        LinearGradient(
                            colors: [.clear, accentColor, .clear],
                            startPoint: .leading,
                            endPoint: .trailing
                        )
                    )
                    .frame(width: nameFieldFocused ? 140 : 76, height: 2)
                    .animation(.spring(response: 0.35, dampingFraction: 0.8), value: nameFieldFocused)

                HStack(spacing: 8) {
                    ForEach(namePresets, id: \.self) { preset in
                        let active = botName.trimmingCharacters(in: .whitespacesAndNewlines) == preset
                        Button {
                            haptic(.light)
                            botName = preset
                            nameFieldFocused = false
                            bounceFishHappy()
                        } label: {
                            Text(preset)
                                .font(.system(size: 12.5, weight: active ? .semibold : .medium))
                                .foregroundStyle(active ? inkPrimary : inkSecondary)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(
                                    Capsule()
                                        .fill(active ? accentColor.opacity(0.18) : glassFill)
                                        .overlay(
                                            Capsule().strokeBorder(
                                                active ? accentColor.opacity(0.55) : glassBorder,
                                                lineWidth: 0.8
                                            )
                                        )
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.top, 2)
            }

            // Liquid Glass Studio Dock (collapses while typing name so keyboard never overlaps fish)
            if !nameFieldFocused {
                VStack(spacing: 14) {
                // 4 Real Hairstyles
                HStack(spacing: 6) {
                    ForEach(BotFishHairstyle.allCases, id: \.self) { style in
                        let selected = appearance.hairstyle == style
                        Button {
                            haptic(.light)
                            appearance.hairstyle = style
                            bounceFishHappy()
                            fxEngine.spawnSparks(at: CGPoint(x: size.width * 0.5, y: fishY), count: 12)
                        } label: {
                            Text(shortHairLabel(style))
                                .font(.system(size: 13, weight: selected ? .semibold : .medium))
                                .foregroundStyle(selected ? inkPrimary : inkSecondary)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 9)
                                .background(
                                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                                        .fill(selected ? (isDark ? Color.white.opacity(0.12) : Color.white.opacity(0.92)) : Color.white.opacity(0.001))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                                .strokeBorder(selected ? glassBorder : Color.clear, lineWidth: 0.8)
                                        )
                                )
                                .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                        }
                        .buttonStyle(.plain)
                        .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                    }
                }

                // 2-Row Centered Exact-Swatch Orb Grid (all 15 BotFishColors visible, zero clipping)
                VStack(spacing: 10) {
                    HStack(spacing: 5) {
                        ForEach(Array(orderedColors.prefix(8)), id: \.self) { fishColor in
                            colorOrbButton(fishColor, size: size, fishY: fishY)
                        }
                    }
                    HStack(spacing: 5) {
                        ForEach(Array(orderedColors.dropFirst(8)), id: \.self) { fishColor in
                            colorOrbButton(fishColor, size: size, fishY: fishY)
                        }
                    }
                }
                .padding(.vertical, 4)
            }
            .padding(14)
            .background(
                RoundedRectangle(cornerRadius: 26, style: .continuous)
                    .fill(glassFill)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 26, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 26, style: .continuous)
                            .strokeBorder(
                                LinearGradient(
                                    colors: [glassTopHighlight, glassBorder],
                                    startPoint: .top,
                                    endPoint: .bottom
                                ),
                                lineWidth: 0.9
                            )
                    )
                    .shadow(color: Color.black.opacity(isDark ? 0.45 : 0.10), radius: 24, y: 12)
            )
            .transition(.opacity.combined(with: .move(edge: .bottom)))
            }

            primaryCTA(title: NativeText("下一步", "Next")) {
                haptic(.medium)
                nameFieldFocused = false
                customizedBot = true
                Task { await persistBotCustomization() }
                withAnimation(.spring(response: 0.56, dampingFraction: 0.84)) {
                    step = 3
                }
            }
            .padding(.top, 4)
        }
    }

    // MARK: - Step 3: Spatial Constellation Connectors
    private func step3Constellation(size: CGSize, fishY: CGFloat) -> some View {
        VStack(spacing: 18) {
            VStack(spacing: 8) {
                eyebrowBadge("LOCAL CAPABILITIES")
                Text(NativeText("连接手机能力", "Connect Capabilities"))
                    .font(.system(size: 28, weight: .bold))
                    .tracking(-0.7)
                    .foregroundStyle(inkPrimary)
                Text(NativeText("按需点亮节点，随时可在设置里开关。", "Toggle nodes on demand; change anytime in Settings."))
                    .font(.system(size: 14.5))
                    .foregroundStyle(inkSecondary)
            }
            .multilineTextAlignment(.center)

            HStack(spacing: 10) {
                constellationNode(
                    index: 0,
                    title: NativeText("日历提醒", "Calendar"),
                    icon: "calendar",
                    isOn: calendarOn,
                    isDenied: calendarDenied
                ) {
                    Task { await requestCalendarAndReminders(size: size, fishY: fishY) }
                }
                constellationNode(
                    index: 1,
                    title: NativeText("消息通知", "Alerts"),
                    icon: "bell.badge",
                    isOn: notificationsOn,
                    isDenied: notificationsDenied
                ) {
                    Task { await requestNotifications(size: size, fishY: fishY) }
                }
                constellationNode(
                    index: 2,
                    title: NativeText("通讯录", "Contacts"),
                    icon: "person.crop.circle",
                    isOn: contactsOn,
                    isDenied: contactsDenied
                ) {
                    Task { await requestContacts(size: size, fishY: fishY) }
                }
            }

            primaryCTA(title: NativeText("唤醒完成", "Complete Awakening")) {
                hapticNotification(.success)
                fxEngine.spawnRipple(at: CGPoint(x: size.width * 0.5, y: fishCenterY(for: 4, height: size.height)), maxRadius: 380)
                fxEngine.spawnSparks(at: CGPoint(x: size.width * 0.5, y: fishCenterY(for: 4, height: size.height)), count: 26)
                bounceFishHappy()
                withAnimation(.spring(response: 0.62, dampingFraction: 0.82)) {
                    step = 4
                }
            }
            .padding(.top, 4)
        }
    }

    private func constellationNode(
        index: Int,
        title: String,
        icon: String,
        isOn: Bool,
        isDenied: Bool,
        action: @escaping () -> Void
    ) -> some View {
        let on = isOn
        return Button(action: action) {
            VStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 15, style: .continuous)
                        .fill(on ? accentColor : (isDark ? Color.white.opacity(0.10) : Color.black.opacity(0.06)))
                        .frame(width: 44, height: 44)
                        .shadow(color: on ? accentColor.opacity(0.65) : .clear, radius: 10, y: 4)
                    Image(systemName: icon)
                        .font(.system(size: 19, weight: .semibold))
                        .foregroundStyle(on ? Color.white : inkSecondary)
                }

                Text(title)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(inkPrimary)
                    .lineLimit(1)

                Text(
                    on
                        ? NativeText("已授权", "Allowed")
                        : (isDenied ? NativeText("去设置开启", "Settings") : NativeText("轻点授权", "Allow"))
                )
                .font(.system(size: 11, weight: on ? .semibold : .regular))
                .foregroundStyle(on ? accentColor : (isDenied ? warningInk : inkTertiary))
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 18)
            .padding(.horizontal, 8)
            .background(
                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .fill(on ? accentColor.opacity(isDark ? 0.14 : 0.10) : glassFill)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .strokeBorder(
                                on ? accentColor.opacity(0.68) : glassBorder,
                                lineWidth: on ? 1.2 : 0.9
                            )
                    )
                    .shadow(color: on ? accentColor.opacity(0.32) : Color.black.opacity(isDark ? 0.42 : 0.08), radius: 18, y: 10)
            )
            .scaleEffect(on ? 1.0 : 0.97)
        }
        .buttonStyle(.plain)
    }

    // MARK: - Step 4: Awakened Ready
    private func step4Ready(size: CGSize, fishY: CGFloat) -> some View {
        let trimmedName = botName.trimmingCharacters(in: .whitespacesAndNewlines)
        let displayName = trimmedName.isEmpty ? BotProfile.defaultMainName : trimmedName
        let isConnected = isSignedIn || isKeyValid
        let statusDotColor = isConnected ? successInk : warningInk

        return VStack(spacing: 14) {
            HStack(spacing: 8) {
                Circle()
                    .fill(statusDotColor)
                    .frame(width: 8, height: 8)
                    .shadow(color: statusDotColor.opacity(isConnected ? 0.9 : 0.45), radius: 6)
                Text(
                    isSignedIn
                        ? NativeText("Tono 账号 · 已登录", "Tono Account · Signed In")
                        : (isKeyValid
                            ? "DeepSeek · \(selectedModel) \(NativeText("已连接", "Ready"))"
                            : NativeText("待登录或配置密钥", "Not connected yet"))
                )
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(inkPrimary)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            .background(
                Capsule()
                    .fill(isConnected ? accentColor.opacity(0.14) : statusDotColor.opacity(0.12))
                    .overlay(
                        Capsule().strokeBorder(
                            isConnected ? accentColor.opacity(0.45) : statusDotColor.opacity(0.42),
                            lineWidth: 0.9
                        )
                    )
            )

            Text(NativeText("你好，我是\(displayName)", "Hi, I'm \(displayName)"))
                .font(.system(size: 34, weight: .bold))
                .tracking(-0.9)
                .multilineTextAlignment(.center)
                .foregroundStyle(inkPrimary)

            Text(
                isConnected
                    ? NativeText("一切就绪，随时可以开始你的第一句对话。", "Everything is ready for your first conversation.")
                    : NativeText("稍后可在设置中登录或配置密钥，现在也可以先体验界面。", "Sign in or add an API key anytime in Settings.")
            )
                .font(.system(size: 15))
                .multilineTextAlignment(.center)
                .foregroundStyle(inkSecondary)

            HStack(spacing: 8) {
                if calendarOn { readyChip("✦ " + NativeText("日历提醒", "Calendar")) }
                if notificationsOn { readyChip("✦ " + NativeText("消息通知", "Alerts")) }
                if contactsOn { readyChip("✦ " + NativeText("通讯录", "Contacts")) }
            }
            .padding(.top, 2)
            .padding(.bottom, 12)

            VStack(spacing: 10) {
                primaryCTA(title: NativeText("开始对话", "Start Chatting")) {
                    haptic(.medium)
                    finishAndDismiss()
                }

                if !isFirstRun {
                    Button {
                        haptic(.light)
                        withAnimation(.spring(response: 0.56, dampingFraction: 0.84)) {
                            step = 0
                        }
                    } label: {
                        Text(NativeText("重新体验一遍", "Replay Onboarding"))
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(inkSecondary)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    // MARK: - Shared UI Components
    private func eyebrowBadge(_ text: String) -> some View {
        HStack(spacing: 6) {
            Circle()
                .fill(accentColor)
                .frame(width: 6, height: 6)
                .shadow(color: accentColor.opacity(0.9), radius: 5)
            Text(text)
                .font(.system(size: 11, weight: .semibold))
                .tracking(1.6)
                .foregroundStyle(accentColor)
        }
    }

    private func readyChip(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 12, weight: .medium))
            .foregroundStyle(inkSecondary)
            .padding(.horizontal, 11)
            .padding(.vertical, 6)
            .background(
                Capsule()
                    .fill(glassFill)
                    .overlay(Capsule().strokeBorder(glassBorder, lineWidth: 0.8))
            )
    }

    private func primaryCTA(
        title: String,
        icon: String? = nil,
        enabled: Bool = true,
        action: @escaping () -> Void
    ) -> some View {
        let activeFill = isDark ? Color.white : Color(red: 0.047, green: 0.063, blue: 0.090)
        let disabledFill = isDark ? Color.white.opacity(0.16) : Color.black.opacity(0.12)
        let activeInk = isDark ? Color(red: 0.03, green: 0.04, blue: 0.06) : Color.white
        let disabledInk = isDark ? Color.white.opacity(0.55) : Color(red: 0.047, green: 0.063, blue: 0.090).opacity(0.56)

        return Button(action: action) {
            HStack(spacing: 8) {
                Text(title)
                    .font(.system(size: 16.5, weight: .semibold))
                if let icon {
                    Image(systemName: icon)
                        .font(.system(size: 15, weight: .semibold))
                }
            }
            .foregroundStyle(enabled ? activeInk : disabledInk)
            .frame(maxWidth: .infinity)
            .frame(height: 56)
            .background(
                Capsule()
                    .fill(enabled ? activeFill : disabledFill)
                    .shadow(color: enabled ? accentColor.opacity(0.35) : .clear, radius: 18, y: 8)
            )
            .contentShape(Capsule())
        }
        .disabled(!enabled)
        .buttonStyle(.plain)
        .contentShape(Capsule())
    }

    // MARK: - Color Swatch Orb + Real System Permission Requests
    private func colorOrbButton(_ fishColor: BotFishColor, size: CGSize, fishY: CGFloat) -> some View {
        let selected = appearance.color == fishColor
        let swatch = Self.swatchColor(for: fishColor)
        return Button {
            haptic(.medium)
            appearance.color = fishColor
            bounceFishHappy()
            fxEngine.spawnRipple(at: CGPoint(x: size.width * 0.5, y: fishY), maxRadius: 310)
        } label: {
            ZStack {
                Circle()
                    .fill(swatch)
                    .overlay(
                        Circle()
                            .fill(
                                RadialGradient(
                                    colors: [Color.white.opacity(fishColor == .black ? 0.28 : 0.42), .clear],
                                    center: UnitPoint(x: 0.30, y: 0.25),
                                    startRadius: 0,
                                    endRadius: 15
                                )
                            )
                    )
                    .overlay(
                        Circle()
                            .strokeBorder(
                                fishColor == .black
                                    ? Color.white.opacity(0.32)
                                    : (fishColor == .white ? Color.black.opacity(0.18) : Color.clear),
                                lineWidth: 0.8
                            )
                    )
                    .frame(width: 26, height: 26)

                if selected {
                    Circle()
                        .strokeBorder(isDark ? Color.white : inkPrimary, lineWidth: 2.0)
                        .frame(width: 33, height: 33)
                        .shadow(color: swatch.opacity(0.7), radius: 5)
                }
            }
            .frame(width: 34, height: 34)
            .contentShape(Circle())
            .animation(.spring(response: 0.28, dampingFraction: 0.72), value: selected)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(fishColor.displayName)
    }

    @MainActor
    private func refreshSystemPermissionStates(
        detectNewlyGranted: Bool = false,
        compareAgainstPreSettings: Bool = false
    ) async {
        let prevCal = compareAgainstPreSettings ? preSettingsCalendar : calendarOn
        let prevNotif = compareAgainstPreSettings ? preSettingsNotifications : notificationsOn
        let prevContacts = compareAgainstPreSettings ? preSettingsContacts : contactsOn

        let calStatus = EKEventStore.authorizationStatus(for: .event)
        let newCalOn = (calStatus == .fullAccess || calStatus == .writeOnly)
        calendarOn = newCalOn
        calendarDenied = (calStatus == .denied || calStatus == .restricted)

        let notifSettings = await UNUserNotificationCenter.current().notificationSettings()
        let newNotifOn = (notifSettings.authorizationStatus == .authorized || notifSettings.authorizationStatus == .provisional)
        notificationsOn = newNotifOn
        notificationsDenied = (notifSettings.authorizationStatus == .denied)

        let contactStatus = CNContactStore.authorizationStatus(for: .contacts)
        let newContactsOn: Bool
        if #available(iOS 18.0, *) {
            newContactsOn = (contactStatus == .authorized || contactStatus == .limited)
        } else {
            newContactsOn = (contactStatus == .authorized)
        }
        contactsOn = newContactsOn
        contactsDenied = (contactStatus == .denied || contactStatus == .restricted)

        if detectNewlyGranted {
            let size = lastViewportSize.width > 0 ? lastViewportSize : UIScreen.main.bounds.size
            let fishY = fishCenterY(for: step, height: size.height, keyboardActive: isKeyboardActive)
            if !prevCal && newCalOn { fireNodePulse(index: 0, size: size, fishY: fishY) }
            if !prevNotif && newNotifOn { fireNodePulse(index: 1, size: size, fishY: fishY) }
            if !prevContacts && newContactsOn { fireNodePulse(index: 2, size: size, fishY: fishY) }
        }
    }

    @MainActor
    private func requestCalendarAndReminders(size: CGSize, fishY: CGFloat) async {
        haptic(.medium)
        let status = EKEventStore.authorizationStatus(for: .event)
        if status == .denied || status == .restricted {
            openSystemSettings()
            return
        }
        let store = EKEventStore()
        let calGranted = (try? await store.requestFullAccessToEvents()) ?? false
        _ = try? await store.requestFullAccessToReminders()
        await refreshSystemPermissionStates()
        if calGranted || calendarOn {
            fireNodePulse(index: 0, size: size, fishY: fishY)
        }
    }

    @MainActor
    private func requestNotifications(size: CGSize, fishY: CGFloat) async {
        haptic(.medium)
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        if settings.authorizationStatus == .denied {
            openSystemSettings()
            return
        }
        let granted = (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound])) ?? false
        await refreshSystemPermissionStates()
        if granted || notificationsOn {
            fireNodePulse(index: 1, size: size, fishY: fishY)
        }
    }

    @MainActor
    private func requestContacts(size: CGSize, fishY: CGFloat) async {
        haptic(.medium)
        let status = CNContactStore.authorizationStatus(for: .contacts)
        if status == .denied || status == .restricted {
            openSystemSettings()
            return
        }
        let store = CNContactStore()
        let granted: Bool = await withCheckedContinuation { continuation in
            store.requestAccess(for: .contacts) { ok, _ in
                continuation.resume(returning: ok)
            }
        }
        await refreshSystemPermissionStates()
        if granted || contactsOn {
            fireNodePulse(index: 2, size: size, fishY: fishY)
        }
    }

    @MainActor
    private func fireNodePulse(index: Int, size: CGSize, fishY: CGFloat) {
        hapticNotification(.success)
        fxEngine.spawnBeamPulse(nodeIndex: index)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.36) {
            bounceFishHappy()
            fxEngine.spawnRipple(at: CGPoint(x: size.width * 0.5, y: fishY), maxRadius: 195)
        }
    }

    @MainActor
    private func openSystemSettings() {
        // Persist & flush current onboarding step + pre-Settings permission flags
        // BEFORE leaving for iOS Settings, because toggling Calendar/Contacts in
        // Settings triggers a TCC SIGKILL and restarts the app on return.
        preSettingsCalendar = calendarOn
        preSettingsNotifications = notificationsOn
        preSettingsContacts = contactsOn
        persistResumeState(awaitingSettingsReturn: true, flushImmediately: true)
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    private static func swatchColor(for fishColor: BotFishColor) -> Color {
        let hex = fishColor.hex.trimmingCharacters(in: CharacterSet(charactersIn: "#"))
        var value: UInt64 = 0
        guard Scanner(string: hex).scanHexInt64(&value) else {
            return color(for: fishColor)
        }
        let r = Double((value >> 16) & 0xFF) / 255.0
        let g = Double((value >> 8) & 0xFF) / 255.0
        let b = Double(value & 0xFF) / 255.0
        return Color(red: r, green: g, blue: b)
    }

    // MARK: - Choreography & Actions
    private func fishCenterY(for step: Int, height: CGFloat, keyboardActive: Bool = false) -> CGFloat {
        if keyboardActive {
            switch step {
            case 1: return max(112, height * 0.22)
            case 2: return max(124, height * 0.26)
            default: break
            }
        }
        switch step {
        case 0: return height * 0.34
        case 1: return height * 0.25
        case 2: return height * 0.26
        case 3: return height * 0.27
        default: return height * 0.34
        }
    }

    private func fishScale(for step: Int, keyboardActive: Bool = false) -> CGFloat {
        if keyboardActive {
            switch step {
            case 1: return 0.52
            case 2: return 0.62
            default: break
            }
        }
        switch step {
        case 0: return 1.08
        case 1: return 0.78
        case 2: return 0.94
        case 3: return 0.74
        default: return 1.08
        }
    }

    private func handleKeyUpdated(size: CGSize, fishY: CGFloat) {
        if isKeyValid {
            if !wasIgnited {
                triggerIgnitionCelebration(size: size, fishY: fishY)
            }
        } else {
            wasIgnited = false
        }
    }

    private func triggerIgnitionCelebration(size: CGSize, fishY: CGFloat? = nil) {
        let resolvedSize = size.width > 0 ? size : UIScreen.main.bounds.size
        let resolvedY = fishY ?? fishCenterY(for: step, height: resolvedSize.height, keyboardActive: isKeyboardActive)
        wasIgnited = true
        hapticNotification(.success)
        fxEngine.triggerIgnitionStream(
            fromY: resolvedSize.height * 0.62,
            to: CGPoint(x: resolvedSize.width * 0.5, y: resolvedY),
            width: resolvedSize.width
        )
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.34) {
            bounceFishHappy()
            fxEngine.spawnRipple(at: CGPoint(x: resolvedSize.width * 0.5, y: resolvedY), maxRadius: 340)
            fxEngine.spawnSparks(at: CGPoint(x: resolvedSize.width * 0.5, y: resolvedY), count: 22)
        }
    }

    private func pokeFish(at point: CGPoint) {
        haptic(.medium)
        pokeCount += 1
        fishPoked = true
        fxEngine.spawnRipple(at: point, maxRadius: 220)
        fxEngine.spawnSparks(at: point, count: 14)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.26) {
            fishPoked = false
        }
    }

    private func bounceFishHappy() {
        fishBounce = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.30) {
            fishBounce = false
        }
    }

    private func shortHairLabel(_ style: BotFishHairstyle) -> String {
        switch style {
        case .long: return NativeText("长发", "Long")
        case .bob: return NativeText("短发", "Bob")
        case .twinTail: return NativeText("双马尾", "Twins")
        case .sideBraid: return NativeText("侧麻花", "Braid")
        }
    }

    private func haptic(_ style: UIImpactFeedbackGenerator.FeedbackStyle) {
        let gen = UIImpactFeedbackGenerator(style: style)
        gen.prepare()
        gen.impactOccurred()
    }

    private func hapticNotification(_ type: UINotificationFeedbackGenerator.FeedbackType) {
        let gen = UINotificationFeedbackGenerator()
        gen.prepare()
        gen.notificationOccurred(type)
    }

    // MARK: - Color Mapping
    private static func color(for fishColor: BotFishColor) -> Color {
        switch fishColor {
        case .blue: return Color(red: 0.22, green: 0.74, blue: 0.97)
        case .teal: return Color(red: 0.18, green: 0.83, blue: 0.75)
        case .purple: return Color(red: 0.65, green: 0.55, blue: 0.98)
        case .magenta: return Color(red: 0.98, green: 0.44, blue: 0.52)
        case .orange: return Color(red: 0.98, green: 0.57, blue: 0.24)
        case .amber: return Color(red: 0.98, green: 0.75, blue: 0.14)
        case .green: return Color(red: 0.20, green: 0.83, blue: 0.60)
        case .sky: return Color(red: 0.49, green: 0.82, blue: 0.91)
        case .red: return Color(red: 0.96, green: 0.25, blue: 0.37)
        case .peach: return Color(red: 0.95, green: 0.71, blue: 0.64)
        case .silver: return Color(red: 0.80, green: 0.84, blue: 0.88)
        case .white: return Color(red: 0.92, green: 0.94, blue: 0.98)
        case .brown: return Color(red: 0.72, green: 0.52, blue: 0.34)
        case .gray: return Color(red: 0.58, green: 0.62, blue: 0.68)
        case .black: return Color(red: 0.45, green: 0.50, blue: 0.62)
        }
    }

    private static func secondaryColor(for fishColor: BotFishColor) -> Color {
        switch fishColor {
        case .blue: return Color(red: 0.39, green: 0.40, blue: 0.95)
        case .teal: return Color(red: 0.05, green: 0.65, blue: 0.91)
        case .purple: return Color(red: 0.93, green: 0.28, blue: 0.60)
        case .magenta: return Color(red: 0.96, green: 0.45, blue: 0.71)
        case .orange: return Color(red: 0.96, green: 0.25, blue: 0.37)
        case .amber: return Color(red: 0.98, green: 0.45, blue: 0.09)
        case .green: return Color(red: 0.08, green: 0.72, blue: 0.65)
        case .sky: return Color(red: 0.38, green: 0.45, blue: 0.95)
        case .red: return Color(red: 0.66, green: 0.33, blue: 0.97)
        case .peach: return Color(red: 0.98, green: 0.44, blue: 0.52)
        default: return Color(red: 0.22, green: 0.74, blue: 0.97)
        }
    }
}

// MARK: - Restrained Step-3 Constellation Beam Engine

private final class SpatialFXEngine {
    struct BeamPulse {
        var nodeIndex: Int
        var progress: CGFloat
    }

    private var beamPulses: [BeamPulse] = []
    private var lastTick: TimeInterval = 0

    func spawnRipple(at point: CGPoint, maxRadius: CGFloat) {}
    func spawnSparks(at point: CGPoint, count: Int) {}
    func triggerIgnitionStream(fromY: CGFloat, to target: CGPoint, width: CGFloat) {}

    func spawnBeamPulse(nodeIndex: Int) {
        beamPulses.append(BeamPulse(nodeIndex: nodeIndex, progress: 0))
    }

    func step(now: TimeInterval) {
        let dt = lastTick == 0 ? 1.0 / 60.0 : min(0.05, max(0.001, now - lastTick))
        lastTick = now
        let scale = CGFloat(dt * 60.0)

        for i in beamPulses.indices.reversed() {
            beamPulses[i].progress += 0.032 * scale
            if beamPulses[i].progress >= 1.0 {
                beamPulses.remove(at: i)
            }
        }
    }

    func drawConstellationBeams(
        in ctx: inout GraphicsContext,
        size: CGSize,
        now: TimeInterval,
        fishCenter: CGPoint,
        accent: Color,
        connectorStates: [Bool]
    ) {
        let t = now
        let hub = CGPoint(x: size.width * 0.5, y: fishCenter.y + 30)
        let nodeY = size.height - 238
        let nodeXs: [CGFloat] = [size.width * 0.20, size.width * 0.50, size.width * 0.80]

        for idx in 0..<3 {
            let start = CGPoint(x: nodeXs[idx], y: nodeY)
            let cp = CGPoint(
                x: (hub.x + start.x) * 0.5 + (idx == 0 ? -24 : idx == 2 ? 24 : 0),
                y: (hub.y + start.y) * 0.5 - 26
            )
            let on = idx < connectorStates.count ? connectorStates[idx] : false

            var curve = Path()
            curve.move(to: start)
            curve.addQuadCurve(to: hub, control: cp)
            ctx.stroke(
                curve,
                with: .color(on ? accent.opacity(0.38) : Color.gray.opacity(0.16)),
                lineWidth: on ? 1.6 : 0.9
            )

            if on {
                let p = CGFloat((t * 0.36 + Double(idx) * 0.33).truncatingRemainder(dividingBy: 1.0))
                let pt = quadPoint(start: start, control: cp, end: hub, t: p)
                let r: CGFloat = 6.5
                let rect = CGRect(x: pt.x - r, y: pt.y - r, width: r * 2, height: r * 2)
                ctx.fill(
                    Path(ellipseIn: rect),
                    with: .radialGradient(
                        Gradient(colors: [accent.opacity(0.9), accent.opacity(0)]),
                        center: pt,
                        startRadius: 0,
                        endRadius: r
                    )
                )
            }
        }

        for pulse in beamPulses where pulse.nodeIndex < 3 {
            let start = CGPoint(x: nodeXs[pulse.nodeIndex], y: nodeY)
            let cp = CGPoint(
                x: (hub.x + start.x) * 0.5 + (pulse.nodeIndex == 0 ? -24 : pulse.nodeIndex == 2 ? 24 : 0),
                y: (hub.y + start.y) * 0.5 - 26
            )
            let pt = quadPoint(start: start, control: cp, end: hub, t: pulse.progress)
            let r: CGFloat = 14
            let rect = CGRect(x: pt.x - r, y: pt.y - r, width: r * 2, height: r * 2)
            ctx.fill(
                Path(ellipseIn: rect),
                with: .radialGradient(
                    Gradient(stops: [
                        .init(color: Color.white, location: 0.0),
                        .init(color: accent.opacity(0.92), location: 0.4),
                        .init(color: accent.opacity(0.0), location: 1.0)
                    ]),
                    center: pt,
                    startRadius: 0,
                    endRadius: r
                )
            )
        }
    }

    private func quadPoint(start: CGPoint, control: CGPoint, end: CGPoint, t: CGFloat) -> CGPoint {
        let u = 1.0 - t
        let x = u * u * start.x + 2 * u * t * control.x + t * t * end.x
        let y = u * u * start.y + 2 * u * t * control.y + t * t * end.y
        return CGPoint(x: x, y: y)
    }
}
