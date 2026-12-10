// SPDX-License-Identifier: MIT
//
// Intentional dark-only hardware remote surface:
// TvMotionControllerOverlay renders a physical living-room TV remote / 6-axis motion controller
// using a dedicated dark matte palette (`TvMotionPalette` in `TvMotionStrings.kt`, `#0B0C0F`
// canvas) matching iOS `.preferredColorScheme(.dark)` to avoid living-room glare.
// Subviews are split into sibling files in `com.phonedsh.probe`:
// - `TvMotionStrings.kt` (palette + `UiStrings.settingsNativeText` localization)
// - `TvMotionSessionController.kt` (100 Hz sensor + DSU state machine)
// - `TvMotionSettingsSheet.kt` (connection editor, reconnect banner, shared chrome)
// - `TvMotionDPad.kt` (remote pad tab + accessible haptic D-Pad)
// - `TvMotionTouchPad.kt` (gesture trackpad + live screen viewer)
// - `TvMotionAppGrid.kt` (PlayOnTV dynamic apps with delete confirmation + installed apps)
// - `TvMotionDeckTab.kt` (motion hold pads + DSU gamepad deck)
package com.phonedsh.probe

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.phonedsh.adb.AdbCommandExecuting

@Composable
internal fun TvMotionControllerOverlay(
    initialHost: String,
    initialPort: Int = 5555,
    adbClient: AdbCommandExecuting,
    onDismiss: () -> Unit,
    languageId: String? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val motionController = remember(initialHost, languageId) {
        TvMotionSessionController(context, initialHost, languageId = languageId)
    }
    val remoteController = remember(initialHost, initialPort, adbClient, languageId) {
        TvAdbRemoteController(
            adbClient = adbClient,
            initialHost = initialHost,
            initialPort = initialPort,
            languageId = languageId,
        )
    }
    val motionState by motionController.state.collectAsState()
    val remoteState by remoteController.state.collectAsState()

    var activeTab by remember { mutableStateOf(TvRemoteTab.REMOTE) }
    var touchMode by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(initialHost.isBlank()) }

    fun haptic() {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    // Auto-connect ADB when opened with a host.
    LaunchedEffect(remoteController) {
        if (initialHost.isNotBlank()) {
            remoteController.connect(silent = true)
        }
    }

    // Manage tab-switch lifecycle (start/stop DSU stream & auto-refresh cleanly on tab change only).
    LaunchedEffect(activeTab) {
        if (activeTab == TvRemoteTab.MOTION) {
            remoteController.stopAutoRefresh()
            remoteController.closeFastInput()
            if (motionState.tvHost.isNotBlank() && !motionState.streaming) {
                motionController.start()
            }
        } else {
            if (motionState.streaming) motionController.stop()
            remoteController.stopAutoRefresh()
        }
    }

    // Lazy-load app lists once ADB connects while viewing the Apps tab.
    LaunchedEffect(activeTab, remoteState.connected) {
        if (activeTab == TvRemoteTab.APPS && remoteState.connected && !remoteState.appsLoaded) {
            remoteController.loadInstalledApps(force = false)
        }
    }

    // AND-BUG-04: TvMotionControllerOverlay renders a dark full-screen canvas (#0B0C0F),
    // so force light-on-dark status bar icons while mounted and restore the previous state on dispose.
    DisposableEffect(view) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val previousLightStatusBars = controller?.isAppearanceLightStatusBars
        if (controller != null) {
            controller.isAppearanceLightStatusBars = false
        }
        onDispose {
            if (controller != null && previousLightStatusBars != null) {
                controller.isAppearanceLightStatusBars = previousLightStatusBars
            }
        }
    }

    // Keep screen awake, route hardware volume keys by active tab, and clean up on close/pause.
    DisposableEffect(motionController, remoteController, view, activeTab) {
        val activity = context.findActivity()
        val mainActivity = activity as? MainActivity
        val lifecycle = (activity as? ComponentActivity)?.lifecycle
        val pauseObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                motionController.releaseButtons()
                remoteController.stopAutoRefresh()
            }
        }
        lifecycle?.addObserver(pauseObserver)
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainActivity?.setHardwareKeyHandler { event ->
            when (activeTab) {
                TvRemoteTab.MOTION -> handleTvMotionVolumeKey(
                    keyCode = event.keyCode,
                    action = event.action,
                    repeatCount = event.repeatCount,
                ) { button, pressed ->
                    if (pressed) haptic()
                    motionController.setButton(button, pressed)
                }
                TvRemoteTab.REMOTE -> {
                    if (!remoteController.state.value.connected) return@setHardwareKeyHandler false
                    val adbKey = when (event.keyCode) {
                        KeyEvent.KEYCODE_VOLUME_UP -> 24
                        KeyEvent.KEYCODE_VOLUME_DOWN -> 25
                        else -> return@setHardwareKeyHandler false
                    }
                    if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || event.repeatCount % 3 == 0)) {
                        haptic()
                        remoteController.sendKey(adbKey)
                    }
                    true
                }
                else -> false
            }
        }
        onDispose {
            mainActivity?.setHardwareKeyHandler(null)
            lifecycle?.removeObserver(pauseObserver)
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(motionController, remoteController) {
        onDispose {
            motionController.destroy()
            remoteController.dispose()
        }
    }

    val isMotionTab = activeTab == TvRemoteTab.MOTION
    val headerDotColor = if (isMotionTab) {
        when {
            !motionState.streaming -> Color(0xFF6E7380)
            motionState.assignedRole != null -> TvMotionPalette.Green
            motionState.wsConnected -> Color(0xFF5AC8FA)
            else -> TvMotionPalette.Amber
        }
    } else {
        when (remoteState.connectionState) {
            TvAdbConnectionState.CONNECTED -> TvMotionPalette.Green
            TvAdbConnectionState.CONNECTING -> Color(0xFF5AC8FA)
            TvAdbConnectionState.AWAITING_AUTH -> TvMotionPalette.Amber
            TvAdbConnectionState.DISCONNECTED -> Color(0xFF6E7380)
        }
    }
    val headerStatusText = if (isMotionTab) motionState.roleLabel else remoteState.stateLabel(languageId)
    val powerLabel = TvMotionStrings.power(languageId)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvMotionPalette.Background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Clean minimal top bar (Apple TV Remote style: Close | centered Title + status | Power + Settings)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 38.dp),
            ) {
                BasicText(
                    text = TvMotionStrings.close(languageId),
                    style = TextStyle(color = Color.White.copy(alpha = 0.88f), fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            motionController.stop()
                            remoteController.stopAutoRefresh()
                            onDismiss()
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )

                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    BasicText(
                        text = TvMotionStrings.tvRemoteTitle(languageId),
                        style = TextStyle(color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.5.dp)
                                .clip(CircleShape)
                                .background(headerDotColor),
                        )
                        BasicText(
                            text = headerStatusText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color.White.copy(alpha = 0.56f), fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }

                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!isMotionTab) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF1D181A))
                                .border(1.dp, TvMotionPalette.Red.copy(alpha = 0.28f), CircleShape)
                                .semantics {
                                    contentDescription = powerLabel
                                    role = Role.Button
                                }
                                .clickable {
                                    haptic()
                                    remoteController.sendKey(26)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(modifier = Modifier.size(15.dp)) {
                                val strokePx = 1.8.dp.toPx()
                                val inset = strokePx
                                drawArc(
                                    color = TvMotionPalette.Red,
                                    startAngle = -52f,
                                    sweepAngle = 284f,
                                    useCenter = false,
                                    topLeft = Offset(inset, inset + 1.dp.toPx()),
                                    size = Size(size.width - inset * 2, size.height - inset * 2),
                                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                                )
                                drawLine(
                                    color = TvMotionPalette.Red,
                                    start = Offset(size.width / 2f, inset * 0.4f),
                                    end = Offset(size.width / 2f, size.height * 0.48f),
                                    strokeWidth = strokePx,
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                    }
                    BasicText(
                        text = if (showEditor) {
                            TvMotionStrings.done(languageId)
                        } else {
                            TvMotionStrings.settings(languageId)
                        },
                        style = TextStyle(color = Color.White.copy(alpha = 0.78f), fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { showEditor = !showEditor }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                    )
                }
            }

            // Clean 3-tab matte segmented switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(TvMotionPalette.Surface)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                TvRemoteTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(if (selected) TvMotionPalette.SurfaceElevated else Color.Transparent)
                            .clickable { activeTab = tab }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = tab.label(languageId),
                            style = TextStyle(
                                color = if (selected) Color.White else Color.White.copy(alpha = 0.52f),
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                        )
                    }
                }
            }

            // Collapsible TV IP / ADB Port / Gamepad Name editor
            if (showEditor || remoteState.host.isBlank()) {
                TvMotionConnectionEditor(
                    host = remoteState.host,
                    portText = remoteState.portText,
                    deviceName = motionState.deviceName,
                    isMotionTab = isMotionTab,
                    languageId = languageId,
                    onHostChange = { next ->
                        remoteController.updateHost(next)
                        motionController.updateHost(next)
                    },
                    onPortChange = { remoteController.updatePort(it) },
                    onDeviceNameChange = { motionController.updateDeviceName(it) },
                    onApply = {
                        if (isMotionTab) motionController.start() else remoteController.connect(silent = false)
                        showEditor = false
                    },
                )
            }

            // Reconnect banner when ADB is disconnected on remote tabs
            if (!isMotionTab && !remoteState.connected && !showEditor) {
                TvMotionReconnectBanner(
                    state = remoteState,
                    languageId = languageId,
                    onConnect = { remoteController.connect(silent = false) },
                )
            }

            // Tab body
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    TvRemoteTab.REMOTE -> TvAdbRemotePadTab(
                        state = remoteState,
                        touchMode = touchMode,
                        languageId = languageId,
                        onTouchModeChange = { touchMode = it },
                        onKey = { code ->
                            haptic()
                            remoteController.sendKey(code)
                        },
                        onSendText = { text, submit, onClear ->
                            remoteController.sendText(text, submit, onClear)
                        },
                        onAction = { action, toast ->
                            haptic()
                            remoteController.runAction(action, successToast = toast)
                        },
                    )

                    TvRemoteTab.APPS -> TvAdbAppsTab(
                        state = remoteState,
                        languageId = languageId,
                        onRefresh = { remoteController.loadInstalledApps(force = true) },
                        onAction = { action, pkg, toast ->
                            haptic()
                            remoteController.runAction(action, packageName = pkg, successToast = toast)
                        },
                        onOpenPlayOnTvHome = {
                            haptic()
                            remoteController.openPlayOnTvHome()
                        },
                        onOpenPlayOnTvUrl = { url, onClear ->
                            haptic()
                            remoteController.openPlayOnTvUrl(url, onClear)
                        },
                        onOpenPlayOnTvApp = { app ->
                            haptic()
                            remoteController.openPlayOnTvApp(app)
                        },
                        onDeletePlayOnTvApp = { app ->
                            haptic()
                            remoteController.deletePlayOnTvApp(app)
                        },
                    )

                    TvRemoteTab.MOTION -> TvMotionDeckTab(
                        state = motionState,
                        languageId = languageId,
                        accentOrange = TvMotionPalette.AccentSlate,
                        accentBlue = TvMotionPalette.AccentBlue,
                        onSelectSlot = { slot -> motionController.updateSlot(slot) },
                        onReleaseButtons = { motionController.releaseButtons() },
                        onButton = { button, pressed ->
                            if (pressed) haptic()
                            motionController.setButton(button, pressed)
                        },
                        onDsuButton = { button, pressed ->
                            if (pressed) haptic()
                            motionController.setDsuButton(button, pressed)
                        },
                    )
                }
            }
        }

        // Transient feedback toast
        if (remoteState.toastMessage.isNotEmpty() && !isMotionTab) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 18.dp, start = 20.dp, end = 20.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xE6262E42))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(999.dp))
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            ) {
                BasicText(
                    text = remoteState.toastMessage,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = Color.White, fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
