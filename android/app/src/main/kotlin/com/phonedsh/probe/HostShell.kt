// The host shell: drawer, page stack, back gesture and the Web surface container.
// SPDX-License-Identifier: MIT
//
// Spec: `spec/ui/v1/README.md` §1 (the 入口 column: 抽屉「工作文件夹」、
// 设置 › 定时任务、页头 `⋯`、设置首行/设置内、页头运行状态点、引擎就绪时的默认面),
// §2 (`back-gesture` in §5: the stack pops one level per gesture) and §3.1 (a page
// is a pure function of facts and local state; nothing here reads the engine for
// a page).
//
// This file owns the three things a page library cannot own:
//
//   * the page stack ([PdshNavState]) and the system back gesture;
//   * the drawer and the page-header entries §1 names;
//   * the engine's one WebView as the Web surface's `surface` slot — the engine
//     owns the instance, this app only attaches it and never creates a second.
//
// Facts come from [ProbeEngineViewModel.navFacts]; every field the host could
// not read stays unknown inside that snapshot, so no page here shows a value the
// host did not measure. Write gestures reach [handleHostAction], which logs the
// handoff and performs only the actions this host really owns (engine stop and
// engine start).
//
// The one deliberate deviation from §1 is recorded at [HostShell]: the Web
// surface is the engine-ready default face only when the launch asks for it
// (`pdsh.face.web`), because the demo acceptance taps 跑一轮 on the native face
// after the worker is ready.
//
// Product launches land on ChatPage. The PR22 session drawer overlays that
// conversation and reads App-owned chat records; the diagnostic probe remains an
// explicit launch face (`--ez pdsh.face.probe true`).
package com.phonedsh.probe

import com.phonedsh.dsh.localexec.UbuntuApproval
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import android.view.View
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import com.phonedsh.ui.bot.state.BotInfoModelState
import com.phonedsh.ui.bot.state.BotInfoIntent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.foundation.verticalScroll
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.runtime.rememberCoroutineScope
import com.phonedsh.engine.ChannelStatus
import com.phonedsh.engine.EngineState
import com.phonedsh.engine.HandshakeSummary
import com.phonedsh.engine.KernelVerdict
import com.phonedsh.platform.EngineHostState
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.nav.BackCoordinator
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.nav.SettingsWrite
import com.phonedsh.ui.nav.PdshNavFacts
import com.phonedsh.ui.nav.PdshNavHost
import com.phonedsh.ui.nav.HomeDrawer
import com.phonedsh.ui.nav.HomeDrawerFacts
import com.phonedsh.ui.nav.HomeDrawerFolder
import com.phonedsh.ui.nav.HomeDrawerSession
import com.phonedsh.ui.nav.HomeDrawerEngineState
import com.phonedsh.ui.nav.HomeDrawerArchiveResult
import com.phonedsh.ui.nav.HomeDrawerArchiveRequest
import com.phonedsh.ui.nav.rememberHomeDrawerUiState
import com.phonedsh.ui.nav.PdshNavState
import com.phonedsh.ui.nav.PdshRoute
import com.phonedsh.ui.nav.HomeTab
import com.phonedsh.ui.nav.HomeTabBar
import com.phonedsh.ui.nav.PushBackState
import com.phonedsh.ui.nav.PushOverlay
import com.phonedsh.ui.nav.selectedHomeTab
import com.phonedsh.ui.nav.confirms
import com.phonedsh.ui.sheet.SheetBackHost
import com.phonedsh.ui.theme.generated.TokenBackLayer
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.AgentPresetActions
import com.phonedsh.ui.page.PhoneCapability
import com.phonedsh.ui.page.ProviderDraft
import com.phonedsh.ui.page.ProviderKeyStatus
import com.phonedsh.ui.page.BusyEnterMode
import com.phonedsh.ui.page.SettingsPreferenceChoice
import com.phonedsh.ui.page.SettingsScreenState
import com.phonedsh.ui.page.WorkbenchSection
import com.phonedsh.ui.page.ShellRun
import com.phonedsh.ui.page.ConnectedComputerUiState
import com.phonedsh.ui.page.PCPairingUiState
import com.phonedsh.ui.page.PcDrawerBackend
import com.phonedsh.ui.page.PcDrawerUiState
import com.phonedsh.probe.pc.PcBackend
import com.phonedsh.probe.pc.PcCameraAvailability
import com.phonedsh.probe.pc.PcQrScanner
import com.phonedsh.probe.pc.PcWorkspaceController
import com.phonedsh.probe.pc.PcWorkspaceState
import com.phonedsh.probe.pc.cancelPcPairing
import com.phonedsh.probe.pc.connectionScreenOpened
import com.phonedsh.probe.pc.finishPcPairing
import com.phonedsh.probe.pc.pairWithPcCode
import com.phonedsh.probe.pc.pairWithPcLink
import com.phonedsh.probe.pc.pairWithPcQr
import com.phonedsh.probe.pc.retryPcPairing
import com.phonedsh.probe.pc.retryPcRoster
import com.phonedsh.probe.pc.selectPcBackend
import com.phonedsh.probe.pc.startPcScan
import com.phonedsh.probe.pc.toConnectedComputerUiState
import com.phonedsh.probe.pc.PcNewSessionOutcome
import com.phonedsh.probe.pc.toPcDrawerUiState
import com.phonedsh.probe.pc.toPcPairingUiState
import com.phonedsh.probe.pc.toPcSettingsValue
import com.phonedsh.probe.pc.unpairPc
import com.phonedsh.ui.page.PcSessionHistoryUiState
import com.phonedsh.ui.theme.PdshTheme
import com.phonedsh.ui.theme.PdshThemeValues
import com.phonedsh.ui.theme.UiTypePreferences
import com.phonedsh.ui.state.ChatScreenState
import com.phonedsh.ui.state.StateRequestId
import java.util.UUID

/** Lifecycle of the async Bot runtime so cold start and failure are never conflated. */
internal enum class BotPlatformStatus {
    LOADING,
    READY,
    UNAVAILABLE,
}

/** Keep the Bot tab visible while loading or ready; hide it only when Bot init failed/unavailable. */
internal fun shouldShowBotTab(
    hasBotPlatform: Boolean,
    status: BotPlatformStatus,
): Boolean = hasBotPlatform || status == BotPlatformStatus.LOADING

/**
 * Whether the live animated IME inset currently exceeds [HomeTabBar]'s own height
 * (`tabBarHeight + navigationBars.bottom`) and must therefore hide the tab bar
 * (BUG-AND-716).
 *
 * `WindowInsets.isImeVisible` flips to `false` at the *start* of Android 11+'s
 * dismiss animation while `WindowInsets.ime` is still ~300dp, mounting
 * `HomeTabBar` beneath the still-descending keyboard and flashing the composer
 * upward by the tab-bar height. Gating on the live bottom height (`imeBottomPx`)
 * against `tabBarTotalHeightPx` — paired with `consumeWindowInsets` for that same
 * height when `HomeTabBar` is shown — keeps the composer's bottom edge continuous
 * across every frame of both open and dismiss animations.
 */
internal fun isHostImeHidingTabBar(
    imeBottomPx: Int,
    tabBarTotalHeightPx: Int,
): Boolean = imeBottomPx > tabBarTotalHeightPx.coerceAtLeast(0)

/** Show a lightweight Bot loading surface while Bot initializes instead of flashing DSH ChatPage. */
internal fun shouldShowBotLoadingPlaceholder(
    selectedTab: HomeTab,
    currentRoute: PdshRoute,
    hasBotPlatform: Boolean,
    status: BotPlatformStatus,
): Boolean = selectedTab == HomeTab.BOT &&
    currentRoute == PdshRoute.Chat &&
    !hasBotPlatform &&
    status == BotPlatformStatus.LOADING

/** Never hand HomeTabBar a selection pointing at a hidden Bot tab. */
internal fun resolveHomeTabBarSelection(
    homeTab: HomeTab,
    showBot: Boolean,
): HomeTab = if (!showBot && homeTab == HomeTab.BOT) HomeTab.TASKS else homeTab

/** The installed app opens the real conversation; the diagnostic face is opt-in. */
internal fun initialHostNavState(probeFaceOnLaunch: Boolean): PdshNavState =
    if (probeFaceOnLaunch) PdshNavState(listOf(PdshRoute.Home))
    else PdshNavState(stacks = mapOf(HomeTab.BOT to listOf(PdshRoute.Bot)), selectedTab = HomeTab.BOT)

internal const val PCLINK_INSTALL_COMMAND: String =
    "curl -fsSL https://raw.githubusercontent.com/launsion-boop/phone-dsh/main/pclink/install.sh | bash"

/**
 * How many pages sit above [tab]'s root in [nav].
 *
 * Each tab owns its route stack (`interaction.md` §4 rule 1), so the depth comes
 * from that tab's stack even while another tab is showing. A tab whose root is
 * not on its stack (the diagnostic [PdshRoute.Home] face) counts every route
 * above the stack floor.
 */
internal fun PdshNavState.hostPushDepth(tab: HomeTab): Int = depthOf(tab)

/**
 * Mirrors every tab's depth into the contract's push state.
 *
 * `interaction.md` §4 rule 1 needs a depth for each tab, not only the one on
 * screen: the hidden tabs keep their pages while another tab is selected, so
 * storing only the selected tab would lose them at the next switch. Zero depths
 * are omitted (they read as zero through [PushBackState.depthOf]); overlays and
 * the keyboard flag are not depth and are preserved untouched.
 */
internal fun PushBackState.mirroredTo(nav: PdshNavState, tab: HomeTab = selectedTab): PushBackState {
    val depths = HomeTab.entries.mapNotNull { candidate ->
        val depth = nav.hostPushDepth(candidate)
        if (depth == 0) null else candidate to depth
    }.toMap()
    return copy(selectedTab = tab, stackDepths = depths)
}

/**
 * The host's one navigation value: the route stack and the layered back state.
 *
 * `interaction.md` §4 makes [PushBackState] the authority for the tab bar
 * (rule 4), tab selection (rules 1-2) and layer order (rule 5), while the
 * pages are still rendered from [PdshNavState]. Keeping both halves in one
 * value is what stops the two from drifting: every transition below updates
 * both, and [applyPushState] is the only way a coordinator transition reaches
 * the route stack. A back that the coordinator reports at depth 0 leaves both
 * halves unchanged, so the platform's own exit remains in charge.
 */
internal data class HostBackChain(
    val nav: PdshNavState = productFloor,
    val pushBack: PushBackState = PushBackState(selectedTab = nav.selectedTab),
    val revealedSide: com.phonedsh.ui.nav.PdshRevealSide = com.phonedsh.ui.nav.PdshRevealSide.NONE,
    val meLocalOverlay: com.phonedsh.ui.nav.PdshMeLocalOverlay? = null,
) {
    private companion object {
        /** The product floor; the diagnostic `Home` face is built explicitly. */
        val productFloor: PdshNavState = PdshNavState(listOf(PdshRoute.Chat))
    }

    /** True while a recessed side or drawer overlay layer is present (`interaction.md` §1 rule 9). */
    val drawerOpen: Boolean
        get() = PushOverlay.DRAWER in pushBack.overlays ||
            revealedSide != com.phonedsh.ui.nav.PdshRevealSide.NONE

    /** The selected tab's contract depth; the tab bar reads [PushBackState.tabBarVisible]. */
    val depth: Int get() = pushBack.depth

    /**
     * Push one route and add one level to the selected tab's mirrored depth.
     *
     * Opening `PdshRoute.MeTab` from the root chat screen reveals the recessed
     * right `Me` under-layer (`BUG-AND-736`) instead of pushing a route. Pushing
     * any secondary route (`ModelProvider`, `Bluetooth`, `SettingsMore`, etc.)
     * while `RIGHT` is revealed keeps `RIGHT` (and any active [meLocalOverlay]
     * such as `REMOTE_CONNECTIONS`) remembered and suspends the `DRAWER` back
     * layer so system back pops the secondary page first before returning step
     * by step to the overlay and then recessed `Me`.
     */
    fun push(route: PdshRoute): HostBackChain {
        if (route == PdshRoute.MeTab && nav.current == PdshRoute.Chat) {
            return openSide(com.phonedsh.ui.nav.PdshRevealSide.RIGHT)
        }
        val keptSide = if (revealedSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT) {
            com.phonedsh.ui.nav.PdshRevealSide.RIGHT
        } else {
            com.phonedsh.ui.nav.PdshRevealSide.NONE
        }
        val keptOverlay = if (keptSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT) meLocalOverlay else null
        val next = nav.push(route)
        val tab = next.selectedHomeTab() ?: next.selectedTab
        val mirrored = pushBack.closeOverlay(PushOverlay.DRAWER).mirroredTo(next, tab)
        return copy(nav = next, pushBack = mirrored, revealedSide = keptSide, meLocalOverlay = keptOverlay)
    }

    /** Opens a Level-2 local overlay from recessed `Me` while remembering `RIGHT`. */
    fun openMeLocalOverlay(overlay: com.phonedsh.ui.nav.PdshMeLocalOverlay): HostBackChain {
        val armed = if (pushBack.depth == 0) pushBack.openOverlay(PushOverlay.DRAWER) else pushBack
        return copy(
            revealedSide = com.phonedsh.ui.nav.PdshRevealSide.RIGHT,
            meLocalOverlay = overlay,
            pushBack = armed,
        )
    }

    /** Closes the active Level-2 local overlay and lands back on recessed `Me` (`RIGHT`). */
    fun closeMeLocalOverlay(): HostBackChain {
        val nextSide = if (revealedSide == com.phonedsh.ui.nav.PdshRevealSide.NONE) {
            com.phonedsh.ui.nav.PdshRevealSide.RIGHT
        } else {
            revealedSide
        }
        val armed = if (pushBack.depth == 0) pushBack.openOverlay(PushOverlay.DRAWER) else pushBack
        return copy(revealedSide = nextSide, meLocalOverlay = null, pushBack = armed)
    }

    /** Pushes a direct Level-2 route from recessed `Me`, clearing any prior local overlay. */
    fun pushFromMe(route: PdshRoute): HostBackChain =
        copy(revealedSide = com.phonedsh.ui.nav.PdshRevealSide.RIGHT, meLocalOverlay = null).push(route)

    /**
     * Pushes a Level-3 route (e.g. `MCP`, `SSH`, `AndroidAdb`, `WebSearch`, `Files`)
     * from an active Level-2 `Me` local overlay while preserving [meLocalOverlay] so
     * popping returns to that overlay before returning to `Me`.
     */
    fun pushFromMeOverlay(route: PdshRoute): HostBackChain =
        copy(revealedSide = com.phonedsh.ui.nav.PdshRevealSide.RIGHT).push(route)

    /**
     * Pop one route, mirroring the depth. When returning to depth 0 with a
     * remembered recessed side (`RIGHT`), re-arms `PushOverlay.DRAWER` so the
     * next Android system back smoothly closes the recessed side instead of
     * exiting the app.
     */
    fun pop(): HostBackChain {
        if (!nav.canGoBack) {
            return when {
                meLocalOverlay != null -> closeMeLocalOverlay()
                revealedSide != com.phonedsh.ui.nav.PdshRevealSide.NONE -> closeSide()
                else -> this
            }
        }
        val next = nav.pop()
        val tab = next.selectedHomeTab() ?: next.selectedTab
        val base = pushBack.mirroredTo(next, tab)
        val restored = if (base.depth == 0 && revealedSide != com.phonedsh.ui.nav.PdshRevealSide.NONE) {
            base.openOverlay(PushOverlay.DRAWER)
        } else {
            base
        }
        return copy(nav = next, pushBack = restored)
    }

    /**
     * `interaction.md` §4 rules 1-2: select a tab. A re-tap of the current tab
     * returns this value, so it can never pop to root. `nav.selectHomeTab`
     * restores the target tab's own route stack (rule 1), and the mirror then
     * carries every tab's depth.
     */
    fun selectTab(tab: HomeTab): HostBackChain {
        val selected = pushBack.selectTab(tab)
        if (selected === pushBack) return this
        val next = nav.selectHomeTab(tab)
        return copy(nav = next, pushBack = selected.mirroredTo(next, tab))
    }

    /** Leaves the hidden Bot tab for DSH (TASKS) when the Bot runtime is unavailable. */
    fun fallbackFromUnavailableBot(): HostBackChain =
        if (nav.selectedTab == HomeTab.BOT) selectTab(HomeTab.TASKS) else this

    /**
     * Switches between Bot and DSH primary chat modes from the recessed Me bottom
     * bar (`BUG-AND-735` / `BUG-AND-736`), closing recessed Me and landing directly
     * on the target workspace's chat root.
     */
    fun switchWorkspaceMode(target: HomeTab): HostBackChain {
        val cleaned = if (nav.current == PdshRoute.MeTab && nav.canGoBack) pop() else this
        val closed = cleaned.closeSide()
        val switched = closed.selectTab(target)
        val atRoot = if (switched.nav.current == target.root) {
            switched
        } else {
            switched.resetTo(target.root, tab = target)
        }
        return atRoot.closeSide()
    }

    /**
     * Switches workspace mode from the full-width bottom bar while the left sidebar
     * is open (`BUG-AND-738`): tapping the currently selected mode closes back to
     * chat; tapping the other mode swaps Bot ⇄ DSH in place without closing the sidebar.
     */
    fun switchWorkspaceModeFromSidebar(target: HomeTab): HostBackChain {
        if (target == nav.selectedTab) return closeSide()
        val switched = selectTab(target)
        val atRoot = if (switched.nav.current == target.root) {
            switched
        } else {
            switched.resetTo(target.root, tab = target)
        }
        return atRoot.openSide(com.phonedsh.ui.nav.PdshRevealSide.LEFT)
    }

    /** Reveals the left sidebar or right Me under-layer and arms system back. */
    fun openSide(side: com.phonedsh.ui.nav.PdshRevealSide): HostBackChain {
        if (side == com.phonedsh.ui.nav.PdshRevealSide.NONE) return closeSide()
        val nextBack = if (pushBack.depth == 0) pushBack.openOverlay(PushOverlay.DRAWER) else pushBack
        val nextOverlay = if (side == com.phonedsh.ui.nav.PdshRevealSide.RIGHT) meLocalOverlay else null
        return copy(revealedSide = side, pushBack = nextBack, meLocalOverlay = nextOverlay)
    }

    /** Closes whichever recessed side is open and clears the `DRAWER` back layer. */
    fun closeSide(): HostBackChain = copy(
        revealedSide = com.phonedsh.ui.nav.PdshRevealSide.NONE,
        pushBack = pushBack.closeOverlay(PushOverlay.DRAWER),
        meLocalOverlay = null,
    )

    /** §1 rule 9: open the left sidebar under-layer; the page stack is untouched. */
    fun openDrawer(): HostBackChain = openSide(com.phonedsh.ui.nav.PdshRevealSide.LEFT)

    /** Close the open recessed side / drawer overlay. */
    fun closeDrawer(): HostBackChain = closeSide()

    fun navigateFromDrawer(route: PdshRoute): HostBackChain = when {
        route == PdshRoute.MeTab && nav.current == PdshRoute.Chat ->
            openSide(com.phonedsh.ui.nav.PdshRevealSide.RIGHT)
        revealedSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT ->
            push(route)
        else ->
            closeSide().push(route)
    }

    /** §4 rule 4: the keyboard hides the bar without touching the stack. */
    fun withKeyboard(visible: Boolean): HostBackChain =
        copy(pushBack = pushBack.withKeyboardVisible(visible))

    /**
     * Return to a single-route floor (`Home` or `Chat`) and drop every overlay.
     */
    fun resetTo(route: PdshRoute, tab: HomeTab = HomeTab.TASKS): HostBackChain = copy(
        nav = PdshNavState(stacks = mapOf(tab to listOf(route)), selectedTab = tab),
        pushBack = pushBack.copy(selectedTab = tab, stackDepths = emptyMap(), overlays = emptyList()),
        revealedSide = com.phonedsh.ui.nav.PdshRevealSide.NONE,
        meLocalOverlay = null,
    )

    /**
     * Apply one [BackCoordinator] transition.
     *
     * The coordinator consumes exactly one layer (`interaction.md` §4 rule 5).
     * A stack pop must also pop the route it names; an overlay close closes any
     * active Level-2 [meLocalOverlay] first before closing the revealed recessed
     * side, without touching the route stack.
     */
    fun applyPushState(next: PushBackState): HostBackChain {
        val pops = (pushBack.depth - next.depth).coerceAtLeast(0)
        val drawerConsumed = (PushOverlay.DRAWER in pushBack.overlays) &&
            (PushOverlay.DRAWER !in next.overlays)
        var nextNav = nav
        repeat(pops) { nextNav = nextNav.pop() }
        // A pop that lands on a tab root names that tab; a pop that lands on a
        // pushed page keeps the tab the person selected.
        val tab = if (pops > 0) nextNav.selectedHomeTab() ?: next.selectedTab else next.selectedTab
        if (drawerConsumed && pops == 0 && meLocalOverlay != null) {
            return copy(
                nav = nextNav,
                pushBack = next.mirroredTo(nextNav, tab).openOverlay(PushOverlay.DRAWER),
                revealedSide = com.phonedsh.ui.nav.PdshRevealSide.RIGHT,
                meLocalOverlay = null,
            )
        }
        val nextSide = if (drawerConsumed && pops == 0) {
            com.phonedsh.ui.nav.PdshRevealSide.NONE
        } else {
            revealedSide
        }
        val nextOverlay = if (nextSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT) meLocalOverlay else null
        val mirrored = next.mirroredTo(nextNav, tab)
        val finalPushBack = if (pops > 0 && mirrored.depth == 0 && nextSide != com.phonedsh.ui.nav.PdshRevealSide.NONE) {
            mirrored.openOverlay(PushOverlay.DRAWER)
        } else {
            mirrored
        }
        return copy(nav = nextNav, pushBack = finalPushBack, revealedSide = nextSide, meLocalOverlay = nextOverlay)
    }

    /** Move the route stack and keep `selectedTab` on the tab root under it. */
    private fun withNav(next: PdshNavState): HostBackChain {
        val tab = next.selectedHomeTab() ?: next.selectedTab
        return copy(nav = next, pushBack = pushBack.mirroredTo(next, tab))
    }
}

/**
 * Whether dispatching [intent] from the recessed Bot sidebar should immediately
 * dismiss the left sidebar back to the chat surface (aligned with iOS `BotDrawer.swift`).
 */
internal fun shouldDismissLeftSidebarForBotIntent(
    intent: com.phonedsh.ui.bot.state.BotDrawerIntent,
): Boolean = when (intent) {
    com.phonedsh.ui.bot.state.BotDrawerIntent.Close,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.Select,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.Create,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.Appearance -> true
    is com.phonedsh.ui.bot.state.BotDrawerIntent.Rename,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.SetMain,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.SetHidden,
    is com.phonedsh.ui.bot.state.BotDrawerIntent.Delete,
    com.phonedsh.ui.bot.state.BotDrawerIntent.Manage,
    com.phonedsh.ui.bot.state.BotDrawerIntent.Retry -> false
}

internal enum class HostDrawerKind { DSH, BOT }

/** Maps the selected workspace tab to its matching left-sidebar drawer kind. */
internal fun drawerKindForTab(tab: HomeTab): HostDrawerKind =
    if (tab == HomeTab.BOT) HostDrawerKind.BOT else HostDrawerKind.DSH

/** Whether the DSH chat root should show the PC workspace placeholder instead of phone chat. */
internal fun shouldShowPcWorkspaceChatPlaceholder(
    showBotPlaceholder: Boolean,
    selectedTab: HomeTab,
    currentRoute: PdshRoute,
    pcBackend: PcDrawerBackend,
    probeOpen: Boolean,
): Boolean = !showBotPlaceholder &&
    selectedTab == HomeTab.TASKS &&
    currentRoute == PdshRoute.Chat &&
    pcBackend == PcDrawerBackend.PC &&
    !probeOpen

private fun ShellRun.withExecEvent(event: com.phonedsh.dsh.exec.ExecEvent): ShellRun = when (event) {
    is com.phonedsh.dsh.exec.ExecEvent.Start -> copy(runningExecId = event.execId)
    is com.phonedsh.dsh.exec.ExecEvent.Output -> copy(
        output = output + String(java.util.Base64.getDecoder().decode(event.data), Charsets.UTF_8),
    )
    is com.phonedsh.dsh.exec.ExecEvent.Error -> copy(error = event.message, runningExecId = null)
    is com.phonedsh.dsh.exec.ExecEvent.Exit -> copy(
        output = output + buildString {
            append("\n[结束：")
            append(event.code?.toString() ?: "未知")
            event.signal?.let { append(", signal ").append(it) }
            if (event.status == com.phonedsh.dsh.exec.ExecEvent.ExitStatus.TIMED_OUT) append("，超时")
            if (event.status == com.phonedsh.dsh.exec.ExecEvent.ExitStatus.CANCELLED) append("，已取消")
            append("]")
        },
        runningExecId = null,
    )
    is com.phonedsh.dsh.exec.ExecEvent.Quiescent -> this
}

private fun resolvePreferenceFont(id: String?): androidx.compose.ui.text.font.FontFamily? = when (id?.lowercase()) {
    null, "", "system", "default" -> null
    "sans-serif", "sansserif" -> androidx.compose.ui.text.font.FontFamily.SansSerif
    "serif" -> androidx.compose.ui.text.font.FontFamily.Serif
    "monospace", "monospaced" -> androidx.compose.ui.text.font.FontFamily.Monospace
    "cursive" -> androidx.compose.ui.text.font.FontFamily.Cursive
    else -> null
}

/**
 * Cache key for [HostShell]'s remembered [PdshNavFacts] snapshot.
 *
 * Every mutable input read inside the `remember` block (including `chatRunning`,
 * `chatScreenEmpty`, and `chatScreenSessionId`) belongs here so retrying a
 * turn, ending a turn, or switching provider-setup/session state rebuilds
 * `actionAvailability` and `settings` instead of reusing a stale snapshot.
 */
internal fun hostNavFactsRememberKey(
    state: Any? = null,
    hostState: Any? = null,
    handshake: Any? = null,
    turn: Any? = null,
    backgroundRevision: Int = 0,
    permissionRevision: Int = 0,
    settingsRevision: Int = 0,
    preferences: Any? = null,
    automationFacts: Any? = null,
    chatId: String = "",
    chatTitle: String = "",
    chatWorkerSessionId: String? = null,
    chatRunning: Boolean = false,
    chatError: String? = null,
    chatLastSubmission: String = "",
    chatLastAttachments: Any? = null,
    chatLastPromptRequestId: String? = null,
    chatPendingNodes: Any? = null,
    chatScreenPending: Any? = null,
    chatScreenRows: Any? = null,
    chatScreenQueueItems: Any? = null,
    chatScreenEmpty: com.phonedsh.ui.state.ChatEmpty = com.phonedsh.ui.state.ChatEmpty.READY,
    chatScreenSessionId: String = "",
    onSpeakText: Any? = null,
    shellRun: Any? = null,
    speechNotice: String? = null,
    providerConnectionTest: Any? = null,
    providerSave: Any? = null,
    providerModels: Any? = null,
    providerCatalog: Any? = null,
    permissionDefaults: Any? = null,
    configurationFacts: Any? = null,
    sessionSnapshot: Any? = null,
    nav: Any? = null,
    runtimeConfigKey: Any? = null,
): List<Any?> = listOf(
    state,
    hostState,
    handshake,
    turn,
    backgroundRevision,
    permissionRevision,
    settingsRevision,
    preferences,
    automationFacts,
    chatId,
    chatTitle,
    chatWorkerSessionId,
    chatRunning,
    chatError,
    chatLastSubmission,
    chatLastAttachments,
    chatLastPromptRequestId,
    chatPendingNodes,
    chatScreenPending,
    chatScreenRows,
    chatScreenQueueItems,
    chatScreenEmpty,
    chatScreenSessionId,
    onSpeakText,
    shellRun,
    speechNotice,
    providerConnectionTest,
    providerSave,
    providerModels,
    providerCatalog,
    permissionDefaults,
    configurationFacts,
    sessionSnapshot,
    nav,
    runtimeConfigKey,
)

/** Archiving the session whose turn is currently running is rejected until the turn stops. */
internal fun canArchiveSession(
    sessionId: String,
    activeChatId: String,
    activeChatRunning: Boolean,
): Boolean = !(sessionId == activeChatId && activeChatRunning)

internal const val ARCHIVE_RUNNING_SESSION_MESSAGE: String =
    "当前回合运行中，请先停止后再归档"

/** Verified Android native client artifacts (Maven POM evidence, 2026-11-03). */
private val ANDROID_NATIVE_LICENSE_FACTS = listOf(
    com.phonedsh.ui.nav.PdshLicenseFact("kotlin-stdlib", "Kotlin standard library 2.1.0", "Apache-2.0"),
    com.phonedsh.ui.nav.PdshLicenseFact("androidx-core-ktx", "AndroidX Core KTX 1.15.0", "Apache-2.0"),
    com.phonedsh.ui.nav.PdshLicenseFact("androidx-compose-ui", "Jetpack Compose UI 1.7.6", "Apache-2.0"),
    // Native SSH/SCP (docs/native-ssh.md); versions are the catalog pins.
    com.phonedsh.ui.nav.PdshLicenseFact("jsch", "JSch (com.github.mwiede) 2.28.8", "BSD-3-Clause AND ISC"),
    com.phonedsh.ui.nav.PdshLicenseFact("bcprov", "Bouncy Castle Provider (bcprov-jdk18on) 1.86", "MIT"),
)

/**
 * The app's one screen: the navigation shell around every routed page.
 *
 * @param engine the composition root, read for facts and the WebView instance.
 * @param state the engine lifecycle state (also the runtime page's engine fact).
 * @param handshake the merged HELLO; its presence is what makes the Web surface
 *   live, because a HELLO can only come from the loaded page.
 * @param channel the channel counters (the native face renders them).
 * @param turn the one turn's state (the workbench's tool output comes from it).
 * @param recoveryNotice the fail-loud report from a previous process death, a torn
 *   WAL tail or an unreadable reclaim token; `null` when nothing is wrong.
 * @param backgroundRevision a counter the Activity bumps when the notification
 *   permission answer changes what the background facts may say. It is a fact
 *   key, not a value: the facts are still measured, this only says "measure
 *   again", because the grant happens after the first snapshot was taken.
 * @param permissionRevision the same kind of key for the phone-permissions matrix:
 *   bumped when a permission answer arrives, when the Activity resumes (a grant can
 *   change in the settings page this app sends the user to), and when a request is
 *   launched so the row can show it is in flight.
 * @param onStart start the engine.
 * @param onStop stop the engine.
 * @param onRunTurn run one turn through the App's own `/api` lane.
 * @param onPhonePermissionRequest 继续 on a capability row: raise the real system
 *   request (or, for a capability with no requestable permission, open the page that
 *   holds it).
 * @param onPhonePermissionSettings 去系统设置 on a capability row: open the system page
 *   that can change that capability's grant.
 */
@Composable
internal fun HostShell(
    engine: ProbeEngineViewModel,
    state: EngineState,
    hostState: com.phonedsh.controller.HostState,
    handshake: HandshakeSummary?,
    turn: AppTurnState,
    recoveryNotice: RecoveryNotice?,
    backgroundRevision: Int,
    permissionRevision: Int,
    filesImportReceipt: Pair<String, com.phonedsh.ui.page.FilesImportReceipt>?,
    onSpeakText: ((String) -> Boolean)?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRunTurn: () -> Unit,
    onPhonePermissionRequest: (PhoneCapability) -> Unit,
    onPhonePermissionSettings: (PhoneCapability) -> Unit,
    onPickFiles: () -> Unit,
    onPickImages: () -> Unit,
    onPickWorkspaceFile: (String) -> Unit,
) {
    // Single reactive UI-operation coordinator owned by the ViewModel (BUG-AND-714).
    // Replaces scattered mutableStateOf vars, manual settingsRevision counters, and
    // duplicate PdshHostAction vs PdshActionAvailabilities mutation handlers.
    val coordinator = engine.uiCoordinator
    val uiState by coordinator.state.collectAsState()
    val settingsRevision = uiState.settingsRevision
    // The user preferences, collected so the theme and the facts follow a write.
    // The store is the view model's; this shell never reads the file itself.
    val preferences by engine.preferenceState.collectAsState()
    val pendingConfigRestart = false
    val permissionDefaults by engine.permissionDefaults.collectAsState()
    val configurationFacts by engine.configuration.collectAsState()
    val agentPresetFacts by engine.agentPresets.collectAsState()
    val dshApprovals by engine.dshApprovals.collectAsState()
    val nextStepsUsage by engine.nextStepsUsage.collectAsState()
    val context = LocalContext.current
    val browserHost = remember(context) { com.phonedsh.probe.browser.AndroidBrowserHost.get(context) }
    val browserShellState by browserHost.shellState.collectAsState()
    // The composition root owns the Bot driver/store/channel; this shell only
    // passes plain values into `:lib`. A construction failure leaves the tab
    // absent rather than rendering a fake conversation.
    val botPlatform by engine.botPlatformConfig.collectAsState()
    val botStatus = if (botPlatform != null) BotPlatformStatus.READY else BotPlatformStatus.LOADING
    // PCLink C5: the view model owns the controller's lifetime (`onCleared`), so
    // this shell only observes its snapshot and maps it onto the plain `:lib`
    // page state. The camera prompt stays the Activity's one CAMERA request.
    val pcController = engine.pcWorkspace
    val pcStateFlow: StateFlow<PcWorkspaceState?> = remember(pcController) {
        pcController?.state ?: MutableStateFlow(null)
    }
    val pcState by pcStateFlow.collectAsState()
    val pcWiring = remember(pcController, context) {
        HostPcLinkWiring(pcController) {
            (context as? MainActivity)?.requestPcCameraPermission()
        }
    }
    val pcPairingState = pcWiring.pairingState(pcState)
    val pcConnectedState = pcWiring.connectedState(pcState)
    val pcDrawerState = pcWiring.drawerState(pcState, preferences.language.id)
    val pcConnectedValue = pcWiring.settingsValue(pcState)
    // One successful unpair ends the attempt; otherwise a later, unrelated error
    // (a roster read, a turn) would reopen 解除没有完成 on a page with no pairing.
    LaunchedEffect(pcState?.record?.machineId) {
        if (pcState?.record == null) pcWiring.onDismissUnpairFailure()
    }
    val pcScannerController = pcController
    val pcScannerContent: (@Composable () -> Unit)? =
        if (pcScannerController != null && pcPairingState.scanning &&
            pcState?.camera == PcCameraAvailability.AVAILABLE
        ) {
            {
                PcQrScannerContent(
                    controller = pcScannerController,
                    onDecoded = { payload -> pcWiring.onQrDecoded(payload) },
                    onUnavailable = { pcWiring.onCameraUnavailable() },
                )
            }
        } else {
            null
        }
    // 蓝牙设备: the process-owned scan + standard GATT store (android-standard-gatt.md).
    val bleDevices = remember { AndroidBleDevices.get(context) }
    BindBluetoothHost(bleDevices)
    val bluetoothFacts by bleDevices.facts.collectAsState()
    var showMeetingRecording by remember { mutableStateOf(false) }
    var confirmStopMeetingFromChrome by remember { mutableStateOf(false) }
    val meetingRecordingController = remember(context) {
        com.phonedsh.probe.meeting.AndroidMeetingRecordingController.get(context)
    }
    val meetingRecordingUi by meetingRecordingController.state.collectAsState()
    val meetingLanguageId = preferences.language.id
    val meetingRecordingSummary: String? = when {
        meetingRecordingUi.activeRecording != null ->
            com.phonedsh.ui.UiStrings.settingsNativeText(meetingLanguageId, "录音中", "Recording")
        meetingRecordingUi.sessions.isNotEmpty() -> meetingRecordingUi.sessions.size.toString()
        else -> null
    }
    DisposableEffect(bleDevices, meetingRecordingController) {
        bleDevices.setTonoLinkMeetingDeviceHandler { device, deviceName ->
            meetingRecordingController.connectToBluetoothDevice(device, deviceName)
            showMeetingRecording = true
        }
        onDispose {
            bleDevices.setTonoLinkMeetingDeviceHandler(null)
        }
    }
    // SSH 主机: the process-wide saved connections (docs/native-ssh.md).
    val sshSettings = remember { SshSettingsStore.get(context) }
    val sshFacts by sshSettings.facts.collectAsState()
    // GitHub Agent: the process-wide token record and write opt-in
    // (`PC-20261112-github-agent-credential`). The page only receives facts.
    val githubAgentSettings = remember { GitHubAgentSettingsStore.get(context) }
    val githubAgentFacts by githubAgentSettings.facts.collectAsState()
    // Android ADB: the process-owned native android_* tool host (native-mcp.md).
    val androidAdb = remember { AndroidAdbHost.get(context) }
    val androidAdbFacts by androidAdb.facts.collectAsState()
    // Tono 账号: the process-owned cloud account session (tono-account.md).
    val tonoAccount = remember { TonoAccountHost.get(context) }
    val tonoAccountFacts by tonoAccount.facts.collectAsState()
    // 发现 › Gmail / GitHub (PC-20261119-android-connectors): process-owned like iOS `.shared`.
    val gmailConnector = remember { com.phonedsh.probe.connectors.GmailConnectorHost.get(context) }
    val gmailFacts by gmailConnector.facts.collectAsState()
    val githubConnector = remember { com.phonedsh.probe.connectors.GitHubConnectorHost.get(context) }
    val githubFacts by githubConnector.facts.collectAsState()
    // 发现 › 邮箱 / 腾讯文档: process-owned; their native tools sit on /mcp/native.
    val mailConnector = remember { com.phonedsh.probe.connectors.MailConnectorHost.get(context) }
    val mailFacts by mailConnector.facts.collectAsState()
    val pendingMailSend by mailConnector.pendingSend.collectAsState()
    val tencentDocsConnector = remember { com.phonedsh.probe.connectors.TencentDocsConnectorHost.get(context) }
    val tencentDocsFacts by tencentDocsConnector.facts.collectAsState()
    // mail_send is approved only while this window is resumed.
    val mailLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(mailLifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> mailConnector.foreground = true
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                    mailConnector.foreground = false
                    mailConnector.answer(false)
                }
                else -> Unit
            }
        }
        mailLifecycle.lifecycle.addObserver(observer)
        onDispose { mailLifecycle.lifecycle.removeObserver(observer); mailConnector.foreground = false }
    }
    pendingMailSend?.let { pending ->
        MailSendConfirmDialog(pending, onAnswer = mailConnector::answer)
    }
    LaunchedEffect(preferences.language) {
        val langId = preferences.language.id
        gmailConnector.setLanguage(langId)
        githubConnector.setLanguage(langId)
    }
    // 云端任务: the process-owned phone task queue (cloud-tasks.md §7); the page shows
    // its switch and status line inside the Tono account facts.
    val cloudTasks = remember { com.phonedsh.probe.cloudtasks.CloudTaskCenter.get(context) }
    val cloudTaskFacts by cloudTasks.facts.collectAsState()
    // 局域网设备 on the MCP page: the user-started mDNS browse (lan-mcp.md).
    val lanDiscovery = remember { AndroidLanDiscovery.get(context) }
    val deviceDiscoveryWiring = remember(bleDevices, androidAdb, lanDiscovery) {
        com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring(
            appContext = context.applicationContext,
            discoveryHost = com.phonedsh.probe.bot.AndroidDeviceDiscoveryHost(context.applicationContext),
            deviceBotRegistryProvider = { engine.appBotRuntime?.deviceBotRegistry },
            rosterProvider = { botPlatform?.roster ?: emptyList() },
            androidAdbHostProvider = { androidAdb },
            bleDevicesProvider = { bleDevices },
            lanDiscoveryProvider = { lanDiscovery },
            metalioActiveHostProvider = { engine.metalioController?.state?.value?.activeHost },
            metalioControllerProvider = { engine.metalioController },
        )
    }
    val lanFacts by lanDiscovery.facts.collectAsState()
    val systemDark = isSystemInDarkTheme()
    // L69: the chat page's one state. Collected here so a Worker event rebuilds the
    // page on the next frame; the view model is its only writer.
    val chatUi by engine.chat.collectAsState()
    val sessionSnapshot by engine.sessions.collectAsState()
    // L81: the 本 session 产物 attribution. Collected so a finished turn rebuilds the
    // artifacts page with the paths it wrote; the diff itself runs on the turn's IO
    // thread, never here. It is also an `@`-menu refresh key: a turn that wrote a
    // workspace file changes no chat/session state, so the candidates would keep
    // the pre-turn listing without it.
    val artifactFacts by engine.artifactFacts.collectAsState()
    // The `@` menu's candidates are a host read, not a projection: the workspace
    // walk and the session-store read happen here, on the IO lane, and the page
    // only ever receives the bounded result. A frame never touches the disk.
    //
    // The refresh key carries every input that can change the workspace but not
    // the transcript: a 文件 page import (`filesImportReceipt`, `attachToChat =
    // false` makes no attachment), an agent turn's writes (`artifactFacts`), and
    // the trigger itself (a file can be deleted or changed while the menu is
    // closed). Re-reading on open is the bounded catch-all; typing inside the
    // token is one boolean and does not repeat the walk.
    var chatMention by remember { mutableStateOf(ChatMentionFacts()) }
    LaunchedEffect(
        chatMentionRefreshKey(
            chatId = chatUi.chatId,
            attachments = chatUi.attachments,
            notice = chatUi.notice,
            sessions = sessionSnapshot.sessions,
            archivedSessions = sessionSnapshot.archivedSessions,
            settingsRevision = settingsRevision,
            importReceipt = filesImportReceipt,
            artifactWrites = artifactFacts.writtenPaths.orEmpty(),
            referenceMenuOpen = isReferenceMenuOpen(chatUi.draft),
        ),
    ) {
        chatMention = engine.chatMentionFacts(chatUi.chatId)
    }
    val chatScreenState = remember(
        chatUi,
        state,
        hostState,
        settingsRevision,
        preferences.busyEnterMode,
        preferences.performanceUsage,
        chatMention,
    ) {
        engine.chatSurfaceState(chatMention.files, chatMention.sessionTitles)
    }
    LaunchedEffect(state is EngineHostState.Running, chatUi.chatId) {
        if (state is EngineHostState.Running) engine.prepareChatSession()
    }
    val automationFacts by engine.automation.collectAsState()
    var pcNewSessionFailure by remember(pcState?.record?.machineId) { mutableStateOf<String?>(null) }
    LaunchedEffect(settingsRevision, chatUi.chatId, chatUi.updatedAtMs, sessionSnapshot.sessions, sessionSnapshot.archivedSessions) {
        coordinator.refreshWorkspaces()
    }
    val providerProbeScope = rememberCoroutineScope()
    val selectedBot = botPlatform?.context?.botID
    var info by remember(selectedBot) { mutableStateOf(BotInfoModelState.initial(hasDriver = true)) }
    var notice by remember { mutableStateOf<String?>(null) }
    // 模型服务 › 语音识别 / 语音合成 / UI 操作. ASR is the meeting pipeline's own config; TTS & UI-Venus have dedicated stores.
    val voiceTtsStore = remember(context) { com.phonedsh.probe.voice.VoiceTtsSettingsStore(context) }
    val venusStore = remember(context) { com.phonedsh.probe.control.VenusSettingsStore.get(context) }
    var voiceFacts by remember { mutableStateOf(com.phonedsh.ui.page.VoiceServiceFacts()) }
    LaunchedEffect(voiceTtsStore, venusStore) {
        voiceFacts = voiceFacts.copy(
            tts = voiceTtsStore.facts(),
            ui = venusStore.facts(voiceFacts.ui.availableModels),
        )
    }
    val uiLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(uiLifecycleOwner, venusStore) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                providerProbeScope.launch {
                    voiceFacts = voiceFacts.copy(
                        ui = venusStore.facts(voiceFacts.ui.availableModels),
                    )
                }
            }
        }
        uiLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { uiLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun voiceText(zh: String, en: String) = com.phonedsh.ui.UiStrings.settingsNativeText(preferences.language?.id, zh, en)
    // The route stack and the contract's push state move as one value: the tab
    // bar, the drawer overlay and the coordinator all read the same [hostBack],
    // so a back gesture can never leave the two halves at different depths.
    var hostBack by remember {
        mutableStateOf(HostBackChain(nav = initialHostNavState(engine.probeFaceOnLaunch())))
    }
    val nav: PdshNavState = hostBack.nav
    val discoverNearbyCandidates by deviceDiscoveryWiring.nearbyCandidates.collectAsState()
    val discoverNearbyScanning by deviceDiscoveryWiring.nearbyScanning.collectAsState()
    // Live native pairing phases keyed by candidate id; they feed the in-chat
    // `device_connect` card (iOS `DeviceDiscoveryCoordinator.connectStates`).
    val deviceConnectPhases by deviceDiscoveryWiring.connectPhases.collectAsState()
    // Read so a reconnect/delete or a Metalio session change re-projects the bound rows.
    val discoverBoundUnitState by deviceDiscoveryWiring.boundUnitState.collectAsState()
    val idleMetalioState = remember {
        kotlinx.coroutines.flow.MutableStateFlow(com.phonedsh.probe.metalio.MetalioTransferUiState())
    }
    val discoverMetalioState by (engine.metalioController?.state ?: idleMetalioState).collectAsState()
    val discoverBoundUnits = remember(discoverBoundUnitState, discoverMetalioState.activeHost, botPlatform?.roster, androidAdbFacts, bluetoothFacts) {
        deviceDiscoveryWiring.boundUnits()
    }
    val visibleDiscoverNearbyCandidates = remember(
        discoverNearbyCandidates,
        discoverBoundUnits,
        discoverMetalioState.activeHost,
        androidAdbFacts,
        bluetoothFacts,
    ) {
        val activeAdbHost = androidAdbFacts.takeIf { it.enabled && it.host.isNotBlank() }?.host
        val connectedBle = bluetoothFacts.devices.filter {
            it.phase == com.phonedsh.ui.page.BluetoothDevicePhase.CONNECTED || it.state == "已连接"
        }
        com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring.filterOutConnectedNearby(
            candidates = discoverNearbyCandidates,
            activeMetalioHost = discoverMetalioState.activeHost,
            activeAdbHost = activeAdbHost,
            connectedBleIds = connectedBle.mapTo(HashSet()) { it.id.trim().lowercase(java.util.Locale.ROOT) },
            connectedBleNames = connectedBle.mapTo(HashSet()) { it.name.trim().lowercase(java.util.Locale.ROOT) },
            onlineBoundUnits = discoverBoundUnits,
        )
    }
    // Metalio pairing started from 发现 › Metalio (iOS pairs on the category page itself).
    var discoverMetalioPairingHost by remember { mutableStateOf<String?>(null) }
    val discoverMetalioPairingStatus = discoverMetalioPairingStatus(
        pairingHost = discoverMetalioPairingHost,
        awaitingDevice = discoverMetalioState.activePairing != null,
        languageId = preferences.language.id,
    )
    LaunchedEffect(discoverMetalioPairingHost, discoverMetalioState.connecting, discoverMetalioState.activePairing, discoverMetalioState.errorText) {
        val host = discoverMetalioPairingHost ?: return@LaunchedEffect
        if (!discoverMetalioState.connecting && discoverMetalioState.activePairing == null &&
            discoverMetalioState.errorText.isNotBlank()
        ) {
            notice = discoverMetalioState.errorText
            discoverMetalioPairingHost = null
        }
        host
    }
    LaunchedEffect(nav.current == PdshRoute.Discover) {
        if (nav.current == PdshRoute.Discover) {
            deviceDiscoveryWiring.startDiscoverNearbyScan()
        } else {
            deviceDiscoveryWiring.stopDiscoverNearbyScan()
        }
    }
    // 我的 stays composed under the chat, so a swipe reveal shows the old
    // balance unless it is read again here (iOS `NativeShell` panelState).
    val meShowing = hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT
    LaunchedEffect(meShowing) {
        if (meShowing) tonoAccount.refreshBalance()
    }
    LaunchedEffect(botStatus) {
        if (botStatus == BotPlatformStatus.UNAVAILABLE) {
            hostBack = hostBack.fallbackFromUnavailableBot()
        }
    }

    fun handleInfo(intent: BotInfoIntent) {
        val id = selectedBot ?: return
        providerProbeScope.launch {
            try {
                var completionNotice: String? = null
                val snapshot = engine.botInfo(id, intent) { completionNotice = it }
                if (engine.botPlatformConfig.value?.context?.botID == id) {
                    info = BotInfoModelState.loaded(snapshot)
                    completionNotice?.let { notice = it }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (engine.botPlatformConfig.value?.context?.botID == id) {
                    val message = error.localizedMessage ?: "Bot 信息读取失败"
                    if (intent == BotInfoIntent.Load) info = BotInfoModelState.failed(info, message)
                    else info = info.copy(actionError = message)
                    notice = message
                }
            }
        }
    }
    val pcHistoryRoute = nav.current as? PdshRoute.PcSessionHistory
    var pcHistoryRevision by remember(pcHistoryRoute) { mutableIntStateOf(0) }
    val pcHistoryView by produceState<PcSessionHistoryUiState?>(
        null, pcHistoryRoute, pcHistoryRevision, pcState?.record?.machineId,
    ) {
        val route = pcHistoryRoute ?: return@produceState
        val pending = PcSessionHistoryUiState(route.machineId, route.sessionId, route.title)
        value = pending
        value = try {
            val controller = checkNotNull(pcController) { "本宿主没有连接电脑的通道。" }
            val page = withContext(Dispatchers.IO) {
                controller.readSessionHistoryPage(route.machineId, route.sessionId)
            }
            val projection = projectPcSessionHistory(route.sessionId, page.events)
            pending.copy(
                rows = ChatScreenState.from(projection.nodes).rows,
                loading = false,
                recentOnly = page.hasMore,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            pending.copy(
                loading = false,
                error = failure.message?.substringBefore('\n')?.take(180)
                    ?: "读取电脑上的会话历史失败，请重试。",
            )
        }
    }

    fun pushRoute(route: PdshRoute) {
        hostBack = hostBack.push(route)
    }

    fun popRoute() {
        hostBack = hostBack.pop()
    }

    fun selectHomeTab(tab: HomeTab) {
        hostBack = hostBack.selectTab(tab)
    }

    fun resetTo(route: PdshRoute) {
        hostBack = hostBack.resetTo(route)
    }

    var activeDrawerKind by remember { mutableStateOf(drawerKindForTab(nav.selectedTab)) }
    var botAppearanceOpen by remember { mutableStateOf(false) }

    fun openHostDrawer(kind: HostDrawerKind = HostDrawerKind.DSH) {
        activeDrawerKind = kind
        hostBack = hostBack.openSide(com.phonedsh.ui.nav.PdshRevealSide.LEFT)
    }

    fun closeHostDrawer() {
        hostBack = hostBack.closeSide()
    }

    fun navigateFromDrawer(route: PdshRoute) {
        hostBack = hostBack.navigateFromDrawer(route)
    }

    /**
     * Lands on the Bot chat floor, dropping 发现 / a connection page above it. iOS
     * closes the Discover sheet the same way (`onCloseSheet` / `onConnectedToBot`);
     * `selectHomeTab(BOT)` alone is a no-op while BOT is already the workspace.
     */
    fun showBotChat() {
        activeDrawerKind = HostDrawerKind.BOT
        hostBack = hostBack.resetTo(PdshRoute.Chat, HomeTab.BOT)
    }

    /** A connected or bound device's 去对话: select its Bot, then show its chat. */
    fun openDeviceBotChat(botId: String) {
        engine.handleBotDrawer(com.phonedsh.ui.bot.state.BotDrawerIntent.Select(botId))
        showBotChat()
    }

    fun applyPushState(next: PushBackState) {
        hostBack = hostBack.applyPushState(next)
    }
    var speechNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(nav.current) {
        if (nav.current == PdshRoute.Settings || nav.current == PdshRoute.SettingsMore) {
            engine.refreshDefaultPermissionTier()?.let { notice = "新会话默认权限读取失败：$it" }
        }
        if (nav.current == PdshRoute.Configuration) {
            // The plugin page's permission block reads the same measured
            // startup-lock facts as the settings sub-page; refresh this field
            // before the configuration walk so a writable engine keeps its
            // write path and a locked one explains itself.
            engine.refreshDefaultPermissionTier()
            engine.refreshConfiguration()?.let { notice = "本会话设置部分读取失败：$it" }
        }
    }
    val workerReady by engine.workerReady.collectAsState()
    LaunchedEffect(workerReady, nav.current == PdshRoute.Automation, chatUi.workerSessionId) {
        if (workerReady && nav.current == PdshRoute.Automation) engine.refreshAutomation()
    }
    LaunchedEffect(workerReady, nav.current == PdshRoute.Mcp || nav.current is PdshRoute.McpEditor) {
        if (nav.current == PdshRoute.Mcp || nav.current is PdshRoute.McpEditor) {
            coordinator.refreshMcp()
        }
    }
    val searchBase = remember(settingsRevision) { webSearchSavedBase(WebSearchSettingsStore.active()) }
    // Decouple host system/permission/store readings from high-frequency UI state
    // (`nav`, `chatUi`, `chatScreenState`, `uiState`) so route pushes, drawer slides
    // and chat streaming never re-run Binder IPC / store walks on the main thread.
    val measuredNavFacts = remember(
        state,
        hostState,
        handshake,
        turn,
        backgroundRevision,
        permissionRevision,
        settingsRevision,
        preferences,
        uiState.phoneCapabilityEnabled,
        tonoAccountFacts.signedIn,
    ) {
        engine.navFacts(state, handshake, turn)
    }
    val facts: PdshNavFacts = remember(
        measuredNavFacts,
        uiState,
        state,
        hostState,
        handshake,
        turn,
        backgroundRevision,
        permissionRevision,
        preferences,
        automationFacts,
        chatUi,
        chatScreenState,
        onSpeakText,
        speechNotice,
        permissionDefaults,
        configurationFacts,
        sessionSnapshot,
        nav,
        pendingConfigRestart,
    ) {
        val measured = measuredNavFacts
        val shellRun = uiState.shellRun
        val shellFacts = engine.shellSnapshot(shellRun)
        val actions = mutableMapOf<com.phonedsh.ui.nav.PdshActionKey,
            com.phonedsh.ui.nav.PdshActionAvailability<(com.phonedsh.ui.nav.PdshUiHostCommand) -> Unit>>()
        fun available(
            key: com.phonedsh.ui.nav.PdshActionKey,
            handler: (com.phonedsh.ui.nav.PdshUiHostCommand) -> Unit,
        ) {
            actions[key] = com.phonedsh.ui.nav.PdshActionAvailability.Available(handler)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.FILE_IMPORT) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.FileImport) onPickFiles()
        }
        available(com.phonedsh.ui.nav.PdshActionKey.IMAGE_IMPORT) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ImageImport) onPickImages()
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SAF_IMPORT) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SafImport) onPickWorkspaceFile(request.requestId.value)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SELECT_MODEL) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SelectModel) engine.selectChatModel(request.model, request.effort)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SELECT_PERMISSION_MODE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SelectPermissionMode) engine.selectChatAccessMode(request.modeId)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.ANSWER_QUESTION) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.AnswerQuestion && request.sessionId == chatUi.chatId) {
                engine.answerChatQuestion(request.pending, request.answer)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.DISCARD_QUESTION) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.DiscardQuestion && request.sessionId == chatUi.chatId) {
                engine.dismissChatQuestion(request.pending)
            }
        }
        if (!shellFacts.commands.isNullOrEmpty() && state is EngineHostState.Running &&
            hostState == com.phonedsh.controller.HostState.RUNNING
        ) available(com.phonedsh.ui.nav.PdshActionKey.EXECUTE_COMMAND) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ExecuteCommand) {
                val execRequest = engine.shellExecRequest(
                    request.command,
                    request.workingDirectory,
                    request.arguments,
                    request.requestId,
                )
                if (execRequest == null) {
                    coordinator.updateShellRun { it.copy(error = "命令请求未通过本机能力校验。") }
                } else if (coordinator.state.value.shellRun.runningExecId == null) {
                    coordinator.updateShellRun { ShellRun(runningExecId = execRequest.execId) }
                    providerProbeScope.launch {
                        try {
                            engine.runShellRequest(execRequest).collect { event ->
                                coordinator.updateShellRun { live ->
                                    if (live.runningExecId == execRequest.execId) live.withExecEvent(event) else live
                                }
                            }
                            coordinator.updateShellRun { live ->
                                if (live.runningExecId == execRequest.execId) {
                                    live.copy(
                                        error = "执行流结束时没有收到终止事件。",
                                        runningExecId = null,
                                    )
                                } else live
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            coordinator.updateShellRun { live ->
                                if (live.runningExecId == execRequest.execId) {
                                    live.copy(
                                        error = failure.message?.substringBefore('\n')?.take(180) ?: "执行失败。",
                                        runningExecId = null,
                                    )
                                } else live
                            }
                        }
                    }
                }
            }
        }
        if (shellRun.runningExecId != null) {
            available(com.phonedsh.ui.nav.PdshActionKey.SHELL_CANCEL) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ShellCancel &&
                    request.execId == shellRun.runningExecId
                ) engine.cancelShellRequest(request.execId)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.RUNTIME_RESTART) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.RuntimeRestart) engine.restartChatEngine()
        }
        available(com.phonedsh.ui.nav.PdshActionKey.RUNTIME_STOP) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.RuntimeStop) onStop()
        }
        if (chatUi.running && !chatUi.workerSessionId.isNullOrBlank()) {
            available(com.phonedsh.ui.nav.PdshActionKey.STOP) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.Stop &&
                    request.sessionId == chatUi.workerSessionId && chatUi.chatId.isNotBlank()
                ) engine.stopChat()
            }
            if (preferences.busyEnterMode == BusyEnterMode.QUEUE) {
                available(com.phonedsh.ui.nav.PdshActionKey.QUEUE) { request ->
                    if (request is com.phonedsh.ui.nav.PdshUiHostCommand.Queue && request.sessionId == chatUi.workerSessionId) {
                        engine.submitWhileRunning(
                            request.sessionId,
                            request.requestId,
                            request.text,
                            com.phonedsh.ui.state.EnterMode.QUEUE,
                        )
                    }
                }
            }
            if (preferences.busyEnterMode == BusyEnterMode.STEER) {
                available(com.phonedsh.ui.nav.PdshActionKey.STEER) { request ->
                    if (request is com.phonedsh.ui.nav.PdshUiHostCommand.Steer && request.sessionId == chatUi.workerSessionId) {
                        engine.submitWhileRunning(
                            request.sessionId,
                            request.requestId,
                            request.text,
                            com.phonedsh.ui.state.EnterMode.STEER,
                        )
                    }
                }
            }
        }
        if (state is EngineHostState.Running && !chatUi.running && chatUi.error != null &&
            !chatUi.lastPromptRequestId.isNullOrBlank() &&
            (chatUi.lastSubmission.isNotBlank() || chatUi.lastAttachments.isNotEmpty())
        ) {
            available(com.phonedsh.ui.nav.PdshActionKey.RETRY) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.Retry && request.sessionId == chatUi.chatId) {
                    engine.retryFailedChat(request.sessionId, request.requestId)
                }
            }
        }
        val durableQueueItems = chatScreenState.queueItems.orEmpty().filter { it.id is com.phonedsh.ui.state.QueueItemId.Durable }
        if (chatUi.workerSessionId != null && durableQueueItems.isNotEmpty()) {
            if (durableQueueItems.any { it.canEdit == true }) {
                available(com.phonedsh.ui.nav.PdshActionKey.QUEUE_EDIT) { request ->
                    if (request is com.phonedsh.ui.nav.PdshUiHostCommand.EditQueueItem && request.sessionId == chatUi.workerSessionId) {
                        val item = durableQueueItems.firstOrNull {
                            (it.id as? com.phonedsh.ui.state.QueueItemId.Durable)?.value == request.itemId
                        }
                        if (item != null) engine.updateChatQueueItem(item, com.phonedsh.ui.state.QueueAction.EDIT, request.requestId, request.text)
                    }
                }
            }
            if (durableQueueItems.any { it.canRemove == true }) {
                available(com.phonedsh.ui.nav.PdshActionKey.QUEUE_REMOVE) { request ->
                    if (request is com.phonedsh.ui.nav.PdshUiHostCommand.RemoveQueueItem && request.sessionId == chatUi.workerSessionId) {
                        val item = durableQueueItems.firstOrNull {
                            (it.id as? com.phonedsh.ui.state.QueueItemId.Durable)?.value == request.itemId
                        }
                        if (item != null) engine.updateChatQueueItem(item, com.phonedsh.ui.state.QueueAction.REMOVE, request.requestId)
                    }
                }
            }
            if (durableQueueItems.any { it.canSteer == true }) {
                available(com.phonedsh.ui.nav.PdshActionKey.QUEUE_STEER) { request ->
                    if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SteerQueueItem && request.sessionId == chatUi.workerSessionId) {
                        val item = durableQueueItems.firstOrNull {
                            (it.id as? com.phonedsh.ui.state.QueueItemId.Durable)?.value == request.itemId
                        }
                        if (item != null) engine.updateChatQueueItem(item, com.phonedsh.ui.state.QueueAction.STEER, request.requestId)
                    }
                }
            }
        }
        val visiblePending = listOfNotNull(chatScreenState.pending.primary) + chatScreenState.pending.folded
        val latestAssistantReply = chatScreenState.rows.asReversed().firstNotNullOfOrNull { row ->
            (row as? com.phonedsh.ui.state.ChatRow.Assistant)
                ?.takeIf { !it.streaming && it.text.isNotBlank() }
                ?.text
        }
        val visiblePlan = visiblePending.firstOrNull { pending ->
            pending.channelAvailable == true && pending.questionItems.singleOrNull()?.let { item ->
                item.intentKind == "plan-review" && !item.detail.isNullOrBlank() && !item.approveWireLabel.isNullOrBlank()
            } == true
        }
        if (visiblePlan != null) {
            available(com.phonedsh.ui.nav.PdshActionKey.APPROVE_PLAN) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ApprovePlan &&
                    request.sessionId == chatUi.chatId && request.planRequestId == visiblePlan.typedRequestId &&
                    request.answer.isNotBlank()
                ) engine.answerChatQuestion(visiblePlan, request.answer)
            }
            available(com.phonedsh.ui.nav.PdshActionKey.REJECT_PLAN) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.RejectPlan &&
                    request.sessionId == chatUi.chatId && request.planRequestId == visiblePlan.typedRequestId
                ) engine.dismissChatQuestion(visiblePlan)
            }
        }
        if (onSpeakText != null && latestAssistantReply != null && chatUi.chatId.isNotBlank()) {
            available(com.phonedsh.ui.nav.PdshActionKey.SPEAK_RECENT_REPLY) { request ->
                if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SpeakRecentReply &&
                    request.sessionId == chatUi.chatId && request.text == latestAssistantReply
                ) {
                    if (!onSpeakText.invoke(request.text)) speechNotice = "系统语音服务未能启动朗读。"
                }
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.EXPORT_TRANSCRIPT) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ExportTranscript &&
                request.sessionId == chatScreenState.sessionID
            ) {
                val markdown = chatTranscriptMarkdown(chatUi.title, chatScreenState.rows)
                shareChatTranscript(context, chatUi.title, markdown)?.let { notice = it }
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SESSION_RENAME) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SessionRename) providerProbeScope.launch {
                val receipt = withContext(Dispatchers.IO) { applyHostSessionCommand(engine.chatStore, request) }
                if (receipt?.requestId == request.requestId && receipt.sessionId == request.sessionId &&
                    receipt.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED
                ) {
                    engine.reloadChatMetadata()
                    engine.refreshSessions()
                    coordinator.bumpSettingsRevision()
                }
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SESSION_ARCHIVE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SessionArchive) {
                if (!canArchiveSession(request.sessionId, chatUi.chatId, chatUi.running)) {
                    notice = ARCHIVE_RUNNING_SESSION_MESSAGE
                } else {
                    providerProbeScope.launch {
                        val receipt = withContext(Dispatchers.IO) { applyHostSessionCommand(engine.chatStore, request) }
                        if (receipt?.requestId == request.requestId && receipt.sessionId == request.sessionId &&
                            receipt.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED
                        ) {
                            engine.reloadChatMetadata()
                            engine.refreshSessions()
                            coordinator.bumpSettingsRevision()
                        }
                    }
                }
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.SESSION_RESTORE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.SessionRestore) providerProbeScope.launch {
                val receipt = withContext(Dispatchers.IO) { applyHostSessionCommand(engine.chatStore, request) }
                if (receipt?.requestId == request.requestId && receipt.sessionId == request.sessionId &&
                    receipt.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED
                ) {
                    engine.reloadChatMetadata()
                    engine.refreshSessions()
                    coordinator.bumpSettingsRevision()
                } else notice = "恢复会话未确认，会话仍保留在归档列表中。"
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.WORKSPACE_FOLDER_CREATE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderCreate) providerProbeScope.launch {
                coordinator.executeWorkspaceCommand(request)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.WORKSPACE_FOLDER_RENAME) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderRename) providerProbeScope.launch {
                coordinator.executeWorkspaceCommand(request)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.WORKSPACE_FOLDER_DELETE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderDelete) providerProbeScope.launch {
                coordinator.executeWorkspaceCommand(request)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.OPEN_SETTINGS) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.OpenSettings) pushRoute(PdshRoute.Settings)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.OPEN_SCHEDULES) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.OpenSchedules) pushRoute(PdshRoute.Automation)
        }
        available(com.phonedsh.ui.nav.PdshActionKey.PROVIDER_GET_MODELS) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ProviderGetModels) {
                coordinator.fetchProviderModels(request.draft, request.requestId.value)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.PROVIDER_TEST) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ProviderTest) {
                coordinator.testProvider(request.draft, request.requestId.value)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.PROVIDER_SAVE) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.ProviderSave) {
                coordinator.saveProvider(request.draft, request.requestId.value)
            }
        }
        available(com.phonedsh.ui.nav.PdshActionKey.NEW_SESSION) { request ->
            if (request is com.phonedsh.ui.nav.PdshUiHostCommand.NewSession) {
                // iOS `newSession(preset:)` opens a new chat and sends nothing; the
                // composer copy stays with the person. Read the draft at the click,
                // not from a remembered frame, so the newest typing survives.
                val draft = engine.chat.value.draft
                providerProbeScope.launch {
                    val receipt = engine.newChatSessionConfirmed(request.requestId)
                    if (receipt.confirms(request.requestId, receipt.sessionId, null)) {
                        if (draft.isNotEmpty()) engine.chatDraftChanged(draft)
                        resetTo(PdshRoute.Chat)
                    }
                }
            }
        }
        val readOnlyReason = when {
            permissionDefaults.writable -> null
            permissionDefaults.failure != null -> permissionDefaults.failure
            permissionDefaults.startupLocked -> UiStrings.DEFAULT_PERMISSION_STARTUP_LOCKED_REASON
            else -> permissionDefaults.readOnlyReason
        }
        // The plugin configuration page's permission block must read this
        // field's measured answer, not `settingsWritable`: the phone image's
        // startup home patch locks defaultPreset while the provider as a whole
        // still reports writable.
        val pageConfiguration = configurationFacts.copy(
            snapshot = configurationFacts.snapshot?.copy(
                defaultPermissionWritable = permissionDefaults.writable,
                defaultPermissionReadOnlyReason = readOnlyReason,
            ),
        )
        measured.copy(
            workspaceFolders = uiState.workspaceFoldersSnapshot(),
            mcp = uiState.mcp.registry,
            mcpEditor = uiState.mcp.editorFactsFor((nav.current as? PdshRoute.McpEditor)?.serverId),
            export = uiState.export.facts,
            configuration = pageConfiguration,
            actionAvailability = com.phonedsh.ui.nav.PdshActionAvailabilities(actions),
            licenses = ANDROID_NATIVE_LICENSE_FACTS,
            sessions = if (sessionSnapshot.waiting && sessionSnapshot.sessions.isEmpty() && sessionSnapshot.archivedSessions.isEmpty()) null else
                (sessionSnapshot.sessions.map { record ->
                    com.phonedsh.ui.nav.PdshSessionRecord(
                        id = record.id, title = record.title, archived = false,
                        workspaceId = record.workspaceID, updatedAt = record.lastActivityMs?.let { java.time.Instant.ofEpochMilli(it).toString() },
                    )
                } + sessionSnapshot.archivedSessions.map { record ->
                    com.phonedsh.ui.nav.PdshSessionRecord(
                        id = record.id, title = record.title, archived = true,
                        workspaceId = record.workspaceID, updatedAt = record.lastActivityMs?.let { java.time.Instant.ofEpochMilli(it).toString() },
                    )
                }),
            sessionsWaiting = sessionSnapshot.waiting,
            sessionsFailure = sessionSnapshot.failure,
            settings = measured.settings.copy(
                providerSetupRequired = when (chatScreenState.empty) {
                    com.phonedsh.ui.state.ChatEmpty.PROVIDER_SETUP -> true
                    com.phonedsh.ui.state.ChatEmpty.READY -> false
                    com.phonedsh.ui.state.ChatEmpty.ENGINE_NOT_STARTED -> measured.settings.providerSetupRequired
                },
                defaultPermissionTier = permissionDefaults.currentTier,
                defaultPermissionAvailableTiers = permissionDefaults.availableTiers,
                lockedPermissionOptions = permissionDefaults.lockedOptions,
                defaultPermissionWritable = permissionDefaults.writable,
                defaultPermissionBusy = permissionDefaults.busy,
                defaultPermissionFailure = permissionDefaults.failure,
                defaultPermissionReadOnlyReason = readOnlyReason,
                defaultPermissionStartupLocked = !permissionDefaults.writable && permissionDefaults.startupLocked,
                mcpServerCount = uiState.mcp.registry.servers?.size,
                folderCount = uiState.drawerFolders?.size,
                archivedSessionCount = if (sessionSnapshot.waiting) null else sessionSnapshot.archivedSessions.size,
            ),
            automation = automationFacts.copy(currentSessionID = chatUi.workerSessionId),
            voiceServices = voiceFacts.copy(
                asr = meetingRecordingUi.pipelineConfig.let { config ->
                    com.phonedsh.ui.page.VoiceAsrFacts(
                        baseUrl = config.asrEndpointUrl,
                        model = config.asrModel,
                        language = config.asrLanguage,
                        hasKey = config.asrApiKey.isNotBlank(),
                    )
                },
            ),
            modelProvider = measured.modelProvider.copy(
                connectionTest = uiState.providerConnectionTest,
                providerSave = uiState.providerSave,
                catalog = uiState.providerCatalog,
            ),
            shell = shellFacts,
            providerOperations = listOfNotNull(uiState.providerModels),
        )
    }
    // The one fact in that snapshot that is not an engine reading: whether the
    // platform really carries this app's back gesture through the invoker. It is
    // measured by the back callback (one gesture moves it), so it is applied here
    // rather than inside the remembered walk.
    val networkSettings by engine.networkSettingsFacts.collectAsState()
    val shownFacts = PredictiveBack.measured(facts).copy(
        egress = if (engine.usesProductNetworkSettings) networkSettings else facts.egress,
        bluetooth = bluetoothFacts,
        ssh = sshFacts,
        androidAdb = androidAdbFacts,
        tonoAccount = tonoAccountFacts.copy(
            cloudTasksEnabled = cloudTaskFacts.enabled,
            cloudTasksStatus = cloudTaskFacts.status,
            cloudTasksStatusKind = cloudTaskFacts.statusKind,
            cloudTasksBusy = cloudTaskFacts.busy,
        ),
        lan = lanFacts,
        gmail = gmailFacts,
        github = githubFacts,
        mail = mailFacts,
        tencentDocs = tencentDocsFacts,
        // The two local stores behind the phone-permissions page's 常用授权 and
        // 建议卡使用 sections (iOS reads them on appear).
        phonePermissions = facts.phonePermissions.copy(
            dshApprovals = dshApprovals,
            nextStepsUsage = nextStepsUsage,
        ),
    )
    LaunchedEffect(nav.current) {
        // Grants expire after 24 hours and Bot turns add usage in the background:
        // re-read both whenever a page that shows them comes up.
        if (nav.current == PdshRoute.PhonePermissions || nav.current == PdshRoute.Settings ||
            nav.current == PdshRoute.SettingsMore
        ) engine.refreshLocalPermissionFacts()
    }
    LaunchedEffect(chatUi.commandExecution?.id) {
        if (chatUi.commandExecution != null) pushRoute(PdshRoute.CommandResult)
    }
    // The model may have saved a new target with android_connect since the last read.
    LaunchedEffect(nav.current) {
        if (nav.current == PdshRoute.AndroidAdb) androidAdb.refresh()
    }
    var showTvMotionController by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = showTvMotionController) {
        showTvMotionController = false
    }
    LaunchedEffect(androidAdb) {
        androidAdb.connectedEvents.collect { event ->
            val botId = withContext(Dispatchers.IO) {
                engine.appBotRuntime?.ensureAndSelectAndroidTvBot(event.deviceId, event.label)
            }
            if (botId != null) {
                notice = null
                hostBack = hostBack.resetTo(PdshRoute.Chat, HomeTab.BOT)
            }
        }
    }
    // The drawer's open state is the contract's DRAWER overlay (`interaction.md`
    // §1 rule 9), so the system back and the close button consume the same layer.
    val drawerOpen = hostBack.drawerOpen
    // Opening the drawer on the PC segment asks the PC for its own session list;
    // the cached roster is already painted from the controller, so an offline or
    // reconnecting PC never waits on this read (and never falls back to 手机).
    LaunchedEffect(drawerOpen, pcState?.backend, pcState?.presence?.isOnline) {
        if (drawerOpen && pcState?.backend == PcBackend.PC && pcState?.presence?.isOnline == true) {
            pcController?.retryPcRoster()
        }
    }
    // The drawer stays mounted after the host closes it (selecting a session, a tab,
    // a route) so its close motion can run (spec/ui/v1/interaction.md §1 rule 8);
    // HomeDrawer reports the end of that motion through onClose.
    var drawerMounted by remember { mutableStateOf(false) }
    LaunchedEffect(drawerOpen) { if (drawerOpen) drawerMounted = true }
    LaunchedEffect(nav.selectedTab, botPlatform == null, botStatus) {
        activeDrawerKind = drawerKindForTab(nav.selectedTab)
        if (nav.selectedTab != HomeTab.BOT) {
            botAppearanceOpen = false
        } else if (botPlatform == null && botStatus == BotPlatformStatus.UNAVAILABLE) {
            closeHostDrawer()
            botAppearanceOpen = false
        }
    }
    var webFaceOpened by remember { mutableStateOf(false) }
    // L62: the probe is no longer the home face; it is the host's own surface
    // *at* the home address. Keeping it in the `home` slot (instead of a new
    // route) is deliberate: `PdshRoute` lives in `:lib` and this lane may not
    // extend it, and the probe was always the host's own face rather than a page
    // of §1. The default value is `false`, which is what makes the product home —
    // the session list — the launch face. L72 removed its drawer row (iOS has no
    // such row), so the only entry left is the launch the device scripts already
    // use: `--ez pdsh.face.probe true`.
    var probeOpen by remember { mutableStateOf(engine.probeFaceOnLaunch()) }
    // PC-20261215-bot-reply-notifications visibility gate: the Bot whose chat
    // page is actually on screen (not another tab/route, the recessed Me, or the probe).
    val botChatShowingId: String? =
        if (nav.selectedTab == HomeTab.BOT && nav.current == HomeTab.BOT.root && !probeOpen &&
            hostBack.meLocalOverlay == null &&
            hostBack.revealedSide != com.phonedsh.ui.nav.PdshRevealSide.RIGHT
        ) selectedBot else null
    SideEffect { com.phonedsh.probe.bot.BotReplyVisibility.openBotId = botChatShowingId }
    DisposableEffect(Unit) {
        onDispose { com.phonedsh.probe.bot.BotReplyVisibility.openBotId = null }
    }
    // A reply-notification tap (`phonedsh://bot/<botId>/row/<rowId>`): open that Bot's chat.
    val pendingBotLink by engine.pendingBotLink.collectAsState()
    LaunchedEffect(pendingBotLink, botPlatform != null) {
        val link = pendingBotLink ?: return@LaunchedEffect
        if (botPlatform == null) return@LaunchedEffect
        engine.handleBotDrawer(com.phonedsh.ui.bot.state.BotDrawerIntent.Select(link.first))
        hostBack = hostBack.switchWorkspaceMode(HomeTab.BOT)
        engine.consumeBotLink(link)
    }
    val webFaceOnLaunch = remember { engine.webFaceOnLaunch() }
    // The one fact the home's onboarding card is drawn from. Re-read when this
    // host writes a model service (`settingsRevision`), because a save is what
    // turns the card off — and never on a recomposition alone: reading the
    // Keystore per frame would be a per-frame cost for a value that only a write
    // can change.
    val providerConfigured = remember(settingsRevision, tonoAccountFacts.signedIn) {
        val currentLaunch = ProbeLaunchConfig.active()
        currentLaunch.deepseekBaseUrl != null && (!currentLaunch.modelProxy || currentLaunch.keyFact().status == com.phonedsh.ui.page.ProviderKeyStatus.CONFIGURED)
    }
    // First-run onboarding (BUG-AND-711): the host owns the launch decision so the
    // flow is not drawn once per recomposition. `resumeActive` is the flow's own
    // saved step; `completed` is the durable "already met" bit. A build that
    // already has a model service or a Tono session never blocks the person
    // with a setup they finished on another surface.
    var onboardingOpen by remember { mutableStateOf(false) }
    var onboardingRestoring by remember { mutableStateOf(false) }
    var onboardingIsFirstRun by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        val (resumeActive, completed) = withContext(Dispatchers.IO) {
            OnboardingStore.shouldResume(context) to OnboardingStore.hasCompleted(context)
        }
        onboardingRestoring = resumeActive
        onboardingIsFirstRun = !completed
        val alreadyConfigured = providerConfigured || TonoAccountHost.activeSession()?.hasSession == true
        val shouldLaunch = OnboardingStore.shouldLaunchOnStartup(
            completed = completed,
            resumeActive = resumeActive,
            alreadyConfigured = alreadyConfigured,
            skipFlag = probeOpen || webFaceOnLaunch,
        )
        if (!completed && !resumeActive && alreadyConfigured) {
            withContext(Dispatchers.IO) { OnboardingStore.markCompleted(context) }
        }
        if (shouldLaunch) onboardingOpen = true
    }

    // 重新体验新手引导 owns no state of its own: it drops the saved resume step and
    // reopens the same flow the launch path shows, so the pages that offer it stay
    // honest about what the host can actually do.
    val onboardingScope = rememberCoroutineScope()
    val handleReplayOnboarding: () -> Unit = {
        onboardingScope.launch(Dispatchers.IO) { OnboardingStore.clearResume(context) }
        onboardingRestoring = false
        onboardingIsFirstRun = false
        onboardingOpen = true
    }

    // The host's own voice. A page owns its controls, so this host cannot render
    // a button disabled; what it can do is state the truth on every route that
    // has no write command, and state the outcome of every gesture it cannot
    // complete. A dead button that says nothing reads as a missed tap.
    val routeNote: String? = hostRouteNote(nav.current)
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(NOTICE_MILLIS)
            notice = null
        }
    }
    LaunchedEffect(speechNotice) {
        if (speechNotice != null) {
            delay(NOTICE_MILLIS)
            speechNotice = null
        }
    }

    val hardwareAvatarResolver: (String, String) -> com.phonedsh.ui.icon.HardwareAvatarSpec? = remember(
        engine,
        botPlatform?.roster,
        discoverBoundUnits,
    ) {
        { id, name -> engine.hardwareAvatarForBot(id, name) }
    }

    // 外观 is a real preference here: the stored choice picks the token table for
    // every surface above the page (the probe face draws its own theme and is
    // handed the same resolved answer below). `system` follows the platform.
    CompositionLocalProvider(
        com.phonedsh.ui.icon.LocalBotHardwareAvatarResolver provides hardwareAvatarResolver,
    ) {
    PdshTheme(
        darkTheme = preferences.darkTheme(systemDark),
        languageId = preferences.language?.id,
        typePreferences = UiTypePreferences(
            textSizePt = preferences.textFontSize.toFloat(),
            codeSizePt = preferences.codeFontSize.toFloat(),
            terminalSizePt = preferences.terminalFontSize.toFloat(),
            textFontFamily = resolvePreferenceFont(preferences.textFontFamily),
            codeFontFamily = resolvePreferenceFont(preferences.codeFontFamily),
            terminalFontFamily = resolvePreferenceFont(preferences.terminalFontFamily),
        ),
    ) {
        val tokens = PdshThemeValues.tokens
        // §1 says the Web surface is 引擎就绪时的默认面. This host makes that
        // opt-in (`pdsh.face.web`) instead of unconditional: the demo acceptance
        // waits for the worker and then taps 跑一轮 on the native face, so an
        // automatic switch would take the button off screen and break the demo.
        LaunchedEffect(state, webFaceOnLaunch) {
            if (webFaceOnLaunch && !webFaceOpened && state is EngineHostState.Running) {
                webFaceOpened = true
                pushRoute(PdshRoute.WebSurface)
            }
        }
        // `spec/ui/v1/README.md` §5 back-gesture: one gesture consumes exactly
        // one layer in `interaction.md` §4 rule 5's order (sheet, drawer, stack,
        // root). [BackCoordinator] is that order's only owner; this host supplies
        // the two inner levels a route owns:
        //
        //   * STACK — the rendered page's own inner level (`PdshBackLevel`: a
        //     folder drill-down, an embedded preview), then the route pop;
        //   * SHEET — a mounted `PdshSheet`, whose own inner stack pops before
        //     the sheet closes (§2 rule 9). The sheet layer is backed by the one
        //     [SheetBackHost] this host owns, so page sheets register on the same
        //     decider rather than a per-sheet chain.
        //
        // The probe is the host's own face *at* the home address (L62), not a
        // route: while it is showing, its root back leaves it for the product
        // home. Passing `onExit` only for that case keeps the real root free of a
        // callback, which is what leaves "exit the app" (and the platform's
        // back-to-home animation) to the platform itself.
        val backLevel = remember { PdshBackLevel() }
        val sheetBackHost = remember { SheetBackHost() }
        val sheetBackLayer = remember(sheetBackHost) {
            observingBackLayer(TokenBackLayer.SHEET) { sheetBackHost.dispatch() }
        }
        val stackBackLayer = remember(backLevel) {
            observingBackLayer(TokenBackLayer.STACK) { backLevel.consume() }
        }
        val meChild = !probeOpen && nav.current == PdshRoute.MeTab && backLevel.available
        val rootChildLayer = remember(backLevel) {
            observingBackLayer(TokenBackLayer.ROOT) { backLevel.consume() }
        }
        // Metalio open-device LAN pairing (#280): a full-screen overlay owned by
        // this host, so its own back handler sits beside the drawer/stack layers
        // #262 introduced instead of a page route.
        var metalioConnectOpen by remember { mutableStateOf(false) }
        val activeMetalioController = engine.metalioController
        androidx.activity.compose.BackHandler(enabled = metalioConnectOpen) {
            metalioConnectOpen = false
        }
        BackCoordinator(
            state = hostBack.pushBack,
            onStateChange = { next -> applyPushState(next) },
            layers = remember(sheetBackLayer, stackBackLayer, rootChildLayer, meChild) {
                if (meChild) listOf(sheetBackLayer, stackBackLayer, rootChildLayer) else listOf(sheetBackLayer, stackBackLayer)
            },
            // Only the diagnostic face intercepts the root; anywhere else the
            // platform's default exit stays in charge (`BackCoordinator` then
            // registers no callback at all).
            onExit = if (probeOpen) {
                {
                    probeOpen = false
                    resetTo(PdshRoute.Chat)
                }
            } else {
                null
            },
            enabled = hostBack.pushBack.canConsumeBack || meChild || probeOpen,
        )
        val note = notice ?: speechNotice ?: routeNote
        // tono-account.md §11: the credits notice after a cloud 402.
        val creditsNotice = tonoAccountFacts.creditsNotice
        val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        Box(Modifier.fillMaxSize().background(tokens.colors.selector)) {
            // The one toast (results of save / test / set default), above every page.
            com.phonedsh.ui.surface.PdshToastHost(
                Modifier
                    .zIndex(TOAST_Z_INDEX)
                    .windowInsetsPadding(WindowInsets.statusBars),
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Only a route with a note consumes the status bar here: the
                    // strip painted below then owns that area, and the page's own
                    // statusBarsPadding sees zero instead of pushing the page
                    // header down a second time.
                    .then(
                        if (note != null || creditsNotice != null) {
                            Modifier.windowInsetsPadding(WindowInsets.statusBars)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (note != null) HostNoteBar(text = note)
                if (creditsNotice != null) {
                    CreditsNoticeBar(
                        notice = creditsNotice,
                        claiming = tonoAccountFacts.creditsClaiming,
                        onClaim = { tonoAccount.handle(PdshHostAction.TonoAccountClaimCredits) },
                        onDismiss = { tonoAccount.handle(PdshHostAction.TonoAccountDismissCreditsNotice) },
                    )
                }
                val activeChromeMeeting = meetingRecordingUi.activeRecording?.takeIf { !it.finalized }
                if (!showMeetingRecording && activeChromeMeeting != null) {
                    val chromePaused = activeChromeMeeting.state == com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState.PAUSED ||
                        activeChromeMeeting.state == com.phonedsh.domain.device.tonolink.meeting.MeetingSessionState.PAUSED_BY_CALL
                    com.phonedsh.probe.meeting.MeetingActiveRecordingBanner(
                        elapsedClock = com.phonedsh.domain.device.tonolink.meeting.MeetingSummaryBuilder.formatClock(
                            activeChromeMeeting.durationMs,
                        ),
                        paused = chromePaused,
                        languageId = meetingLanguageId,
                        onOpen = { showMeetingRecording = true },
                        onStopClick = { confirmStopMeetingFromChrome = true },
                    )
                }
                // Full-screen immersive navigation without a bottom HomeTabBar (BUG-AND-730):
                // Me lives in the fixed drawer footer, Discover lives on BotChatPage's
                // top-right leading button, and Bot ⇄ DSH switching lives inside Me.
                // Bottom safe-area / IME insets are consumed directly by PdshChatScaffold
                // and each pushed page without bottom-bar mount/unmount jumps.
                val showBotTab = shouldShowBotTab(botPlatform != null, botStatus)
                val showBotPlaceholder = shouldShowBotLoadingPlaceholder(
                    selectedTab = nav.selectedTab,
                    currentRoute = nav.current,
                    hasBotPlatform = botPlatform != null,
                    status = botStatus,
                )
                val isAtChatRoot = nav.current == PdshRoute.Chat && !probeOpen && hostBack.meLocalOverlay == null
                // 勿扰 / 夜间安静 (P09 `bot-info.md`): the global ProactiveSettings every Bot
                // scheduler reads through its settingsProvider on each evaluation.
                var quietSettings by remember { mutableStateOf<com.phonedsh.ui.page.QuietSettingsState?>(null) }
                LaunchedEffect(Unit) {
                    quietSettings = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { engine.appBotRuntime?.proactiveSettings?.load()?.normalized() }.getOrNull()
                    }?.let { com.phonedsh.ui.page.QuietSettingsState(it.dnd, it.quietStart, it.quietEnd) }
                }
                val botNeedsModelSetup = !providerConfigured && !tonoAccountFacts.signedIn
                LaunchedEffect(botNeedsModelSetup, state) {
                    if (!botNeedsModelSetup && state is EngineHostState.Running) {
                        engine.appBotRuntime?.wakePendingOnboardings(botPlatform?.context?.botID)
                    }
                }
                val handleQuietSettingsChange: (com.phonedsh.ui.page.QuietSettingsState) -> Unit = { next ->
                    providerProbeScope.launch {
                        val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching {
                                val store = checkNotNull(engine.appBotRuntime?.proactiveSettings)
                                store.save(store.load().copy(dnd = next.dnd, quietStart = next.quietStart, quietEnd = next.quietEnd))
                                store.load().normalized()
                            }
                        }
                        saved.onSuccess { quietSettings = com.phonedsh.ui.page.QuietSettingsState(it.dnd, it.quietStart, it.quietEnd) }
                            .onFailure { Log.w("PdshHostShell", "quiet settings save failed: ${it.javaClass.simpleName}") }
                    }
                }
                val handleSettingsWrite: (SettingsWrite) -> Unit = { write ->
                    if (write is SettingsWrite.DefaultPermissionTier) {
                        providerProbeScope.launch {
                            val result = runCatching { engine.writeDefaultPermissionTier(write.tier) }
                            if (result.isSuccess) {
                                coordinator.bumpSettingsRevision()
                                notice = null
                            } else {
                                notice = "新会话默认权限没有保存：${result.exceptionOrNull()?.message ?: "未确认"}"
                            }
                        }
                    } else {
                        val change = when (write) {
                            is SettingsWrite.BackgroundKeepAlive -> ConfirmedPreferenceChange.BackgroundKeepAlive(write.value)
                            is SettingsWrite.BusyEnter -> ConfirmedPreferenceChange.BusyEnterMode(write.mode)
                            is SettingsWrite.DefaultPermissionTier -> null
                        }
                        if (change == null) {
                            notice = "本宿主没有保存「${settingsWriteLabel(write)}」的命令，本次没有保存"
                        } else {
                            providerProbeScope.launch {
                                val receipt = engine.writePreferenceConfirmed(
                                    StateRequestId(UUID.randomUUID().toString()), change,
                                )
                                if (receipt.outcome is PreferenceWriteOutcome.Persisted) {
                                    Log.i(TAG_NAV, "PREF_WRITE ${write.wire}")
                                    coordinator.bumpSettingsRevision()
                                } else notice = "保存「${settingsWriteLabel(write)}」失败，本次未确认"
                            }
                        }
                    }
                }
                val handlePreferenceWrite: (SettingsPreferenceChoice) -> Unit = { choice ->
                    val change = engine.confirmedPreferenceChange(choice.rowId, choice.optionId)
                    if (change == null) {
                        notice = "本宿主没有保存「${preferenceRowLabel(choice.rowId)}」的命令，本次没有保存"
                    } else providerProbeScope.launch {
                        val receipt = engine.writePreferenceConfirmed(
                            StateRequestId(UUID.randomUUID().toString()), change,
                        )
                        if (receipt.outcome is PreferenceWriteOutcome.Persisted) {
                            Log.i(TAG_NAV, "PREF_WRITE ${choice.rowId}=${choice.optionId}")
                            coordinator.bumpSettingsRevision()
                        } else notice = "保存「${preferenceRowLabel(choice.rowId)}」失败，本次未确认"
                    }
                }
                val handleSelectFontFamily: (String, String) -> Unit = { rowId, family ->
                    val role = when (rowId) {
                        SettingsScreenState.TEXT_FONT_SIZE_ROW_ID -> FontRole.TEXT
                        SettingsScreenState.CODE_FONT_SIZE_ROW_ID -> FontRole.CODE
                        SettingsScreenState.TERMINAL_FONT_SIZE_ROW_ID -> FontRole.TERMINAL
                        else -> null
                    }
                    if (role == null) {
                        notice = "本宿主无法保存这个字体角色，本次没有保存"
                    } else providerProbeScope.launch {
                        val receipt = engine.writePreferenceConfirmed(
                            StateRequestId(UUID.randomUUID().toString()),
                            ConfirmedPreferenceChange.FontFamily(role, family),
                        )
                        if (receipt.outcome is PreferenceWriteOutcome.Persisted) coordinator.bumpSettingsRevision()
                        else notice = "字体偏好保存失败，本次未确认"
                    }
                }
                val handleToggleDeveloperTools: (Boolean) -> Unit = { value ->
                    providerProbeScope.launch {
                        val receipt = engine.writePreferenceConfirmed(
                            StateRequestId(UUID.randomUUID().toString()), ConfirmedPreferenceChange.DeveloperTools(value),
                        )
                        if (receipt.outcome is PreferenceWriteOutcome.Persisted) {
                            Log.i(TAG_NAV, "PREF_WRITE ${SettingsScreenState.DEVELOPER_TOOLS_ROW_ID}=$value")
                            coordinator.bumpSettingsRevision()
                        } else notice = "保存显示代码工作视图失败，本次未确认"
                    }
                }
                Box(Modifier.weight(1f)) {
                    com.phonedsh.ui.nav.PdshRecessedNavContainer(
                        revealedSide = hostBack.revealedSide,
                        onRevealedSideChange = { side ->
                            if (side == com.phonedsh.ui.nav.PdshRevealSide.LEFT) {
                                activeDrawerKind = drawerKindForTab(nav.selectedTab)
                            }
                            hostBack = if (side == com.phonedsh.ui.nav.PdshRevealSide.NONE) {
                                hostBack.closeSide()
                            } else {
                                hostBack.openSide(side)
                            }
                        },
                        gesturesEnabled = isAtChatRoot && !showBotPlaceholder && !botAppearanceOpen,
                        snapHidden = !isAtChatRoot,
                        bottomBar = if (showBotTab && com.phonedsh.ui.nav.ProductSurface.SHOWS_DSH_WORKSPACE) {
                            {
                                com.phonedsh.ui.nav.WorkspaceModeBottomBar(
                                    currentIsBot = nav.selectedTab == HomeTab.BOT,
                                    onSelectBot = {
                                        activeDrawerKind = HostDrawerKind.BOT
                                        hostBack = if (hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.LEFT) {
                                            hostBack.switchWorkspaceModeFromSidebar(HomeTab.BOT)
                                        } else {
                                            hostBack.switchWorkspaceMode(HomeTab.BOT)
                                        }
                                    },
                                    onSelectDsh = {
                                        activeDrawerKind = HostDrawerKind.DSH
                                        hostBack = if (hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.LEFT) {
                                            hostBack.switchWorkspaceModeFromSidebar(HomeTab.TASKS)
                                        } else {
                                            hostBack.switchWorkspaceMode(HomeTab.TASKS)
                                        }
                                    },
                                    languageId = preferences.language.id,
                                )
                            }
                        } else null,
                        leftUnderContent = { dismissLeft ->
                            val activeBot = botPlatform
                            if (nav.selectedTab == HomeTab.BOT && activeBot != null) {
                                com.phonedsh.ui.bot.page.drawer.BotDrawer(
                                    entries = activeBot.roster,
                                    selection = activeBot.context.botID,
                                    isOpen = hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.LEFT,
                                    recessed = true,
                                    handleBack = false,
                                    fish = { lifecycle, appearance, crowned, size, paused, modifier ->
                                        com.phonedsh.ui.bot.fish.BotFishView(
                                            lifecycle, appearance, crowned, size, paused, modifier,
                                        )
                                    },
                                    onIntent = { intent ->
                                        when (intent) {
                                            com.phonedsh.ui.bot.state.BotDrawerIntent.Close -> dismissLeft()
                                            is com.phonedsh.ui.bot.state.BotDrawerIntent.Appearance -> {
                                                dismissLeft()
                                                botAppearanceOpen = true
                                            }
                                            else -> {
                                                engine.handleBotDrawer(intent)
                                                if (shouldDismissLeftSidebarForBotIntent(intent)) {
                                                    dismissLeft()
                                                }
                                            }
                                        }
                                    },
                                    onClose = dismissLeft,
                                )
                            } else {
                                val drawerFolders = uiState.drawerFolders
                                val drawerRecords = uiState.drawerRecords
                                val groupedIds = drawerFolders.orEmpty().map { it.id }.toSet()
                                val nowMs = System.currentTimeMillis()
                                val zone = java.time.ZoneId.systemDefault()
                                val drawerLanguageId = preferences.language.id
                                fun drawerSession(record: ChatRecord) = HomeDrawerSession(
                                    id = record.id,
                                    title = record.title.ifBlank { UiStrings.SESSION_TITLE_NEW },
                                    relativeTime = com.phonedsh.ui.page.relativeTime(
                                        record.updatedAtMs,
                                        nowMs,
                                        zone,
                                        languageId = drawerLanguageId,
                                    ),
                                    running = record.id == chatUi.chatId && chatUi.running,
                                )
                                val drawerFacts = HomeDrawerFacts(
                                    folders = drawerFolders?.map { folder ->
                                        HomeDrawerFolder(
                                            id = folder.id,
                                            title = folder.name,
                                            isDefault = folder.id == ChatSessionStore.DEFAULT_WORKSPACE_GROUP_ID,
                                            sessions = drawerRecords.orEmpty().filter { !it.archived && it.workspaceGroupId == folder.id }
                                                .sortedByDescending { it.updatedAtMs }
                                                .map(::drawerSession),
                                        )
                                    },
                                    unassignedSessions = drawerRecords?.filter {
                                        !it.archived && (it.workspaceGroupId == null || it.workspaceGroupId !in groupedIds)
                                    }?.sortedByDescending { it.updatedAtMs }
                                        ?.map(::drawerSession),
                                    activeSessionId = chatUi.chatId.takeIf(String::isNotBlank),
                                    languageId = preferences.language?.id,
                                    engine = when {
                                        chatScreenState.empty == com.phonedsh.ui.state.ChatEmpty.PROVIDER_SETUP -> HomeDrawerEngineState.CONFIGURATION_REQUIRED
                                        state is EngineHostState.Running -> HomeDrawerEngineState.READY
                                        state == EngineHostState.Starting -> HomeDrawerEngineState.STARTING
                                        state == EngineHostState.Stopped -> if (providerConfigured) HomeDrawerEngineState.STOPPED else HomeDrawerEngineState.CONFIGURATION_REQUIRED
                                        else -> HomeDrawerEngineState.UNKNOWN
                                    },
                                    newSessionBlockedReason = when {
                                        state !is EngineHostState.Running -> UiStrings.SESSIONS_NEW_BLOCKED_ENGINE
                                        chatUi.running -> UiStrings.DRAWER_NEW_BLOCKED_TURN
                                        else -> null
                                    },
                                    failure = if (pcDrawerState.selected == PcDrawerBackend.PC) pcNewSessionFailure else uiState.drawerSnapshotFailure,
                                )
                                val legacyCollapsed = remember(preferences.collapsedWorkspaceFolders) {
                                    if (preferences.collapsedWorkspaceFolders == null) {
                                        runCatching {
                                            context.getSharedPreferences("phone-dsh-home-drawer", android.content.Context.MODE_PRIVATE)
                                                .getStringSet(com.phonedsh.ui.nav.HomeDrawerState.COLLAPSED_FOLDERS_KEY, null)?.toSet()
                                        }.getOrNull()
                                    } else null
                                }
                                LaunchedEffect(preferences.collapsedWorkspaceFolders, legacyCollapsed) {
                                    if (preferences.collapsedWorkspaceFolders == null && !legacyCollapsed.isNullOrEmpty()) {
                                        engine.writePreferenceConfirmed(
                                            StateRequestId(UUID.randomUUID().toString()),
                                            ConfirmedPreferenceChange.CollapsedWorkspaceFolders(legacyCollapsed),
                                        )
                                    }
                                }
                                val drawerUiState = rememberHomeDrawerUiState(
                                    collapsedFolderIds = preferences.collapsedWorkspaceFolders ?: legacyCollapsed.orEmpty(),
                                    onCollapsedFolderIdsChanged = { ids ->
                                        val receipt = engine.writePreferenceConfirmed(
                                            StateRequestId(UUID.randomUUID().toString()),
                                            ConfirmedPreferenceChange.CollapsedWorkspaceFolders(ids),
                                        )
                                        receipt.outcome is PreferenceWriteOutcome.Persisted
                                    },
                                )
                                HomeDrawer(
                                    facts = drawerFacts,
                                    isOpen = hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.LEFT,
                                    recessed = true,
                                    state = drawerUiState,
                                    handleBack = false,
                                    onClose = dismissLeft,
                                    onCreateSession = {
                                        if (pcDrawerState.selected == PcDrawerBackend.PC) {
                                            when (val result = withContext(Dispatchers.IO) { pcController?.createSession() }) {
                                                is PcNewSessionOutcome.Created -> {
                                                    pcNewSessionFailure = null
                                                    val machineId = pcController?.state?.value?.record?.machineId
                                                    if (machineId != null) {
                                                        navigateFromDrawer(PdshRoute.PcSessionHistory(machineId, result.sessionId, "电脑会话"))
                                                    }
                                                    true
                                                }
                                                is PcNewSessionOutcome.Failed -> {
                                                    pcNewSessionFailure = result.error.message
                                                    false
                                                }
                                                null -> {
                                                    pcNewSessionFailure = "电脑连接不可用。"
                                                    false
                                                }
                                            }
                                        } else {
                                            val requestId = StateRequestId(UUID.randomUUID().toString())
                                            val receipt = engine.newChatSessionConfirmed(requestId)
                                            val created = receipt.confirms(requestId, receipt.sessionId, null)
                                            if (created) {
                                                notice = null
                                                resetTo(PdshRoute.Chat)
                                                dismissLeft()
                                                coordinator.bumpSettingsRevision()
                                            } else {
                                                coordinator.setDrawerFailure("新会话没有创建成功，列表未改变。请重试。")
                                            }
                                            created
                                        }
                                    },
                                    onCreateSessionInFolder = { folderId ->
                                        val requestId = StateRequestId("ui.drawer.new-session.${UUID.randomUUID()}")
                                        val receipt = engine.newChatSessionConfirmed(requestId, folderId)
                                        val created = receipt.confirms(requestId, receipt.sessionId, null)
                                        if (created) {
                                            notice = null
                                            coordinator.setDrawerFailure(null)
                                            resetTo(PdshRoute.Chat)
                                            dismissLeft()
                                            coordinator.bumpSettingsRevision()
                                        }
                                        created
                                    },
                                    onMutation = { command ->
                                        val receipt = when (command) {
                                            is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderCreate,
                                            is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderRename,
                                            is com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderDelete ->
                                                coordinator.executeWorkspaceCommand(command)
                                            is com.phonedsh.ui.nav.PdshUiHostCommand.SessionRename -> {
                                                val r = withContext(Dispatchers.IO) { applyHostSessionCommand(engine.chatStore, command) }
                                                if (r?.confirms(command.requestId, command.sessionId, null) == true) {
                                                    engine.reloadChatMetadata()
                                                    coordinator.bumpSettingsRevision()
                                                    coordinator.setDrawerFailure(null)
                                                }
                                                r
                                            }
                                            else -> null
                                        }
                                        receipt
                                    },
                                    onRetry = {
                                        if (pcDrawerState.selected == PcDrawerBackend.PC) {
                                            pcNewSessionFailure = null
                                            pcController?.retryPcRoster()
                                        } else {
                                            coordinator.refreshWorkspaces()
                                        }
                                    },
                                    onOpenSession = { id ->
                                        coordinator.setDrawerFailure(null)
                                        engine.openChatSession(id)
                                        notice = null
                                        resetTo(PdshRoute.Chat)
                                        dismissLeft()
                                    },
                                    onArchiveSession = { request: HomeDrawerArchiveRequest ->
                                        if (!canArchiveSession(request.sessionId, chatUi.chatId, chatUi.running)) {
                                            HomeDrawerArchiveResult.Failed(
                                                request.requestId,
                                                request.sessionId,
                                                ARCHIVE_RUNNING_SESSION_MESSAGE,
                                            )
                                        } else {
                                            val receipt = withContext(Dispatchers.IO) {
                                                applyHostSessionCommand(
                                                    engine.chatStore,
                                                    com.phonedsh.ui.nav.PdshUiHostCommand.SessionArchive(
                                                        request.sessionId,
                                                        StateRequestId(request.requestId),
                                                    ),
                                                )
                                            }
                                            if (receipt?.requestId?.value == request.requestId &&
                                                receipt.sessionId == request.sessionId && receipt.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED
                                            ) {
                                                engine.reloadChatMetadata()
                                                engine.refreshSessions()
                                                coordinator.bumpSettingsRevision()
                                                HomeDrawerArchiveResult.Archived(request.requestId, request.sessionId)
                                            } else {
                                                HomeDrawerArchiveResult.Failed(request.requestId, request.sessionId, "归档未确认，原会话仍保留")
                                            }
                                        }
                                    },
                                    pcDrawer = pcDrawerState,
                                    onSelectPcBackend = pcWiring::onSelectBackend,
                                    onOpenPcPairing = { navigateFromDrawer(PdshRoute.PcPairing) },
                                    onRetryPc = pcWiring::onRetryRoster,
                                    onOpenConnectedComputer = { navigateFromDrawer(PdshRoute.ConnectedComputer) },
                                    onOpenPcSession = { sessionId ->
                                        val machineId = pcState?.record?.machineId
                                        if (machineId.isNullOrBlank()) {
                                            notice = "电脑未配对，无法打开这个会话。"
                                        } else {
                                            val title = pcDrawerState.sessions.firstOrNull { it.id == sessionId }
                                                ?.title?.takeIf { it.isNotBlank() }
                                                ?: "电脑会话"
                                            navigateFromDrawer(PdshRoute.PcSessionHistory(machineId, sessionId, title))
                                        }
                                    },
                                )
                            }
                        },
                        rightUnderContent = { dismissRight ->
                            val rightOpen = isAtChatRoot &&
                                hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT
                            val frozenMeFacts = remember { mutableStateOf(shownFacts) }
                            val lastMeSettingsRev = remember { mutableIntStateOf(settingsRevision) }
                            if (rightOpen || settingsRevision != lastMeSettingsRev.intValue) {
                                frozenMeFacts.value = shownFacts
                                lastMeSettingsRev.intValue = settingsRevision
                            }
                            com.phonedsh.ui.nav.PdshRecessedMePanel(
                                facts = frozenMeFacts.value,
                                onClose = dismissRight,
                                onNavigate = { route -> hostBack = hostBack.pushFromMe(route) },
                                onHostAction = { action ->
                                    if (action == PdshHostAction.RestartRuntime) {
                                        onStart()
                                    }
                                },
                                onOpenLocalOverlay = { overlay ->
                                    hostBack = hostBack.openMeLocalOverlay(overlay)
                                },
                                onSettingsWrite = handleSettingsWrite,
                                onPreferenceWrite = handlePreferenceWrite,
                                onSelectFontFamily = handleSelectFontFamily,
                                onToggleDeveloperTools = handleToggleDeveloperTools,
                                quietSettings = quietSettings,
                                onQuietSettingsChange = handleQuietSettingsChange,
                                connectedComputerValue = pcConnectedValue,
                                currentWorkspaceIsBot = nav.selectedTab == HomeTab.BOT,
                                onSelectWorkspaceMode = if (showBotTab) {
                                    { target ->
                                        hostBack = hostBack.switchWorkspaceMode(target)
                                    }
                                } else null,
                                // The same rows the Settings route wires (PdshNavHost below); without
                                // them the panel showed both rows disabled.
                                onOpenMeetingRecording = { showMeetingRecording = true },
                                meetingRecordingSummary = meetingRecordingSummary,
                                onOpenBuiltInBrowser = { browserHost.openBrowserUi() },
                                builtInBrowserSummary = browserShellState.summaryLabel,
                            )
                        },
                        chatContent = {
                    val showPcWorkspacePlaceholder = shouldShowPcWorkspaceChatPlaceholder(
                        showBotPlaceholder = showBotPlaceholder,
                        selectedTab = nav.selectedTab,
                        currentRoute = nav.current,
                        pcBackend = pcDrawerState.selected,
                        probeOpen = probeOpen,
                    )
                    if (showBotPlaceholder) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(tokens.colors.page),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "正在准备智能体…",
                                style = PdshThemeValues.type.body.copy(color = tokens.colors.textSecondary),
                            )
                        }
                    } else if (showPcWorkspacePlaceholder) {
                        com.phonedsh.ui.nav.PcWorkspaceChatPlaceholder(
                            state = pcDrawerState,
                            peerName = pcState?.record?.name,
                            onOpenDrawer = { openHostDrawer(HostDrawerKind.DSH) },
                            onOpenSettings = { hostBack = hostBack.openSide(com.phonedsh.ui.nav.PdshRevealSide.RIGHT) },
                            onPair = { navigateFromDrawer(PdshRoute.PcPairing) },
                            onRetry = pcWiring::onRetryRoster,
                            onSwitchToPhone = { pcWiring.onSelectBackend(PcDrawerBackend.PHONE) },
                            onCreatePcSession = if (pcController != null && pcState?.presence?.isOnline == true) {
                                {
                                    providerProbeScope.launch {
                                        when (val result = withContext(Dispatchers.IO) { pcController.createSession() }) {
                                            is PcNewSessionOutcome.Created -> {
                                                pcNewSessionFailure = null
                                                val machineId = pcController.state.value.record?.machineId
                                                if (machineId != null) {
                                                    navigateFromDrawer(PdshRoute.PcSessionHistory(machineId, result.sessionId, "电脑会话"))
                                                }
                                            }
                                            is PcNewSessionOutcome.Failed -> {
                                                pcNewSessionFailure = result.error.message
                                                notice = result.error.message
                                            }
                                        }
                                    }
                                }
                            } else null,
                            onOpenConnectedComputer = if (pcState?.record != null) {
                                { navigateFromDrawer(PdshRoute.ConnectedComputer) }
                            } else null,
                        )
                    } else CompositionLocalProvider(com.phonedsh.ui.page.LocalWebSearchSavedBase provides searchBase) {
                    PdshNavHost(
                        nav = nav,
                        facts = shownFacts,
                        onOpenMeetingRecording = { showMeetingRecording = true },
                        meetingRecordingSummary = meetingRecordingSummary,
                        onReplayOnboarding = handleReplayOnboarding,
                        onOpenMeetingTranscript = { showMeetingRecording = true },
                        currentWorkspaceIsBot = nav.selectedTab == HomeTab.BOT,
                        meRevealed = hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.RIGHT,
                        onSelectWorkspaceMode = if (showBotTab) {
                            { target ->
                                hostBack = hostBack.switchWorkspaceMode(target)
                            }
                        } else null,
                        discoverNearbyCandidates = visibleDiscoverNearbyCandidates,
                        discoverNearbyScanning = discoverNearbyScanning,
                        onStartDiscoverNearbyScan = deviceDiscoveryWiring::startDiscoverNearbyScan,
                        onStopDiscoverNearbyScan = deviceDiscoveryWiring::stopDiscoverNearbyScan,
                        onConnectDiscoverNearby = { candidate ->
                            deviceDiscoveryWiring.connectNearby(
                                candidate = candidate,
                                onConnectedBot = { botId ->
                                    // 去对话, or a pairing that just finished: open the device's
                                    // Bot chat. If the user already left 发现 while pairing ran,
                                    // only select the Bot and leave their current page alone.
                                    if (hostBack.nav.current == PdshRoute.Discover) {
                                        openDeviceBotChat(botId)
                                    } else {
                                        engine.handleBotDrawer(com.phonedsh.ui.bot.state.BotDrawerIntent.Select(botId))
                                    }
                                },
                                onHandoff = { handoff ->
                                    when (handoff) {
                                        is com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring.DeviceConnectHandoff.OpenMetalioLanConnect ->
                                            metalioConnectOpen = true
                                        is com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring.DeviceConnectHandoff.OpenConnectionPage ->
                                            navigateFromDrawer(discoverHandoffRoute(handoff.candidate.category))
                                    }
                                },
                            )
                        },
                        discoverBoundUnits = discoverBoundUnits,
                        onOpenBoundDiscoverBot = { unit -> openDeviceBotChat(unit.botId) },
                        botDeviceConnectPhases = deviceConnectPhases,
                        onBotConnectCandidate = { _, candidate ->
                            // The in-chat `device_connect` card: native pairing with live
                            // phases; on success the card turns into 去对话 (iOS `BotCardView`
                            // + `DeviceDiscoveryCoordinator.connect`).
                            deviceDiscoveryWiring.connectCandidate(
                                candidate = candidate,
                                onHandoff = { handoff ->
                                    when (handoff) {
                                        is com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring.DeviceConnectHandoff.OpenMetalioLanConnect ->
                                            metalioConnectOpen = true
                                        is com.phonedsh.probe.bot.AndroidDeviceDiscoveryWiring.DeviceConnectHandoff.OpenConnectionPage ->
                                            navigateFromDrawer(discoverHandoffRoute(handoff.candidate.category))
                                    }
                                },
                            )
                        },
                        onReconnectBoundDiscoverDevice = { unit ->
                            deviceDiscoveryWiring.reconnectBoundUnit(unit) { target ->
                                val controller = engine.metalioController ?: return@reconnectBoundUnit "Metalio 不可用"
                                val state = controller.state.value
                                val device = state.boundDevices.firstOrNull { dev ->
                                    target.hardwareLabel.isNotBlank() &&
                                        (dev.host.contains(target.hardwareLabel, ignoreCase = true) ||
                                            dev.url?.contains(target.hardwareLabel, ignoreCase = true) == true)
                                } ?: state.boundDevices.firstOrNull()
                                val raw = device?.url ?: device?.host ?: state.lastHost.ifBlank { null }
                                    ?: return@reconnectBoundUnit "找不到这台墨水屏的地址，请手动输入地址"
                                controller.connect(raw).exceptionOrNull()?.let { it.message ?: "连接墨水屏失败" }
                            }
                        },
                        onDeleteBoundDiscoverDevice = { unit ->
                            deviceDiscoveryWiring.deleteBoundUnit(
                                unit = unit,
                                deleteBot = { id -> engine.handleBotDrawer(com.phonedsh.ui.bot.state.BotDrawerIntent.Delete(id)) },
                                onLastMetalioRemoved = { engine.metalioController?.disconnect(clearSavedHost = true) },
                            )
                        },
                        onDisconnectBoundDiscoverDevice = { engine.metalioController?.disconnect(clearSavedHost = false) },
                        onPairDiscoverMetalio = { candidate ->
                            val controller = engine.metalioController
                            val host = candidate.address?.trim().orEmpty()
                            if (controller == null || host.isEmpty()) {
                                metalioConnectOpen = true
                            } else {
                                discoverMetalioPairingHost = host
                                controller.startLanPairing(
                                    host = host,
                                    port = candidate.port ?: 443,
                                    onApproved = { snap ->
                                        providerProbeScope.launch {
                                            discoverMetalioPairingHost = null
                                            val title = controller.state.value.deviceTitle.ifBlank { candidate.name }
                                            if (engine.ensureAndSelectMetalioBot(host = snap.host, label = title)) {
                                                showBotChat()
                                            }
                                        }
                                    },
                                )
                            }
                        },
                        discoverMetalioPairingStatus = discoverMetalioPairingStatus,
                        onCancelDiscoverMetalioPairing = {
                            discoverMetalioPairingHost = null
                            engine.metalioController?.cancelLanPairing()
                        },
                        onOpenMetalioConnect = { metalioConnectOpen = true },
                        lostSendsBanner = {
                            val lost by engine.lostSends.collectAsState()
                            LostSendBanner(lost, chatUi.workerSessionId) { rpcId, target ->
                                providerProbeScope.launch {
                                    try { engine.recoverLostSend(rpcId, target) }
                                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                    catch (_: Exception) { notice = "无法处理这条待发送消息，请重试" }
                                }
                            }
                        },
                        botDriver = botPlatform?.driver,
                        botHasOnlineDevices = discoverBoundUnits.any { it.online },
                        onOpenBotDrawer = { openHostDrawer(HostDrawerKind.BOT) },
                        botModelProviderPromptProvider = {
                            val currentLaunch = ProbeLaunchConfig.active()
                            val keyState = currentLaunch.credentialAccount?.let { ApiKeyStore.activeState(it) }
                            val signedIn = TonoAccountHost.activeSession()?.hasSession == true || tonoAccountFacts.signedIn
                            resolveBotModelProviderPrompt(currentLaunch, keyState, signedIn)
                        },
                        botModelProviderRefreshKey = Pair(
                            settingsRevision,
                            tonoAccountFacts.signedIn,
                        ),
                        botFish = { lifecycle, appearance, crowned, size, paused, modifier ->
                            com.phonedsh.ui.bot.fish.BotFishView(lifecycle, appearance, crowned, size, paused, modifier)
                        },
                        onBotAppearanceIntent = { intent -> botPlatform?.context?.botID?.let { engine.updateBotAppearance(it, intent) } },
                        botInfoState = info,
                        onBotInfoIntent = ::handleInfo,
                        onOpenBotPath = { path -> navigateFromDrawer(PdshRoute.Preview(path)) },
                        onOpenBotUrl = { raw ->
                            val uri = android.net.Uri.parse(raw)
                            if (uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty()) {
                                try {
                                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                                        .addCategory(android.content.Intent.CATEGORY_BROWSABLE))
                                } catch (_: android.content.ActivityNotFoundException) { notice = "没有可以打开此链接的浏览器" }
                            } else notice = "无法打开此链接"
                        },
                        onSelectBot = { id ->
                            if (botPlatform?.roster?.any { it.id == id } == true) {
                                engine.handleBotDrawer(com.phonedsh.ui.bot.state.BotDrawerIntent.Select(id))
                                if (hostBack.revealedSide == com.phonedsh.ui.nav.PdshRevealSide.LEFT) {
                                    closeHostDrawer()
                                }
                            } else notice = "找不到这个 Bot"
                        },
                        onRescanDeviceConnect = engine::refreshDeviceConnectCard,
                        botNextSteps = engine.botNextSteps,
                        botContext = botPlatform?.context
                            ?: com.phonedsh.ui.bot.state.BotUiContext(
                                botID = "main",
                                botName = "Bot",
                            ),
                        botAppearance = botPlatform?.appearance
                            ?: com.phonedsh.bot.profile.BotFishAppearance.CLASSIC,
                        botRoster = botPlatform?.roster ?: emptyList(),
                        onBotDrawerIntent = engine::handleBotDrawer,
                        botIsMainBot = botPlatform?.isMainBot ?: true,
                        botDescription = botPlatform?.description.orEmpty(),
                        quietSettings = quietSettings,
                        onQuietSettingsChange = handleQuietSettingsChange,
                        botNeedsModelSetup = botNeedsModelSetup,
                        // §2 rule 9 / §4 rule 5: the same chain the SHEET layer
                        // above dispatches to, so a page-owned or route-presented
                        // sheet is the layer this host's back closes first.
                        sheetBackHost = sheetBackHost,
                        onNavigate = { route ->
                            navigateFromDrawer(route)
                        },
                        onBack = { popRoute() },
                        onHome = {
                            // 原生恢复 returns to the *product* home, never back
                            // into the diagnostic face the person left open.
                            probeOpen = false
                            resetTo(PdshRoute.Chat)
                        },
                        onEgressSettings = if (engine.usesProductNetworkSettings) engine::editNetworkSettings else null,
                        onOpenTvBot = if ((androidAdbFacts.enabled && androidAdbFacts.host.isNotBlank()) ||
                            engine.appBotRuntime?.hasAndroidTvBots() == true
                        ) {
                            {
                                providerProbeScope.launch {
                                    val host = androidAdbFacts.host.trim()
                                    val deviceId = if (host.isEmpty()) null else if (androidAdbFacts.port == 5555) host else "$host:${androidAdbFacts.port}"
                                    val botId = withContext(Dispatchers.IO) {
                                        engine.appBotRuntime?.ensureAndSelectAndroidTvBot(deviceId, host.ifEmpty { null })
                                    }
                                    if (botId != null) {
                                        notice = null
                                        hostBack = hostBack.resetTo(PdshRoute.Chat, HomeTab.BOT)
                                    } else {
                                        notice = "Bot 运行时尚未就绪，请返回聊天页等待初始化完成。"
                                    }
                                }
                            }
                        } else null,
                        onOpenTvMotionController = if ((androidAdbFacts.enabled && androidAdbFacts.host.isNotBlank()) ||
                            engine.appBotRuntime?.hasAndroidTvBots() == true
                        ) {
                            { showTvMotionController = true }
                        } else null,
                        onHostAction = { action ->
                            // L72: one action is a navigation edge, not a handoff —
                            // `OpenWorkspaceFiles` is the documented "this folder
                            // asked for its file listing" gesture, and the page it
                            // names is a route this host already renders. It is
                            // dispatched by the 开发者工具 index's 工作文件夹 row, so
                            // the person lands on the files page with one back to
                            // the index (the drawer no longer carries either page).
                            if (action == PdshHostAction.OpenBluetoothSettings) {
                                runCatching {
                                    val intent = if (bluetoothFacts.status.contains("权限")) {
                                        android.content.Intent(
                                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            android.net.Uri.fromParts("package", context.packageName, null),
                                        )
                                    } else {
                                        android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                                    }.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(intent)
                                }.onFailure {
                                    notice = voiceText("无法打开系统蓝牙设置", "Unable to open Bluetooth settings")
                                }
                            } else if (action.wire.startsWith("bluetooth.")) {
                                // The page owns its result line (结果); no host note.
                                bleDevices.handle(action)
                            } else if (action.wire.startsWith("ssh.")) {
                                // The page owns its result lines; no host note.
                                sshSettings.handle(action)
                            } else if (action.wire.startsWith("androidAdb.")) {
                                // The page owns its 连接状态 line; no host note.
                                androidAdb.handle(action)
                            } else if (action is PdshHostAction.GmailConnector) {
                                // The page owns its notices; no host note.
                                gmailConnector.setLanguage(preferences.language.id)
                                gmailConnector.handle(action.action)
                            } else if (action is PdshHostAction.MailConnector) {
                                // The page owns its error line; no host note.
                                mailConnector.handle(action.action)
                            } else if (action is PdshHostAction.TencentDocsConnector) {
                                tencentDocsConnector.handle(action.action)
                            } else if (action is PdshHostAction.GitHubConnector) {
                                githubConnector.setLanguage(preferences.language.id)
                                githubConnector.handle(action.action)
                            } else if (action is PdshHostAction.OpenModelService) {
                                voiceFacts = voiceFacts.copy(
                                    requestedKind = action.kind,
                                    requestNonce = voiceFacts.requestNonce + 1,
                                )
                                pushRoute(PdshRoute.ModelProvider)
                            } else if (action.wire.startsWith("tonoAccount.")) {
                                // The page owns its status line; no host note.
                                tonoAccount.handle(action)
                            } else if (action is PdshHostAction.LanScan) {
                                // The page owns its status line; no host note.
                                lanDiscovery.handle(action)
                            } else if (action is PdshHostAction.OpenWorkspaceFiles) {
                                notice = null
                                pushRoute(PdshRoute.Files(action.id.ifBlank { null }))
                            } else if (action == PdshHostAction.RestartRuntime) {
                                engine.restartChatEngine()
                                notice = null
                            } else if (action == PdshHostAction.RefreshConfiguration) {
                                providerProbeScope.launch {
                                    notice = engine.refreshConfiguration()
                                        ?: "已重新读取本会话设置"
                                }
                            } else if (action is PdshHostAction.SaveConfigurationGroup) {
                                providerProbeScope.launch {
                                    val error = engine.saveConfigurationGroup(action.namespace, action.patch)
                                    notice = error ?: "已保存本会话设置"
                                }
                            } else if (action is PdshHostAction.ResetConfigurationField) {
                                providerProbeScope.launch {
                                    val error = engine.resetConfigurationField(action.namespace, action.field)
                                    notice = error ?: "已恢复 DSH 默认值"
                                }
                            } else if (action is PdshHostAction.SaveDefaultPermission) {
                                providerProbeScope.launch {
                                    val error = engine.saveDefaultPermission(action.modeId)
                                    notice = error ?: "已更新新会话默认权限"
                                }
                            } else if (action is PdshHostAction.SelectProvider) {
                                coordinator.selectProvider(action.id) { notice = it }
                            } else if (action is PdshHostAction.GetProviderModels) {
                                coordinator.fetchProviderModels(action.draft, action.requestId)
                            } else if (action is PdshHostAction.SaveVoiceAsr) {
                                val current = meetingRecordingUi.pipelineConfig
                                meetingRecordingController.savePipelineConfig(
                                    current.copy(
                                        asrEndpointUrl = action.baseUrl.trim(),
                                        asrModel = action.model.trim().ifEmpty { "whisper-1" },
                                        asrLanguage = action.language.trim().ifEmpty { "zh" },
                                        asrApiKey = if (action.clearKey) "" else
                                            action.apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: current.asrApiKey,
                                    ),
                                )
                                voiceFacts = voiceFacts.copy(notice = voiceText(if (action.clearKey) "已删除密钥" else "已保存", if (action.clearKey) "Key deleted" else "Saved"))
                            } else if (action is PdshHostAction.SaveVoiceTts) {
                                providerProbeScope.launch {
                                    voiceTtsStore.save(action.custom, action.baseUrl, action.model, action.voice, action.apiKey, action.clearKey)
                                    voiceFacts = voiceFacts.copy(
                                        tts = voiceTtsStore.facts(),
                                        notice = voiceText(if (action.clearKey) "已删除密钥" else "已保存", if (action.clearKey) "Key deleted" else "Saved"),
                                    )
                                }
                            } else if (action is PdshHostAction.TestVoiceService) {
                                providerProbeScope.launch {
                                    voiceFacts = voiceFacts.copy(testing = true, notice = null)
                                    val stored = if (action.kind == com.phonedsh.ui.page.ModelServiceKind.TTS) {
                                        voiceTtsStore.apiKey()
                                    } else {
                                        meetingRecordingUi.pipelineConfig.asrApiKey.ifBlank { null }
                                    }
                                    val result = com.phonedsh.probe.voice.VoiceServiceProbe.run(action, stored, preferences.language?.id)
                                    voiceFacts = voiceFacts.copy(testing = false, notice = result)
                                }
                            } else if (action is PdshHostAction.SaveUiOperation) {
                                providerProbeScope.launch {
                                    val err = try {
                                        venusStore.save(action.baseUrl, action.model, action.apiKey, action.clearKey)
                                        null
                                    } catch (failure: Exception) {
                                        failure.message ?: voiceText("保存失败", "Failed to save")
                                    }
                                    val updatedUi = venusStore.facts(voiceFacts.ui.availableModels)
                                    voiceFacts = voiceFacts.copy(
                                        ui = updatedUi,
                                        notice = err ?: voiceText(
                                            if (action.clearKey) "已删除密钥" else "已保存",
                                            if (action.clearKey) "Key deleted" else "Saved",
                                        ),
                                    )
                                }
                            } else if (action is PdshHostAction.TestUiOperation) {
                                providerProbeScope.launch {
                                    voiceFacts = voiceFacts.copy(testing = true, notice = null)
                                    val probe = venusStore.saveAndProbeModels(
                                        baseUrl = action.baseUrl,
                                        model = action.model,
                                        apiKey = action.apiKey,
                                        languageId = preferences.language?.id,
                                    )
                                    val models = probe.models.ifEmpty { voiceFacts.ui.availableModels }
                                    voiceFacts = voiceFacts.copy(
                                        ui = venusStore.facts(models),
                                        testing = false,
                                        notice = probe.message,
                                    )
                                }
                            } else if (action == PdshHostAction.OpenAccessibilitySettings) {
                                runCatching {
                                    val intent = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(intent)
                                }.onFailure {
                                    notice = voiceText("无法打开系统无障碍设置", "Unable to open Accessibility settings")
                                }
                            } else if (action == PdshHostAction.RefreshUiOperation) {
                                providerProbeScope.launch {
                                    voiceFacts = voiceFacts.copy(
                                        ui = venusStore.facts(voiceFacts.ui.availableModels),
                                    )
                                }
                            } else if (action is PdshHostAction.TestProvider) {
                                coordinator.testProvider(action.draft)
                            } else if (action is PdshHostAction.SaveProvider) {
                                coordinator.saveProvider(action.draft, action.requestId)
                            } else if (action is PdshHostAction.DeleteProvider) {
                                notice = coordinator.deleteProviderProfile(action.id)
                            } else if (action == PdshHostAction.RefreshMcp) {
                                coordinator.refreshMcp { err -> notice = err ?: "已刷新 MCP 注册表" }
                            } else if (action is PdshHostAction.SaveMcpServer) {
                                coordinator.saveMcpServer(action.draft) { notice = it }
                            } else if (action is PdshHostAction.DeleteMcpServer) {
                                coordinator.deleteMcpServer(action.id) { notice = it }
                            } else if (action is PdshHostAction.WorkspaceCreate) {
                                providerProbeScope.launch {
                                    val receipt = coordinator.executeWorkspaceCommand(
                                        com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderCreate(
                                            name = action.name,
                                            requestId = StateRequestId("ui.workspace.create.${UUID.randomUUID()}"),
                                        ),
                                    )
                                    notice = if (receipt?.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED) {
                                        "已新建文件夹"
                                    } else {
                                        "新建文件夹失败，请检查名称"
                                    }
                                }
                            } else if (action is PdshHostAction.WorkspaceDelete) {
                                providerProbeScope.launch {
                                    val receipt = coordinator.executeWorkspaceCommand(
                                        com.phonedsh.ui.nav.PdshUiHostCommand.WorkspaceFolderDelete(
                                            folderId = action.id,
                                            requestId = StateRequestId("ui.workspace.delete.${UUID.randomUUID()}"),
                                        ),
                                    )
                                    notice = if (receipt?.outcome == com.phonedsh.ui.nav.PdshActionOutcome.SUCCEEDED) {
                                        "已删除文件夹"
                                    } else {
                                        "无法删除默认文件夹或删除未确认"
                                    }
                                }
                            } else if (action is PdshHostAction.WorkspaceSwitch) {
                                notice = if (coordinator.switchWorkspaceFolder(action.id)) {
                                    "已切换当前文件夹"
                                } else {
                                    "未找到该文件夹"
                                }
                            } else if (action == PdshHostAction.RefreshWorkspace) {
                                coordinator.refreshWorkspaces { err -> notice = err ?: "已重新读取：工作文件夹" }
                            } else if (action == PdshHostAction.RefreshSessionActivity) {
                                engine.refreshAutomationAndSessions()
                                notice = "已刷新本会话的定时任务与后台任务"
                            } else if (action == PdshHostAction.RefreshRuntime) {
                                coordinator.bumpSettingsRevision()
                                notice = "已刷新运行状态"
                            } else if (action == PdshHostAction.RefreshWebSearch) {
                                coordinator.bumpSettingsRevision()
                                notice = "已刷新网页搜索配置"
                            } else if (action == PdshHostAction.RefreshEgress) {
                                if (engine.usesProductNetworkSettings) {
                                    engine.editNetworkSettings(com.phonedsh.ui.page.EgressSettingsAction.Reload)
                                }
                                coordinator.bumpSettingsRevision()
                                notice = "已刷新出网白名单"
                            } else if (action == PdshHostAction.WriteDiagnosticsExport) {
                                val diagInput = engine.diagnosticsInput(
                                    engineState = state,
                                    hostStateValue = hostState,
                                    turnState = turn,
                                    mcpServerCount = uiState.mcp.registry.servers?.size,
                                    workspaceFolderCount = uiState.drawerFolders?.size,
                                    sessionCount = uiState.drawerRecords?.count { !it.archived },
                                )
                                coordinator.writeDiagnostics(context.cacheDir, diagInput) { notice = it }
                            } else if (action == PdshHostAction.ShareDiagnosticsExport) {
                                notice = uiState.export.lastWrittenFile?.let { file ->
                                    shareDiagnosticsReport(context, file)
                                } ?: "请先写入诊断报告后再分享"
                            } else if (engine.handleAutomationAction(action)) {
                                notice = null
                            } else {
                                val feedback = handleHostAction(
                                    action = action,
                                    onStart = onStart,
                                    onStop = onStop,
                                    onSettingsChanged = {
                                        engine.restartChatEngine()
                                        coordinator.bumpSettingsRevision()
                                    },
                                    expectedWebSearchBase = searchBase,
                                )
                                if (feedback != null || action is PdshHostAction.SetWebSearchMode ||
                                    action is PdshHostAction.CommitWebSearchAddress) notice = feedback
                            }
                        },
                        onSettingsWrite = handleSettingsWrite,
                        onPreferenceWrite = handlePreferenceWrite,
                        onSelectFontFamily = handleSelectFontFamily,
                        onToggleDeveloperTools = handleToggleDeveloperTools,
                        preferencesWritable = FactState.YES,
                        onPhonePermissionRequest = onPhonePermissionRequest,
                        onPhonePermissionSettings = onPhonePermissionSettings,
                        onPhonePermissionToggle = { capability, enabled ->
                            coordinator.setPhoneCapabilityEnabled(capability, enabled)
                        },
                        onPhoneDshApprovalsClear = engine::clearDshApprovals,
                        onPhoneNextStepsUsageClear = engine::clearNextStepsUsage,
                        // PCLink C5: the two PC routes render the controller's
                        // snapshot; the scanner is a host composable because :lib
                        // carries no camera dependency.
                        pcPairingState = pcPairingState,
                        pcInstallCommand = PCLINK_INSTALL_COMMAND,
                        pcConnectedState = pcConnectedState,
                        pcSessionHistory = pcHistoryRoute?.let { route ->
                            pcHistoryView?.takeIf {
                                it.machineId == route.machineId && it.sessionId == route.sessionId
                            } ?: PcSessionHistoryUiState(
                                machineId = route.machineId,
                                sessionId = route.sessionId,
                                title = route.title,
                            )
                        },
                        onPcSessionHistoryRetry = { pcHistoryRevision++ },
                        pcScannerContent = pcScannerContent,
                        connectedComputerValue = pcConnectedValue,
                        onPcScan = pcWiring::onScan,
                        onPcToggleOtherWays = pcWiring::onToggleOtherWays,
                        onPcPairingLinkChange = pcWiring::onPairingLinkChange,
                        onPcPairWithLink = pcWiring::onPairWithLink,
                        onPcPairingCodeChange = pcWiring::onPairingCodeChange,
                        onPcPairManually = pcWiring::onPairManually,
                        onPcCancelPairing = pcWiring::onCancelPairing,
                        onPcRetry = pcWiring::onRetry,
                        onPcDone = {
                            pcWiring.onDone()
                            popRoute()
                        },
                        onPcClose = {
                            pcWiring.onClose()
                            popRoute()
                        },
                        onPcCancelScanner = pcWiring::onCancelScanner,
                        onPcUnpair = pcWiring::onUnpairConfirmed,
                        onPcDismissUnpairFailure = pcWiring::onDismissUnpairFailure,
                        onPcConnectionScreenOpened = pcWiring::onConnectionScreenOpened,
                        githubAgent = githubAgentFacts,
                        onGitHubAgentSaveToken = { token -> githubAgentSettings.saveToken(token) },
                        onGitHubAgentDeleteToken = { githubAgentSettings.deleteToken() },
                        onGitHubAgentAllowWrites = { value -> githubAgentSettings.setAllowWrites(value) },
                        onOpenDrawer = { openHostDrawer() },
                        onOpenSubagentSession = engine::openSubagentSession,
                        onLoadEarlierChatTranscript = engine::loadEarlierSubagentTranscript,
                        onFilesImportRequest = onPickWorkspaceFile,
                        filesImportReceipt = filesImportReceipt,
                        onSpeakText = onSpeakText?.let { speaker ->
                            { text ->
                                if (!speaker(text)) speechNotice = "系统语音服务未能启动朗读。"
                            }
                        },
                        onConfigurationWrite = { request ->
                            when (request) {
                                is com.phonedsh.ui.page.ConfigurationWriteRequest.SaveGroup ->
                                    engine.saveConfigurationGroupConfirmed(
                                        request.namespace,
                                        request.patch,
                                        request.expectedRevision,
                                        request.requestId,
                                    )
                                is com.phonedsh.ui.page.ConfigurationWriteRequest.ResetField ->
                                    engine.resetConfigurationFieldConfirmed(
                                        request.namespace,
                                        request.field,
                                        request.expectedRevision,
                                        request.requestId,
                                    )
                                is com.phonedsh.ui.page.ConfigurationWriteRequest.SaveDefaultPermission ->
                                    engine.saveDefaultPermissionConfirmed(
                                        request.modeId, request.expectedRevision, request.requestId,
                                    )
                                is com.phonedsh.ui.page.ConfigurationWriteRequest.Refresh -> {
                                    val failure = engine.refreshConfiguration()
                                    com.phonedsh.ui.page.ConfigurationWriteReceipt(
                                        requestId = request.requestId,
                                        success = failure == null,
                                        message = failure,
                                    )
                                }
                            }
                        },

                        // Agent 预设: the host owns all three reads/writes. The list
                        // is collected above; 使用预设 creates the Worker session with
                        // `request.agentPreset` and only then closes the settings sheet
                        // onto the new conversation. A failure returns its `code:
                        // message` and the route keeps the page open.
                        agentPresets = agentPresetFacts,
                        agentPresetActions = AgentPresetActions(
                            refresh = {
                                providerProbeScope.launch { engine.refreshAgentPresets() }
                            },
                            read = { presetId -> engine.readAgentPresetDocument(presetId) },
                            use = { presetId ->
                                val failure = engine.useAgentPreset(
                                    presetId,
                                    StateRequestId("ui.presets.use.${UUID.randomUUID()}"),
                                )
                                if (failure == null) {
                                    notice = null
                                    resetTo(PdshRoute.Chat)
                                }
                                failure
                            },
                        ),

                        // L62: the home face is the product home — the session list
                        // (option (a): the list is rendered *in* the home slot, so
                        // `popToHome()` and the launch face are the same screen). The
                        // probe is the host's own face at this address, reached only by
                        // a launch that asks for it (`--ez pdsh.face.probe true`).
                        home = {
                            if (probeOpen) {
                                val liveChannel by engine.channel.collectAsState()
                                ProbeScreen(
                                    state = state,
                                    hostState = hostState,
                                    handshake = handshake,
                                    channel = liveChannel,
                                    turn = turn,
                                    notice = recoveryNotice,
                                    darkTheme = preferences.darkTheme(systemDark),
                                    onStart = onStart,
                                    onStop = onStop,
                                    onRunTurn = onRunTurn,
                                    onOpenDrawer = { openHostDrawer() },
                                    onOpenConfiguration = { pushRoute(PdshRoute.Configuration) },
                                    onOpenRuntime = { pushRoute(PdshRoute.Runtime) },
                                    onOpenWorkbench = { section, path ->
                                        pushRoute(
                                            PdshRoute.Workbench(previewPath = path, section = section),
                                        )
                                    },
                                )
                            } else {
                                HostHomeScreen(
                                    engine = engine,
                                    state = state,
                                    turn = turn,
                                    providerConfigured = providerConfigured,
                                    onHostNotice = { notice = it },
                                    onOpenDrawer = { openHostDrawer() },
                                    onOpenModelProvider = { pushRoute(PdshRoute.ModelProvider) },
                                    onOpenChat = { pushRoute(PdshRoute.Chat) },
                                )
                            }
                        },
                        webSurface = { EngineWebSurface(engine, state) },
                        // 会话 is a route now, and this host is the one that owns
                        // the session read, so the route renders the real list
                        // instead of `:lib`'s facts-only empty page.
                        sessions = {
                            HostSessionsScreen(
                                engine = engine,
                                state = state,
                                turn = turn,
                                onBack = { popRoute() },
                                onHostNotice = { notice = it },
                                // L69: selecting a row (or 新建会话) opens the chat at
                                // that conversation. The list stays the drawer's
                                // 会话 page; the person lands on the transcript they
                                // chose instead of an empty one.
                                onOpenChat = { pushRoute(PdshRoute.Chat) },
                            )
                        },
                        // The chain's middle level: what the top route can still go
                        // back to inside itself.
                        backLevel = backLevel,
                        // L69: the chat page's host half. `chatSurfaceState()` folds the
                        // Worker's projected events into the page's state; the seven
                        // callbacks are the App's own commands, not handoffs.
                        chat = chatScreenState,
                        chatTitle = chatUi.title,
                        timelineRetryAvailability = com.phonedsh.ui.nav.PdshActionAvailability.Unavailable(
                            com.phonedsh.ui.nav.PdshUnavailableReason.NOT_IMPLEMENTED,
                        ),
                        permissionApproveAvailability = com.phonedsh.ui.nav.PdshActionAvailability.Available { pending ->
                            engine.answerChatPermission(pending, true)
                        },
                        permissionDenyAvailability = com.phonedsh.ui.nav.PdshActionAvailability.Available { pending ->
                            engine.answerChatPermission(pending, false)
                        },
                        permissionAlwaysAvailability = com.phonedsh.ui.nav.PdshActionAvailability.Available { pending ->
                            engine.answerChatPermissionAlways(pending)
                        },
                        chatSubpages = com.phonedsh.ui.page.ChatSubpageFacts(
                            commandExecution = chatUi.commandExecution,
                            subagents = chatUi.sessionSnapshot.subagents,
                            schedules = automationFacts.snapshot?.schedules?.map { schedule ->
                                com.phonedsh.ui.page.ChatScheduleRow(schedule.id, schedule.title,
                                    listOfNotNull(schedule.rule, schedule.nextRun).joinToString(" · "),
                                    status = when (schedule.status) {
                                        com.phonedsh.ui.page.ScheduleStatus.ACTIVE -> "active"
                                        com.phonedsh.ui.page.ScheduleStatus.STOPPED -> "stopped"
                                        else -> null
                                    }, prompt = schedule.prompt)
                            },
                        ),
                        onChatDraftChange = engine::chatDraftChanged,
                        onChatSend = engine::sendChat,
                        onChatStop = engine::stopChat,
                        onChatRename = { title -> engine.renameCurrentChat(title) },
                        onChatAddFiles = onPickFiles,
                        onChatAddImages = onPickImages,
                        onChatRemoveAttachment = engine::removeChatAttachment,
                        onChatDismissNotice = engine::dismissChatNotice,
                        chatActions = com.phonedsh.ui.nav.ChatInteractionActions(
                            toggleRow = engine::toggleChatRow,
                            approve = { engine.answerChatPermission(it, true) },
                            deny = { engine.answerChatPermission(it, false) },
                            answer = engine::answerChatQuestion,
                            dismissQuestion = engine::dismissChatQuestion,
                            goalCommand = { engine.runChatCommand("/goal $it", showResult = false) },
                            selectAccessMode = engine::selectChatAccessMode,
                            refreshCatalogs = { engine.refreshChatSession() },
                            imeChanged = engine::chatImeChanged,
                            expandPending = engine::expandChatPending,
                            startEngine = onStart,
                            executeCommand = { engine.runChatCommand("/$it") },
                            selectModel = engine::selectChatModel,
                            restartEngine = engine::restartChatEngine,
                        ),
                        // L81: the 本 session 产物 page's attribution fact. The page
                        // reads the real materialized workspace; this is what tells
                        // it which of those files this session's turns wrote.
                        artifacts = artifactFacts,
                        onOpenBuiltInBrowser = { browserHost.openBrowserUi() },
                        builtInBrowserSummary = browserShellState.summaryLabel,
                    )
                    }
                        },
                    )
                    val activeMeOverlay = hostBack.meLocalOverlay
                    if (activeMeOverlay != null && nav.current == PdshRoute.Chat) {
                        androidx.activity.compose.BackHandler(enabled = true) {
                            if (!sheetBackHost.dispatch() && !backLevel.consume()) {
                                hostBack = hostBack.closeMeLocalOverlay()
                            }
                        }
                        com.phonedsh.ui.nav.PdshMeLocalOverlayScreen(
                            overlay = activeMeOverlay,
                            facts = shownFacts,
                            onBack = { hostBack = hostBack.closeMeLocalOverlay() },
                            backLevel = backLevel,
                            onNavigate = { route -> hostBack = hostBack.pushFromMeOverlay(route) },
                            onHostAction = { action ->
                                if (action == PdshHostAction.RestartRuntime) {
                                    engine.restartChatEngine()
                                    notice = null
                                } else if (action is PdshHostAction.OpenWorkspaceFiles) {
                                    notice = null
                                    hostBack = hostBack.pushFromMeOverlay(PdshRoute.Files(action.id.ifBlank { null }))
                                }
                            },
                            onSettingsWrite = handleSettingsWrite,
                            onPreferenceWrite = handlePreferenceWrite,
                            onSelectFontFamily = handleSelectFontFamily,
                            onToggleDeveloperTools = handleToggleDeveloperTools,
                        )
                    }
                }
            }
            if (note != null && statusBarTop > 0.dp) {
                // The consumed status-bar strip: the same ink as the note bar, so
                // the note reads as one band from the system bar down. Drawn after
                // the routed page so it paints over the page, not under it.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(statusBarTop)
                        .background(tokens.colors.code),
                )
            }
            val appearanceBot = botPlatform
            if (botAppearanceOpen && appearanceBot != null) {
                com.phonedsh.ui.sheet.PdshSheet(
                    pageId = "botInfo",
                    chrome = com.phonedsh.ui.sheet.SheetChrome.HomeSheet,
                    backHost = sheetBackHost,
                    onDismissRequest = { botAppearanceOpen = false },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        com.phonedsh.ui.bot.page.appearance.BotAppearancePicker(
                            appearance = appearanceBot.appearance,
                            onIntent = { intent ->
                                engine.updateBotAppearance(appearanceBot.context.botID, intent)
                            },
                            fish = { lifecycle, appearance, crowned, size, paused, modifier ->
                                com.phonedsh.ui.bot.fish.BotFishView(
                                    lifecycle, appearance, crowned, size, paused, modifier,
                                )
                            },
                            isMainBot = appearanceBot.isMainBot,
                        )
                    }
                }
            }
            if (onboardingOpen) {
                val mainBotEntry = botPlatform?.roster?.firstOrNull { it.isMainBot }
                val mainBotId = mainBotEntry?.id ?: botPlatform?.context?.botID ?: "main"
                val initialBotName = mainBotEntry?.name?.takeIf { it.isNotBlank() }
                    ?: botPlatform?.context?.botName?.takeIf { it.isNotBlank() }
                    ?: com.phonedsh.probe.bot.AppBotRoster.DEFAULT_BOT_NAME
                val initialAppearance = mainBotEntry?.appearance
                    ?: botPlatform?.appearance
                    ?: com.phonedsh.bot.profile.BotFishAppearance.CLASSIC
                AndroidOnboardingScreen(
                    restoringFromResume = onboardingRestoring,
                    isFirstRun = onboardingIsFirstRun,
                    initialBotName = initialBotName,
                    initialAppearance = initialAppearance,
                    tonoAccount = tonoAccountFacts,
                    onRequestCode = { phone ->
                        tonoAccount.handle(PdshHostAction.TonoAccountRequestCode(phone))
                    },
                    onSignIn = { code ->
                        tonoAccount.handle(PdshHostAction.TonoAccountSignIn(code))
                    },
                    onSignOut = {
                        tonoAccount.handle(PdshHostAction.TonoAccountSignOut)
                    },
                    onSaveDeepSeekApiKey = { apiKey, model ->
                        val chosenModel = model.trim().ifBlank { ProviderDraft.DEFAULT_MODEL }
                        coordinator.saveProvider(
                            ProviderDraft(
                                id = "",
                                name = "DeepSeek",
                                endpoint = "https://api.deepseek.com/anthropic",
                                model = chosenModel,
                                models = listOf(
                                    com.phonedsh.ui.page.ProviderModelDraft(
                                        id = chosenModel,
                                        imageInput = true,
                                    ),
                                ),
                                apiKey = apiKey.trim(),
                                isNew = true,
                            ),
                        )
                    },
                    onSaveBotCustomization = { name, appearance ->
                        val trimmedName = name.trim()
                        if (trimmedName.isNotEmpty()) {
                            engine.updateBotAppearance(
                                mainBotId,
                                com.phonedsh.ui.bot.state.BotAppearanceIntent.Rename(trimmedName),
                            )
                        }
                        engine.updateBotAppearance(
                            mainBotId,
                            com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectColor(appearance.color),
                        )
                        engine.updateBotAppearance(
                            mainBotId,
                            com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectHairstyle(appearance.hairstyle),
                        )
                    },
                    onFinish = {
                        onboardingOpen = false
                        onboardingRestoring = false
                        onboardingIsFirstRun = false
                    },
                )
            }
            val activeBrowserHandoff = browserShellState.activeHandoff
            if (activeBrowserHandoff != null && !browserShellState.isPresented) {
                Box(
                    modifier = Modifier
                        .align(androidx.compose.ui.Alignment.BottomCenter)
                        .padding(bottom = 96.dp),
                ) {
                    com.phonedsh.probe.browser.BrowserHandoffChatCard(
                        handoff = activeBrowserHandoff,
                        languageId = preferences.language?.id,
                        onOpenBrowser = { browserHost.openBrowserUi() },
                        onComplete = { browserHost.completeHandoff() },
                        onCancel = { browserHost.cancelHandoff() },
                    )
                }
            }
            if (browserShellState.isPresented) {
                com.phonedsh.probe.browser.BuiltInBrowserOverlay(
                    host = browserHost,
                    languageId = preferences.language?.id,
                )
            }
            if (showTvMotionController) {
                TvMotionControllerOverlay(
                    adbClient = androidAdb.adbClient,
                    initialHost = androidAdbFacts.host,
                    initialPort = androidAdbFacts.port,
                    onDismiss = { showTvMotionController = false },
                    languageId = preferences.language?.id,
                )
            }
            if (onboardingOpen) {
                val mainBotEntry = botPlatform?.roster?.firstOrNull { it.isMainBot }
                val mainBotId = mainBotEntry?.id ?: botPlatform?.context?.botID ?: "main"
                val initialBotName = mainBotEntry?.name?.takeIf { it.isNotBlank() }
                    ?: botPlatform?.context?.botName?.takeIf { it.isNotBlank() }
                    ?: com.phonedsh.probe.bot.AppBotRoster.DEFAULT_BOT_NAME
                val initialAppearance = mainBotEntry?.appearance
                    ?: botPlatform?.appearance
                    ?: com.phonedsh.bot.profile.BotFishAppearance.CLASSIC
                AndroidOnboardingScreen(
                    restoringFromResume = onboardingRestoring,
                    isFirstRun = onboardingIsFirstRun,
                    initialBotName = initialBotName,
                    initialAppearance = initialAppearance,
                    tonoAccount = tonoAccountFacts,
                    onRequestCode = { phone ->
                        tonoAccount.handle(PdshHostAction.TonoAccountRequestCode(phone))
                    },
                    onSignIn = { code ->
                        tonoAccount.handle(PdshHostAction.TonoAccountSignIn(code))
                    },
                    onSignOut = {
                        tonoAccount.handle(PdshHostAction.TonoAccountSignOut)
                    },
                    onSaveDeepSeekApiKey = { apiKey, model ->
                        val chosenModel = model.trim().ifBlank { ProviderDraft.DEFAULT_MODEL }
                        // #270/#279: the explicit model list (with imageInput) is what
                        // reaches the Worker; the coordinator owns the save facts.
                        coordinator.saveProvider(
                            ProviderDraft(
                                id = "",
                                name = "DeepSeek",
                                endpoint = "https://api.deepseek.com/anthropic",
                                model = chosenModel,
                                models = listOf(
                                    com.phonedsh.ui.page.ProviderModelDraft(
                                        id = chosenModel,
                                        imageInput = true,
                                    ),
                                ),
                                apiKey = apiKey.trim(),
                                isNew = true,
                            ),
                        )
                    },
                    onSaveBotCustomization = { name, appearance ->
                        val trimmedName = name.trim()
                        if (trimmedName.isNotEmpty()) {
                            engine.updateBotAppearance(
                                mainBotId,
                                com.phonedsh.ui.bot.state.BotAppearanceIntent.Rename(trimmedName),
                            )
                        }
                        engine.updateBotAppearance(
                            mainBotId,
                            com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectColor(appearance.color),
                        )
                        engine.updateBotAppearance(
                            mainBotId,
                            com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectHairstyle(appearance.hairstyle),
                        )
                    },
                    onFinish = {
                        onboardingOpen = false
                        onboardingRestoring = false
                        onboardingIsFirstRun = false
                    },
                )
            }
            if (confirmStopMeetingFromChrome) {
                com.phonedsh.probe.meeting.MeetingStopConfirmDialog(
                    languageId = meetingLanguageId,
                    onConfirm = {
                        confirmStopMeetingFromChrome = false
                        meetingRecordingController.stopRecording()
                    },
                    onDismiss = { confirmStopMeetingFromChrome = false },
                )
            }
            if (showMeetingRecording) {
                androidx.activity.compose.BackHandler(enabled = true) {
                    if (meetingRecordingUi.selectedDetail != null) {
                        meetingRecordingController.closeMeetingDetail()
                    } else {
                        showMeetingRecording = false
                    }
                }
                com.phonedsh.probe.meeting.MeetingRecordingScreen(
                    controller = meetingRecordingController,
                    onDismiss = { showMeetingRecording = false },
                    languageId = meetingLanguageId,
                    onOpenAsrSettings = {
                        showMeetingRecording = false
                        voiceFacts = voiceFacts.copy(
                            requestedKind = com.phonedsh.ui.page.ModelServiceKind.ASR,
                            requestNonce = voiceFacts.requestNonce + 1,
                        )
                        pushRoute(PdshRoute.ModelProvider)
                    },
                )
            }
            if (metalioConnectOpen && activeMetalioController != null) {
                com.phonedsh.probe.metalio.MetalioConnectHost(
                    controller = activeMetalioController,
                    languageId = preferences.language?.id,
                    onBack = { metalioConnectOpen = false },
                    onOpenBotChat = { host, title ->
                        val opened = engine.ensureAndSelectMetalioBot(host = host, label = title)
                        if (opened) {
                            metalioConnectOpen = false
                            showBotChat()
                        }
                        opened
                    },
                )
            }
            // DEV-01: the DEBUG-only in-app issue reporter (screenshot → annotate →
            // upload to the local collector). Debug builds carry the real overlay from
            // `src/debug/kotlin`; Release compiles the no-op stub in `src/release/kotlin`,
            // so this call site is the only difference between the two variants.
            DebugIssueReporterOverlay(
                screen = nav.current::class.simpleName ?: nav.current.toString(),
                activeBot = botPlatform?.context?.let { "${it.botName} (${it.botID})" } ?: "none",
                adbEndpoint = if (androidAdbFacts.host.isNotBlank()) {
                    "${androidAdbFacts.host}:${androidAdbFacts.port}"
                } else {
                    ""
                },
            )
        }
    }
    }
}

/**
 * The host half of PCLink C5: it keeps the page-local draft stages and maps the
 * controller snapshot through `PcUiMapping`. The controller stays the owner of
 * the protocol/record/roster facts; this class only remembers what the page
 * itself would remember (the 配对链接/配对码 drafts, the open scanner sheet and
 * whether an unpair was attempted).
 *
 * It is deliberately a plain object rather than a second state machine: every
 * callback is one controller intent from `PcUiMapping`, and the state getters
 * are pure projections of the caller's latest [PcWorkspaceState]. The JVM wiring
 * test drives the same methods the pages call.
 */
internal class HostPcLinkWiring(
    private val controller: PcWorkspaceController?,
    private val requestCameraPermission: () -> Unit = {},
) {
    /** The page-local pairing draft/scanner stage, before controller facts win. */
    var pairingUiState by mutableStateOf(PCPairingUiState())
        private set

    private var unpairAttempted by mutableStateOf(false)

    /** The pairing page snapshot the route renders. */
    fun pairingState(source: PcWorkspaceState?): PCPairingUiState =
        source?.toPcPairingUiState(pairingUiState) ?: pairingUiState

    /** The connected-computer snapshot; an unpair failure is the attempt's own. */
    fun connectedState(source: PcWorkspaceState?): ConnectedComputerUiState {
        if (source == null) return ConnectedComputerUiState()
        return source.toConnectedComputerUiState(
            unpairFailure = if (unpairAttempted) source.lastError?.message else null,
        )
    }

    /** The 手机 | PC segment plus the PC-scope list. */
    fun drawerState(source: PcWorkspaceState?, languageId: String? = null): PcDrawerUiState =
        source?.toPcDrawerUiState(languageId = languageId) ?: PcDrawerUiState()

    /** 已连接的电脑's trailing value, or `null` when the host has no seam. */
    fun settingsValue(source: PcWorkspaceState?): String? = source?.toPcSettingsValue()

    // ---- Pairing page callbacks ----------------------------------------

    /** 扫码连接. A denied/absent camera becomes the page's one honest state. */
    fun onScan() {
        val target = controller ?: return
        pairingUiState = target.startPcScan(pairingUiState)
        if (target.state.value.camera == PcCameraAvailability.DENIED) {
            requestCameraPermission()
        }
    }

    fun onToggleOtherWays() {
        pairingUiState = pairingUiState.toggleOtherWays()
    }

    fun onPairingLinkChange(value: String) {
        pairingUiState = pairingUiState.withPairingLink(value)
    }

    fun onPairWithLink() {
        val target = controller ?: return
        pairingUiState = target.pairWithPcLink(pairingUiState)
    }

    fun onPairingCodeChange(value: String) {
        pairingUiState = pairingUiState.withPairingCode(value)
    }

    fun onPairManually() {
        val target = controller ?: return
        pairingUiState = target.pairWithPcCode(pairingUiState)
    }

    fun onQrDecoded(payload: String) {
        val target = controller ?: return
        target.pairWithPcQr(payload)
        pairingUiState = pairingUiState.scannerDismissed()
    }

    fun onCameraUnavailable() {
        controller?.onCameraPermissionResult(false)
        pairingUiState = pairingUiState.cameraUnavailable()
    }

    fun onCancelPairing() {
        val target = controller
        if (target != null) {
            pairingUiState = target.cancelPcPairing()
        } else {
            pairingUiState = PCPairingUiState()
        }
    }

    fun onRetry() {
        val target = controller ?: return
        pairingUiState = target.retryPcPairing(pairingUiState)
        if (target.state.value.camera == PcCameraAvailability.DENIED) {
            requestCameraPermission()
        }
    }

    fun onDone() {
        val target = controller
        pairingUiState = target?.finishPcPairing() ?: PCPairingUiState()
    }

    fun onClose() {
        if (controller?.state?.value?.pairing?.isBusy == true) controller.cancelPairing()
        pairingUiState = PCPairingUiState()
    }

    fun onCancelScanner() {
        pairingUiState = pairingUiState.scannerDismissed()
    }

    // ---- Drawer / connected page callbacks ------------------------------

    fun onSelectBackend(backend: PcDrawerBackend) {
        controller?.selectPcBackend(backend)
    }

    fun onRetryRoster() {
        controller?.retryPcRoster()
    }

    fun onUnpairConfirmed() {
        unpairAttempted = true
        controller?.unpairPc()
    }

    fun onDismissUnpairFailure() {
        unpairAttempted = false
    }

    fun onConnectionScreenOpened() {
        controller?.connectionScreenOpened()
    }
}

/**
 * The scanner slot `PCPairingPage` hands to the host. `:lib` carries no camera
 * dependency, so CameraX + ZXing live here and the page only sees a composable.
 * A bind that fails after `checkCameraForScanning` reports the unavailable page
 * state rather than leaving a dead preview on screen.
 */
@Composable
private fun PcQrScannerContent(
    controller: PcWorkspaceController,
    onDecoded: (String) -> Unit,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = context.findLifecycleOwner()
    if (lifecycleOwner == null) {
        LaunchedEffect(Unit) { onUnavailable() }
        return
    }
    val previewView = remember(context) { PreviewView(context) }
    val scanner = remember(context, lifecycleOwner) { PcQrScanner(context, lifecycleOwner) }
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    DisposableEffect(scanner) { onDispose { scanner.close() } }
    AndroidView(
        factory = { previewView },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f),
    )
    LaunchedEffect(scanner, previewView) {
        val availability = scanner.start(
            previewView = previewView,
            onDecoded = { payload ->
                // The analysis executor must not write Compose state directly.
                mainExecutor.execute { onDecoded(payload) }
            },
            // A late provider/bind failure is not a permission answer: it is the
            // same page state as a camera that was never there, so the scanner
            // closes and 其他方式 stays available.
            onUnavailable = onUnavailable,
        )
        if (availability != PcCameraAvailability.AVAILABLE) onUnavailable()
    }
}

/** The Activity in the context chain, or `null` when this is not an Activity tree. */
private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}

/**
 * Hands one page gesture to the composition root and returns the line to show.
 *
 * The engine commands (stop, start, retry) and the model-service save are real
 * host commands and are performed here; their line says what happened. Every
 * other gesture is a handoff this build cannot complete, and the returned line
 * says exactly that instead of leaving a dead control silent.
 *
 * @param action the page's gesture.
 * @param onStart start the engine.
 * @param onStop stop the engine.
 * @param onSettingsChanged bumped after a write really landed, so the next facts
 *   walk re-reads the device store. It never carries a value.
 * @return the note-bar line for the gesture, or `null` when nothing should be
 *   shown: the page already says it itself (its inline editor opened, or the
 *   route note covers a read-only page).
 */
private fun handleHostAction(
    action: PdshHostAction,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSettingsChanged: () -> Unit = {},
    expectedWebSearchBase: String? = null,
): String? {
    // The label is token-free: an action never carries user text into the log.
    Log.i(TAG_NAV, "host action handed off: ${action.wire}")
    // 网页搜索's five writes land in the independent Search/Fetch store. Its
    // line never contains the key; a write that changed nothing re-reads nothing.
    handleWebSearchAction(action, WebSearchSettingsStore.active(), expectedWebSearchBase)?.let { result ->
        if (result.changed) onSettingsChanged()
        val localFeedback = action is PdshHostAction.SetWebSearchMode || action is PdshHostAction.CommitWebSearchAddress
        return if (localFeedback && (result.changed || result.message?.startsWith("地址没有变化") == true)) null else result.message
    }
    return when (action) {
        PdshHostAction.StopRuntime -> {
            onStop()
            "已请求：停止本地引擎"
        }

        PdshHostAction.RestartRuntime -> {
            onStart()
            "已请求：启动本地引擎"
        }

        PdshHostAction.RetryWebSurface -> {
            onStart()
            "已请求：重试本地引擎"
        }

        // The page's editor is its own inline form (`ModelProviderSettingsPage`
        // opens it before calling this), so the handoff is only the notification
        // and there is nothing for the host to open. No line: a notice saying
        // "opened" would duplicate the editor the person can already see.
        is PdshHostAction.OpenProviderEditor -> null

        PdshHostAction.RefreshModelProvider -> {
            onSettingsChanged()
            "已重新读取：模型服务"
        }

        is PdshHostAction.RunShellCommand ->
            "请使用命令页内置的运行按钮执行本机命令"

        PdshHostAction.RevokeUbuntuApproval -> run {
            val revoked = UbuntuApproval.revoke()
            if (revoked) {
                "已撤销本会话的本地 Ubuntu 授权；下一次 ubuntu run 会重新询问"
            } else {
                "本会话没有已授予的本地 Ubuntu 授权，没有可撤销的东西"
            }
        }

        else -> "本宿主暂不支持「${actionLabel(action)}」"
    }
}

/**
 * Pure send-time model provider readiness resolution for Bot chat (BUG-AND-705,
 * aligned with iOS `BUG-IOS-210` and `BUG-AND-712`'s single source of truth).
 *
 * Returns `null` when a usable model credential/route is ready, or one of the
 * four canonical [com.phonedsh.ui.bot.driver.BotModelProviderPrompt] cards.
 */
internal fun resolveBotModelProviderPrompt(
    launch: ProbeLaunchConfig,
    keyState: ApiKeyState?,
    signedIn: Boolean,
): com.phonedsh.ui.bot.driver.BotModelProviderPrompt? {
    val base = launch.deepseekBaseUrl
        ?: return com.phonedsh.ui.bot.driver.BotModelProviderPrompt.MISSING_PROVIDER
    if (!launch.modelProxy) return null
    if (keyState is ApiKeyState.Valid) return null
    if (com.phonedsh.voice.CloudVoiceCredential.isCloudOrigin(base)) {
        return if (signedIn) null else com.phonedsh.ui.bot.driver.BotModelProviderPrompt.CLOUD_SIGN_IN_OR_PROVIDER
    }
    return when (keyState) {
        is ApiKeyState.Invalid, is ApiKeyState.Unreadable ->
            com.phonedsh.ui.bot.driver.BotModelProviderPrompt.UNREADABLE_API_KEY
        ApiKeyState.Absent, null ->
            com.phonedsh.ui.bot.driver.BotModelProviderPrompt.MISSING_API_KEY
        is ApiKeyState.Valid -> null
    }
}

internal fun hotApplyProviderSaveMessage(pendingTurn: Boolean): String = if (pendingTurn) {
    "已保存模型服务，将在当前回合结束后自动生效"
} else {
    "已保存模型服务，正在自动应用"
}

internal fun providerSaveResultMatchesDraft(result: HostProviderSaveResult, draft: ProviderDraft): Boolean =
    result.isNew == draft.isNew && (draft.isNew || result.profileId == draft.id.takeIf(String::isNotBlank))

internal fun deleteProvider(id: String, onSettingsChanged: () -> Unit): String {
    val result = deleteProviderRecord(id, ProviderConfigStore.active(), ApiKeyStore.active())
    if (result.profileRemoved || result.keyRemoved) onSettingsChanged()
    return result.message
}

/** The person-facing name of one handed-off action; every action has one. */
private fun actionLabel(action: PdshHostAction): String = when (action) {
    is PdshHostAction.WorkspaceCreate -> "新建文件夹"
    is PdshHostAction.WorkspaceSwitch -> "切换文件夹"
    is PdshHostAction.WorkspaceDelete -> "删除文件夹"
    is PdshHostAction.OpenWorkspaceFiles -> "打开文件夹的文件列表"
    PdshHostAction.RefreshWorkspace -> "重新读取文件夹"
    PdshHostAction.RefreshAutomation -> "重新读取定时任务"
    is PdshHostAction.SaveAutomationSchedule -> "保存定时任务"
    is PdshHostAction.DeleteAutomationSchedule -> "删除定时任务"
    is PdshHostAction.LoadAutomationHistory -> "定时任务投递记录"
    PdshHostAction.LoadMoreAutomationHistory -> "加载更多定时任务历史"
    is PdshHostAction.OpenAutomationEditor -> "定时任务编辑器"
    PdshHostAction.RefreshConfiguration -> "重新读取会话配置"
    is PdshHostAction.SaveConfigurationGroup -> "保存会话配置"
    is PdshHostAction.ResetConfigurationField -> "恢复配置默认值"
    is PdshHostAction.SaveDefaultPermission -> "保存新会话默认权限"
    is PdshHostAction.OpenProviderEditor -> "模型服务编辑器"
    PdshHostAction.RefreshModelProvider -> "重新读取模型服务"
    is PdshHostAction.SaveProvider -> "保存模型服务"
    is PdshHostAction.DeleteProvider -> "删除模型服务"
    is PdshHostAction.SelectProvider -> "选择默认模型服务"
    is PdshHostAction.GetProviderModels -> "获取模型列表"
    is PdshHostAction.TestProvider -> "测试模型服务"
    is PdshHostAction.SaveVoiceAsr -> "保存语音识别服务"
    is PdshHostAction.SaveVoiceTts -> "保存语音合成服务"
    is PdshHostAction.TestVoiceService -> "测试语音服务"
    is PdshHostAction.SaveUiOperation -> "保存 UI 操作模型"
    is PdshHostAction.TestUiOperation -> "测试 UI 操作模型"
    PdshHostAction.OpenAccessibilitySettings -> "打开系统无障碍设置"
    PdshHostAction.OpenBluetoothSettings -> "打开系统蓝牙设置"
    PdshHostAction.RefreshUiOperation -> "刷新 UI 操作状态"
    PdshHostAction.RevokeUbuntuApproval -> "撤销本地 Ubuntu 授权"
    is PdshHostAction.SetWebSearchEnabled -> "网页搜索开关"
    is PdshHostAction.SelectWebSearchBackend -> "网页搜索后端"
    is PdshHostAction.SetWebSearchMode -> "选择网页搜索方式"
    is PdshHostAction.CommitWebSearchAddress -> "保存搜索服务地址"
    is PdshHostAction.CommitWebSearchKey -> "保存搜索服务密钥"
    PdshHostAction.ClearWebSearchKey -> "清除搜索服务密钥"
    PdshHostAction.RemoveWebSearchConfiguration -> "删除搜索服务"
    PdshHostAction.RefreshWebSearch -> "重新读取网页搜索"
    PdshHostAction.RefreshMcp -> "重新读取 MCP 服务器"
    is PdshHostAction.BluetoothPageVisible -> "蓝牙设备页"
    is PdshHostAction.BluetoothScan -> "扫描蓝牙设备"
    is PdshHostAction.LanScan -> "扫描局域网设备"
    is PdshHostAction.BluetoothConnect -> "连接蓝牙设备"
    is PdshHostAction.BluetoothDisconnect -> "断开蓝牙设备"
    is PdshHostAction.BluetoothGrant -> "蓝牙授权"
    is PdshHostAction.BluetoothRead -> "读取蓝牙数据"
    is PdshHostAction.BluetoothAlert -> "蓝牙提醒"
    is PdshHostAction.SshSaveConnection -> "保存 SSH 连接"
    is PdshHostAction.SshDeleteConnection -> "删除 SSH 连接"
    is PdshHostAction.SshInspectHostKey -> "读取 SSH 服务器指纹"
    is PdshHostAction.AndroidAdbSave -> "保存 Android ADB"
    is PdshHostAction.AndroidAdbCheck -> "测试 Android ADB 连接"
    PdshHostAction.AndroidAdbCancel -> "停止当前 Android 操作"
    PdshHostAction.AndroidAdbScan -> "扫描局域网电视"
    is PdshHostAction.AndroidAdbConnect -> "连接发现的电视"
    PdshHostAction.AndroidAdbCancelConnect -> "取消电视连接"
    is PdshHostAction.GmailConnector -> "Gmail"
    is PdshHostAction.GitHubConnector -> "GitHub"
    is PdshHostAction.MailConnector -> "邮箱"
    is PdshHostAction.TencentDocsConnector -> "腾讯文档"
    is PdshHostAction.TonoAccountRequestCode -> "获取 Tono 验证码"
    is PdshHostAction.TonoAccountSignIn -> "登录 Tono 账号"
    PdshHostAction.TonoAccountSignOut -> "退出 Tono 账号"
    is PdshHostAction.TonoAccountSetCloudTasks -> "云端任务开关"
    is PdshHostAction.TonoAccountSwitchEnvironment -> "切换云端环境"
    PdshHostAction.TonoAccountClaimCredits -> "领取积分"
    PdshHostAction.TonoAccountDismissCreditsNotice -> "关闭积分提示"
    is PdshHostAction.TonoAccountLoadActivity -> "读取明细"
    is PdshHostAction.OpenModelService -> "打开模型服务"
    is PdshHostAction.SaveMcpServer -> "保存 MCP 服务器"
    is PdshHostAction.DeleteMcpServer -> "删除 MCP 服务器"
    PdshHostAction.WriteDiagnosticsExport -> "写入诊断报告"
    PdshHostAction.ShareDiagnosticsExport -> "分享诊断报告"
    PdshHostAction.StopRuntime -> "停止本地引擎"
    PdshHostAction.RestartRuntime -> "启动本地引擎"
    PdshHostAction.RefreshRuntime -> "重新读取运行时"
    is PdshHostAction.RunShellCommand -> "运行命令"
    PdshHostAction.RefreshEgress -> "重新读取出网白名单"
    is PdshHostAction.OpenWorkbenchFile -> "读取文件预览"
    PdshHostAction.RetryWebSurface -> "重试本地引擎"
    // L24: the chat sheets' one read (both `ChatPage.swift:441`/`:449` call
    // `refreshActivity`, which fills jobs and schedules together).
    PdshHostAction.RefreshSessionActivity -> "重新读取本会话的定时任务与后台任务"
}

/**
 * The route-wide read-only statement, or `null` on a route whose actions are real.
 *
 * These are the routes §1 gives host-owned writes that this host has no command
 * for. The note is the host's disclosure; a page that owns a field for the same
 * sentence (网页搜索's `readOnlyReason`) prints it itself, and this function then
 * returns `null` so the reason is not doubled.
 */
private fun hostRouteNote(route: PdshRoute): String? = when (route) {
    PdshRoute.WorkspaceFolders -> null

    PdshRoute.ModelProvider -> null

    PdshRoute.WebSearch -> null

    PdshRoute.Mcp -> null

    is PdshRoute.McpEditor -> null

    PdshRoute.Bluetooth -> null
    PdshRoute.Ssh, is PdshRoute.SshEditor -> null
    PdshRoute.GitHubAgent -> null
    PdshRoute.AndroidAdb -> null
    PdshRoute.TonoAccount -> null
    PdshRoute.WalletTopup -> null
    // The connector pages print their own notices.
    PdshRoute.GmailConnector, PdshRoute.GitHubConnector, is PdshRoute.MailConnector, PdshRoute.TencentDocsConnector -> null

    PdshRoute.Configuration -> null
    PdshRoute.Automation -> null

    PdshRoute.PcPairing, PdshRoute.ConnectedComputer -> null

    is PdshRoute.PcSessionHistory -> null

    PdshRoute.Egress -> null

    is PdshRoute.Workbench -> null

    PdshRoute.Tools -> null

    PdshRoute.Export -> null

    is PdshRoute.Files -> null

    is PdshRoute.Preview -> null

    PdshRoute.Chat -> null

    PdshRoute.Sessions -> null

    PdshRoute.DeviceConnection -> null

    is PdshRoute.DeviceSession -> null

    // 本 session 产物 is not demo data any more (L81): the page lists the real
    // materialized workspace and its 本 session rows come from the host's own
    // per-turn write measurement. The page prints its own read states (暂无工作区 +
    // 重试, 无法读取产物 + 重试, the two sections), so a route-wide line would be a
    // second, weaker version of its disclosure — the same reason the files and
    // preview routes have none.
    is PdshRoute.SessionArtifacts -> null

    // The settings family's reference sheets render their own state: the route
    // hands each page the host's facts (聊天外观, 手机权限 — whose rows are the
    // host's own permission read, so an unread row prints no status line while the
    // audit card says 宿主没有报告使用审计) or an empty snapshot that the page prints
    // as 未知/读取不到 (配置文件, 快捷键), and the plugin page is a local matrix. A
    // host-wide line here would be a second, weaker version of the page's own
    // disclosure. None of them is a drawer row; they are opened from the settings
    // index.
    PdshRoute.AgentPresets,
    PdshRoute.PluginInventory,
    PdshRoute.PhonePermissions,
    PdshRoute.ChatPreferences,
    PdshRoute.SettingsDocument,
    PdshRoute.Shortcuts,
    -> null

    // L24: the chat family's three 内嵌子页 each print their own 读取不到 line when
    // this host made no read (`ChatSubpageFacts` stays at its "not reported"
    // default), so a route-wide note would be a second, weaker version of the
    // page's own disclosure — the same reason the settings sheets above have none.
    PdshRoute.CommandResult,
    PdshRoute.SessionJobs,
    PdshRoute.SessionSchedules,
    -> null

    PdshRoute.Home, PdshRoute.Settings, PdshRoute.Runtime, PdshRoute.WebSurface -> null

    // PR #60's 我的 / 设置 / 发现: the settings pages print their own read states as
    // the sheet does, and 发现 is a fixed list of entries into pages that do.
    PdshRoute.MeTab, PdshRoute.SettingsMore, PdshRoute.Discover -> null
}

/** The person-facing name of one settings write the host cannot persist. */
private fun settingsWriteLabel(write: SettingsWrite): String = when (write) {
    is SettingsWrite.BackgroundKeepAlive -> "后台运行开关"
    is SettingsWrite.BusyEnter -> "发送消息时的排队方式"
    is SettingsWrite.DefaultPermissionTier -> "新会话默认权限"
}

/**
 * The user-facing name of a preference row this host could not write.
 *
 * Only the rows the preference store really answers are wired, so the refusal is
 * the store's own `false` — this label exists so a future row cannot be handed
 * back as a bare id.
 */
private fun preferenceRowLabel(rowId: String): String = when (rowId) {
    SettingsScreenState.LANGUAGE_ROW_ID -> "语言"
    SettingsScreenState.APPEARANCE_ROW_ID -> "外观"
    SettingsScreenState.FONT_SIZE_ROW_ID -> "字号大小"
    SettingsScreenState.TRANSCRIPT_VIEW_ROW_ID -> "工作步骤展示"
    SettingsScreenState.COLLAPSE_TIMING_ROW_ID -> "工作步骤收起时机"
    SettingsScreenState.PERFORMANCE_ROW_ID -> "性能与用量"
    SettingsScreenState.TEXT_FONT_SIZE_ROW_ID,
    SettingsScreenState.CODE_FONT_SIZE_ROW_ID,
    SettingsScreenState.TERMINAL_FONT_SIZE_ROW_ID -> "字号大小"
    else -> rowId
}

/**
 * spec/v1/tono-account.md §11 rule 3: after a cloud 402, 「领取积分」 when the
 * account has not claimed, 「积分已用完」 without a retry control when it is used
 * up. The failed request is never re-sent from here.
 */
@Composable
private fun CreditsNoticeBar(notice: String, claiming: Boolean, onClaim: () -> Unit, onDismiss: () -> Unit) {
    val tokens = PdshThemeValues.tokens
    val type = PdshThemeValues.type
    val text = when (notice) {
        "claim" -> "还没有领取积分，领取后即可继续使用"
        "exhausted" -> "积分已用完"
        else -> "云端服务需要积分，请在 Tono 账号中查看"
    }
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.colors.code)
            .testTag(com.phonedsh.ui.page.UiPageTags.CREDITS_BANNER)
            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = tokens.geometry.bannerInsetV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        BasicText(
            text = text,
            style = type.caption.copy(color = tokens.colors.primary),
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (notice == "claim") {
            BasicText(
                text = "领取积分",
                style = type.caption.copy(color = if (claiming) tokens.colors.tertiary else tokens.colors.accent),
                modifier = Modifier
                    .clickable(enabled = !claiming, role = Role.Button, onClick = onClaim)
                    .testTag(com.phonedsh.ui.page.UiPageTags.CREDITS_BANNER_CLAIM)
                    .padding(tokens.spacing.iconText),
            )
        }
        BasicText(
            text = "✕",
            style = type.caption.copy(color = tokens.colors.secondary),
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = "关闭提示" }
                .padding(tokens.spacing.iconText),
        )
    }
}

/** One host-owned line above the page: a disclosure, then a gesture's outcome. */
@Composable
private fun HostNoteBar(text: String) {
    val tokens = PdshThemeValues.tokens
    val type = PdshThemeValues.type
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.colors.code)
            .padding(
                horizontal = tokens.geometry.pageOuterMarginH,
                vertical = tokens.geometry.bannerInsetV,
            ),
    ) {
        BasicText(
            text = text,
            style = type.caption.copy(color = tokens.colors.secondary),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/**
 * The engine's one WebView, attached as the Web surface — or the honest notice
 * that replaces it.
 *
 * The view is owned by the engine; [key] on the instance is what makes a
 * renderer-death rebuild attach the fresh view instead of the destroyed one.
 *
 * A failed engine, or a kernel whose runtime probe says the worker cannot run
 * there, must not be rendered as the WebView: an attached blank WebView is
 * indistinguishable from a hang, and the plan's §6.2/§6.3 rule is a fail-loud
 * report instead. The notice names the reason the host actually measured (the
 * engine's failure reason, or the missing feature ids) — it is not a generic
 * "something went wrong".
 */
@Composable
private fun EngineWebSurface(engine: ProbeEngineViewModel, state: EngineState) {
    val kernel = engine.kernelReport()
    val failure = (state as? EngineHostState.Failed)?.reason
    val unsupportedKernel = kernel?.verdict == KernelVerdict.UNSUPPORTED
    if (failure != null || unsupportedKernel) {
        EngineUnavailableNotice(
            title = if (unsupportedKernel) {
                UiStrings.RUNTIME_WEBVIEW_GATE_MISSING
            } else {
                UiStrings.RUNTIME_SECTION_ENGINE + "不可用"
            },
            reason = failure,
            detail = kernel?.featureGateDetail(),
        )
        return
    }
    val view: View? = engine.currentWebView()
    if (view == null) {
        Box(Modifier.fillMaxSize())
        return
    }
    key(view) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
    }
}

/**
 * The page the host renders when the engine cannot be the page.
 *
 * Same tokens and type as every other host-owned line, so it looks like part of
 * the app rather than a debug dump; the technical detail stays on its own line
 * and is allowed to be English because it is evidence (feature ids, provider).
 */
@Composable
private fun EngineUnavailableNotice(title: String, reason: String?, detail: String?) {
    val tokens = PdshThemeValues.tokens
    val type = PdshThemeValues.type
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(tokens.geometry.pageOuterMarginH),
        contentAlignment = Alignment.Center,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(tokens.geometry.bannerGap)) {
            BasicText(text = title, style = type.body.copy(color = tokens.colors.primary))
            if (reason != null) {
                BasicText(text = reason, style = type.caption.copy(color = tokens.colors.secondary))
            }
            if (detail != null) {
                BasicText(text = detail, style = type.caption.copy(color = tokens.colors.tertiary))
            }
        }
    }
}

/** The host's navigation log tag; only stable action labels are written to it. */
private const val TAG_NAV: String = "PDSHNav"

/** How long a gesture's outcome line stays on screen (four seconds). */
private const val NOTICE_MILLIS: Long = 4_000L


/** Shows exactly what the agent is about to send; nothing is sent without 发送. */
@Composable
private fun MailSendConfirmDialog(
    pending: com.phonedsh.probe.connectors.PendingMailSend,
    onAnswer: (Boolean) -> Unit,
) {
    val draft = pending.draft
    val lines = buildList {
        add("发件人：${pending.account.address}")
        add("收件人：${draft.to.joinToString(", ")}")
        if (draft.cc.isNotEmpty()) add("抄送：${draft.cc.joinToString(", ")}")
        if (draft.bcc.isNotEmpty()) add("密送：${draft.bcc.joinToString(", ")}")
        add("主题：${draft.subject}")
        add("")
        add(if (draft.body.length > 600) draft.body.take(600) + "…" else draft.body)
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { androidx.compose.material3.Text("发送这封邮件？") },
        text = {
            androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()),
            ) { androidx.compose.material3.Text(lines.joinToString("\n")) }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onAnswer(true) }) { androidx.compose.material3.Text("发送") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { onAnswer(false) }) { androidx.compose.material3.Text("取消") } },
    )
}

/**
 * Where a 发现 candidate that needs its own page goes (iOS `DeviceConnectRoute`):
 * a LAN MCP server opens MCP settings, a BLE peripheral the Bluetooth list, the
 * rest (TV without an address) the Android ADB page.
 */
internal fun discoverHandoffRoute(category: String): PdshRoute = when (category.trim().lowercase()) {
    "lan" -> PdshRoute.Mcp
    "ble", "board" -> PdshRoute.Bluetooth
    else -> PdshRoute.AndroidAdb
}

/** The 发现 › Metalio pairing card's line (iOS `pairingStatusText`); `null` hides the card. */
internal fun discoverMetalioPairingStatus(
    pairingHost: String?,
    awaitingDevice: Boolean,
    languageId: String?,
): String? {
    if (pairingHost.isNullOrBlank()) return null
    return if (awaitingDevice) {
        com.phonedsh.ui.UiStrings.settingsNativeText(
            languageId,
            "请在墨水屏上点「允许」完成配对",
            "Tap Allow on the Metalio screen to finish pairing",
        )
    } else {
        com.phonedsh.ui.UiStrings.settingsNativeText(languageId, "正在发起配对…", "Starting pairing…")
    }
}

/** The toast draws over the shell's page column. */
private const val TOAST_Z_INDEX: Float = 10f
