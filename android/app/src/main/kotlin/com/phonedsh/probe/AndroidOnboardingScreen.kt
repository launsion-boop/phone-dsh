// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.probe.bot.AppBotRoster
import com.phonedsh.ui.bot.fish.BotFishView
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.i18n.resolve
import com.phonedsh.ui.page.TonoAccountFacts
import com.phonedsh.ui.theme.UiTokens
import kotlinx.coroutines.delay

/**
 * Full-screen Spatial Liquid Onboarding flow on Android, mirroring iOS
 * `OnboardingTestFlowView.swift`:
 * - Step 0: Awaken (interactive hero BotFish)
 * - Step 1: Connect AI Service (real Tono SMS sign-in OR DeepSeek API Key save)
 * - Step 2: Living Studio (real main-Bot name + 4 hairstyles + 15 coat colors)
 * - Step 3: Local Capabilities (real Notifications / Microphone / Camera runtime permissions)
 * - Step 4: Awakened Ready (start chatting)
 *
 * Every user-visible string comes from [OnboardingCopy] so English mode is covered by
 * `AndroidOnboardingLocalizationTest`. Continuous motion honours the system
 * animator-duration scale (Reduce Motion), like `BotActivityLine`.
 */
@Composable
internal fun AndroidOnboardingScreen(
    restoringFromResume: Boolean,
    isFirstRun: Boolean,
    initialBotName: String,
    initialAppearance: BotFishAppearance,
    tonoAccount: TonoAccountFacts,
    onRequestCode: (phone: String) -> Unit,
    onSignIn: (code: String) -> Unit,
    onSignOut: () -> Unit,
    onSaveDeepSeekApiKey: (apiKey: String, model: String) -> Unit,
    onSaveBotCustomization: (name: String, appearance: BotFishAppearance) -> Unit,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val restored = remember(restoringFromResume) {
        if (restoringFromResume && OnboardingStore.shouldResume(context)) {
            OnboardingStore.snapshot(context)
        } else {
            null
        }
    }

    var step by remember { mutableIntStateOf(restored?.step ?: 0) }
    var isDark by remember { mutableStateOf(restored?.isDark ?: true) }

    // Keep system status & navigation bar glyphs legible over onboarding's own dark/light canvas.
    // SideEffect ensures onboarding wins over PdshTheme's SideEffect on every recomposition.
    SideEffect {
        val window = context.findOnboardingActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (controller != null) {
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }
    DisposableEffect(view) {
        val window = context.findOnboardingActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val previousLightStatus = controller?.isAppearanceLightStatusBars
        val previousLightNav = controller?.isAppearanceLightNavigationBars
        onDispose {
            if (controller != null) {
                if (previousLightStatus != null) controller.isAppearanceLightStatusBars = previousLightStatus
                if (previousLightNav != null) controller.isAppearanceLightNavigationBars = previousLightNav
            }
        }
    }
    var authMode by remember { mutableStateOf(restored?.authMode ?: OnboardingAuthMode.SIGN_IN) }
    var phoneNumber by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var apiKeySaved by remember { mutableStateOf(false) }
    var apiKeyClipboardEmpty by remember { mutableStateOf(false) }
    var selectedModel by remember { mutableStateOf("deepseek-flash") }
    var botName by remember {
        mutableStateOf(restored?.botName ?: initialBotName.ifBlank { AppBotRoster.DEFAULT_BOT_NAME })
    }
    var appearance by remember { mutableStateOf(restored?.appearance ?: initialAppearance) }
    var customizedBot by remember { mutableStateOf(false) }

    var pokeCount by remember { mutableIntStateOf(0) }
    var fishBounce by remember { mutableStateOf(false) }

    // Real Android runtime capability states (declared in AndroidManifest.xml / :dsh)
    var notificationsOn by remember { mutableStateOf(isNotificationsGranted(context)) }
    var micOn by remember { mutableStateOf(isPermissionGranted(context, Manifest.permission.RECORD_AUDIO)) }
    var cameraOn by remember { mutableStateOf(isPermissionGranted(context, Manifest.permission.CAMERA)) }
    var notificationsDenied by remember { mutableStateOf(false) }
    var micDenied by remember { mutableStateOf(false) }
    var cameraDenied by remember { mutableStateOf(false) }

    fun refreshPermissions() {
        notificationsOn = isNotificationsGranted(context)
        micOn = isPermissionGranted(context, Manifest.permission.RECORD_AUDIO)
        cameraOn = isPermissionGranted(context, Manifest.permission.CAMERA)
        if (notificationsOn) notificationsDenied = false
        if (micOn) micDenied = false
        if (cameraOn) cameraDenied = false
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshPermissions()
        if (granted || notificationsOn) {
            fishBounce = true
        } else {
            notificationsDenied = true
        }
    }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshPermissions()
        if (granted || micOn) {
            fishBounce = true
        } else {
            micDenied = true
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        refreshPermissions()
        if (granted || cameraOn) {
            fishBounce = true
        } else {
            cameraDenied = true
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Persist in-progress state so returning from Android Settings lands on the same step.
    LaunchedEffect(step, authMode, botName, appearance, isDark) {
        OnboardingStore.saveResume(
            context = context,
            step = step,
            authMode = authMode,
            botName = botName,
            appearance = appearance,
            isDark = isDark,
        )
    }

    // Clear SMS inputs after sign-in completes and bounce fish happily.
    LaunchedEffect(tonoAccount.signedIn) {
        if (tonoAccount.signedIn) {
            phoneNumber = ""
            smsCode = ""
            fishBounce = true
        }
    }

    LaunchedEffect(fishBounce) {
        if (fishBounce) {
            delay(420)
            fishBounce = false
        }
    }

    val isKeyValid = apiKey.trim().length >= 8
    val isStep1Ready = when (authMode) {
        OnboardingAuthMode.SIGN_IN -> tonoAccount.signedIn
        OnboardingAuthMode.API_KEY -> isKeyValid
    }

    fun finishAndClose() {
        focusManager.clearFocus()
        if (authMode == OnboardingAuthMode.API_KEY && isKeyValid && !apiKeySaved) {
            onSaveDeepSeekApiKey(apiKey.trim(), selectedModel)
            apiKeySaved = true
        }
        if (customizedBot) {
            onSaveBotCustomization(botName.trim().ifBlank { AppBotRoster.DEFAULT_BOT_NAME }, appearance)
        }
        OnboardingStore.markCompleted(context, commitNow = true)
        onFinish()
    }

    BackHandler {
        focusManager.clearFocus()
        if (step in 1..3) {
            step -= 1
        } else {
            finishAndClose()
        }
    }

    val accent = onboardingAccentColor(appearance.color)
    val groundColor by animateColorAsState(
        targetValue = if (isDark) Color(0xFF090A0C) else Color(0xFFF7F8FA),
        animationSpec = tween(420),
        label = "onboardingGround",
    )
    val inkPrimary = if (isDark) Color(0xFFF8FAFC) else Color(0xFF0C1017)
    val inkSecondary = inkPrimary.copy(alpha = if (isDark) 0.62f else 0.58f)
    val inkTertiary = inkPrimary.copy(alpha = if (isDark) 0.36f else 0.38f)
    val glassFill = if (isDark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.80f)
    val glassBorder = if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.06f)
    val statusColors = remember(isDark) { OnboardingStatusColors.resolve(isDark) }

    // Reduce Motion: with the system animator scale at 0 the hero fish keeps its static pose
    // and no infinite transition is created at all.
    val reduceMotion = remember(context) { onboardingReducedMotion(context) }
    val floatY = if (reduceMotion) {
        0f
    } else {
        val floatTransition = rememberInfiniteTransition(label = "fishFloat")
        floatTransition.animateFloat(
            initialValue = -5f,
            targetValue = 4f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "floatY",
        ).value
    }
    val fishScale by animateFloatAsState(
        targetValue = if (fishBounce) 1.07f else 1f,
        animationSpec = spring(dampingRatio = 0.58f, stiffness = 420f),
        label = "fishScale",
    )
    val fishSize by animateDpAsState(
        targetValue = when (step) {
            0, 4 -> 184.dp
            2 -> 156.dp
            else -> 132.dp
        },
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 320f),
        label = "fishSize",
    )
    val fishLifecycle = when {
        fishBounce -> BotFishLifecycle.HAPPY
        step == 1 && (phoneNumber.isNotEmpty() || apiKey.isNotEmpty()) -> BotFishLifecycle.THINKING
        else -> BotFishLifecycle.IDLE
    }

    val pokeHints = OnboardingCopy.pokeHints()
    val clipboardEmptyNotice = OnboardingCopy.clipboardEmpty()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(groundColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { focusManager.clearFocus() }
            .testTag("onboarding.root"),
    ) {
        // Subtle radial studio key light behind hero fish
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accent.copy(alpha = if (isDark) 0.20f else 0.14f),
                        Color.Transparent,
                    ),
                    center = Offset(size.width * 0.5f, size.height * 0.28f),
                    radius = size.minDimension * 0.72f,
                ),
                radius = size.minDimension * 0.72f,
                center = Offset(size.width * 0.5f, size.height * 0.28f),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top bar: Back / Theme toggle + progress dots + Skip / Close
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (step in 1..3) {
                    GlassIconCircleButton(
                        icon = PdshIcon.CHEVRON_LEFT,
                        label = OnboardingCopy.back(),
                        tint = inkPrimary,
                        fill = glassFill,
                        border = glassBorder,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            focusManager.clearFocus()
                            step -= 1
                        },
                    )
                } else {
                    GlassIconCircleButton(
                        icon = if (isDark) PdshIcon.SUN else PdshIcon.MOON,
                        label = OnboardingCopy.themeToggle(isDark),
                        tint = inkPrimary,
                        fill = glassFill,
                        border = glassBorder,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            isDark = !isDark
                        },
                    )
                }

                Spacer(Modifier.weight(1f))

                if (step in 1..3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (idx in 0..3) {
                            val active = idx == step
                            val width by animateDpAsState(
                                targetValue = if (active) 24.dp else 6.dp,
                                animationSpec = spring(dampingRatio = 0.8f),
                                label = "dot$idx",
                            )
                            Box(
                                modifier = Modifier
                                    .width(width)
                                    .height(6.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            active -> inkPrimary
                                            idx < step -> accent.copy(alpha = 0.85f)
                                            else -> inkTertiary
                                        },
                                    ),
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (step == 1 || step == 3) {
                        Text(
                            text = OnboardingCopy.skip(),
                            color = inkSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Button) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    focusManager.clearFocus()
                                    step += 1
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                    GlassIconCircleButton(
                        icon = PdshIcon.CLOSE,
                        label = OnboardingCopy.skipOnboarding(),
                        tint = inkSecondary,
                        fill = glassFill,
                        border = glassBorder,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            finishAndClose()
                        },
                    )
                }
            }

            // Scrollable main content + hero fish
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Spacer(Modifier.height(8.dp))

                // Interactive hero BotFish
                Box(
                    modifier = Modifier
                        .offset(y = floatY.dp)
                        .scale(fishScale)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            pokeCount += 1
                            fishBounce = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BotFishView(
                        lifecycle = fishLifecycle,
                        appearance = appearance,
                        crowned = true,
                        size = fishSize,
                    )
                }

                Spacer(Modifier.height(16.dp))

                AnimatedContent(
                    targetState = step,
                    transitionSpec = {
                        if (reduceMotion) {
                            fadeIn(tween(160)).togetherWith(fadeOut(tween(120)))
                        } else {
                            (fadeIn(tween(260)) + slideInVertically { it / 8 })
                                .togetherWith(fadeOut(tween(180)) + slideOutVertically { -it / 12 })
                        }
                    },
                    label = "onboardingStep",
                ) { currentStep ->
                    when (currentStep) {
                        0 -> Step0Welcome(
                            pokeHint = pokeHints[pokeCount % pokeHints.size],
                            inkPrimary = inkPrimary,
                            inkSecondary = inkSecondary,
                            glassFill = glassFill,
                            glassBorder = glassBorder,
                            isDark = isDark,
                            onStart = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                fishBounce = true
                                step = 1
                            },
                        )

                        1 -> Step1ConnectService(
                            authMode = authMode,
                            onSelectMode = {
                                authMode = it
                                apiKeyClipboardEmpty = false
                            },
                            tonoAccount = tonoAccount,
                            phoneNumber = phoneNumber,
                            onPhoneChange = { phoneNumber = it },
                            smsCode = smsCode,
                            onSmsCodeChange = { smsCode = it },
                            onRequestCode = {
                                val trimmed = phoneNumber.trim()
                                if (trimmed.isNotEmpty()) onRequestCode(trimmed)
                            },
                            onSignIn = {
                                val trimmed = smsCode.trim()
                                if (trimmed.isNotEmpty()) onSignIn(trimmed)
                            },
                            onSignOut = onSignOut,
                            apiKey = apiKey,
                            onApiKeyChange = {
                                apiKey = it
                                apiKeySaved = false
                                apiKeyClipboardEmpty = false
                            },
                            onPasteApiKey = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val pasted = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                if (!pasted.isNullOrEmpty()) {
                                    apiKey = pasted
                                    apiKeySaved = false
                                    apiKeyClipboardEmpty = false
                                    fishBounce = true
                                } else {
                                    apiKeyClipboardEmpty = true
                                }
                            },
                            onOpenKeyHelp = onboardingProviderKeyPageUrl(selectedModel)?.let { url ->
                                { openExternalUrl(context, url) }
                            },
                            selectedModel = selectedModel,
                            onSelectModel = { selectedModel = it },
                            apiKeyNotice = if (apiKeyClipboardEmpty) clipboardEmptyNotice else null,
                            statusColors = statusColors,
                            canContinue = isStep1Ready,
                            accent = accent,
                            isDark = isDark,
                            inkPrimary = inkPrimary,
                            inkSecondary = inkSecondary,
                            inkTertiary = inkTertiary,
                            glassFill = glassFill,
                            glassBorder = glassBorder,
                            onContinue = {
                                focusManager.clearFocus()
                                if (authMode == OnboardingAuthMode.API_KEY && isKeyValid) {
                                    onSaveDeepSeekApiKey(apiKey.trim(), selectedModel)
                                    apiKeySaved = true
                                }
                                fishBounce = true
                                step = 2
                            },
                        )

                        2 -> Step2LivingStudio(
                            botName = botName,
                            onBotNameChange = {
                                botName = it
                                customizedBot = true
                            },
                            appearance = appearance,
                            onSelectHairstyle = { style ->
                                appearance = appearance.copy(hairstyle = style, autoHairstyle = false)
                                customizedBot = true
                                fishBounce = true
                            },
                            onSelectColor = { color ->
                                appearance = appearance.copy(color = color, autoColor = false)
                                customizedBot = true
                                fishBounce = true
                            },
                            accent = accent,
                            isDark = isDark,
                            inkPrimary = inkPrimary,
                            inkSecondary = inkSecondary,
                            inkTertiary = inkTertiary,
                            glassFill = glassFill,
                            glassBorder = glassBorder,
                            onNext = {
                                focusManager.clearFocus()
                                customizedBot = true
                                onSaveBotCustomization(botName.trim().ifBlank { AppBotRoster.DEFAULT_BOT_NAME }, appearance)
                                step = 3
                            },
                        )

                        3 -> Step3Capabilities(
                            notificationsOn = notificationsOn,
                            notificationsDenied = notificationsDenied,
                            micOn = micOn,
                            micDenied = micDenied,
                            cameraOn = cameraOn,
                            cameraDenied = cameraDenied,
                            onTapNotifications = {
                                if (notificationsOn) return@Step3Capabilities
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsDenied) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    OnboardingStore.saveResume(context, step, authMode, botName, appearance, isDark, commitNow = true)
                                    openAppNotificationSettings(context)
                                }
                            },
                            onTapMic = {
                                if (micOn) return@Step3Capabilities
                                if (!micDenied) {
                                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    OnboardingStore.saveResume(context, step, authMode, botName, appearance, isDark, commitNow = true)
                                    openAppDetailsSettings(context)
                                }
                            },
                            onTapCamera = {
                                if (cameraOn) return@Step3Capabilities
                                if (!cameraDenied) {
                                    cameraLauncher.launch(Manifest.permission.CAMERA)
                                } else {
                                    OnboardingStore.saveResume(context, step, authMode, botName, appearance, isDark, commitNow = true)
                                    openAppDetailsSettings(context)
                                }
                            },
                            accent = accent,
                            isDark = isDark,
                            statusColors = statusColors,
                            inkPrimary = inkPrimary,
                            inkSecondary = inkSecondary,
                            inkTertiary = inkTertiary,
                            glassFill = glassFill,
                            glassBorder = glassBorder,
                            onComplete = {
                                fishBounce = true
                                step = 4
                            },
                        )

                        else -> Step4Ready(
                            botName = botName.trim().ifBlank { AppBotRoster.DEFAULT_BOT_NAME },
                            signedIn = tonoAccount.signedIn,
                            hasApiKey = isKeyValid,
                            selectedModel = selectedModel,
                            notificationsOn = notificationsOn,
                            micOn = micOn,
                            cameraOn = cameraOn,
                            isFirstRun = isFirstRun,
                            accent = accent,
                            isDark = isDark,
                            statusColors = statusColors,
                            inkPrimary = inkPrimary,
                            inkSecondary = inkSecondary,
                            glassFill = glassFill,
                            glassBorder = glassBorder,
                            onDone = { finishAndClose() },
                            onReplay = { step = 0 },
                        )
                    }
                }

                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

@Composable
private fun Step0Welcome(
    pokeHint: String,
    inkPrimary: Color,
    inkSecondary: Color,
    glassFill: Color,
    glassBorder: Color,
    isDark: Boolean,
    onStart: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = pokeHint,
            color = inkSecondary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(CircleShape)
                .background(if (isDark) Color.White.copy(alpha = 0.09f) else glassFill)
                .padding(horizontal = 14.dp, vertical = 7.dp),
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = OnboardingCopy.welcomeTitle(),
            color = inkPrimary,
            fontSize = 34.sp,
            lineHeight = 40.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = OnboardingCopy.welcomeSubtitle(),
            color = inkSecondary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(26.dp))
        OnboardingPrimaryCta(
            title = OnboardingCopy.welcomeCta(),
            isDark = isDark,
            enabled = true,
            trailingArrow = true,
            onClick = onStart,
        )
    }
}

@Composable
private fun Step1ConnectService(
    authMode: OnboardingAuthMode,
    onSelectMode: (OnboardingAuthMode) -> Unit,
    tonoAccount: TonoAccountFacts,
    phoneNumber: String,
    onPhoneChange: (String) -> Unit,
    smsCode: String,
    onSmsCodeChange: (String) -> Unit,
    onRequestCode: () -> Unit,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    apiKey: String,
    onApiKeyChange: (String) -> Unit,
    onPasteApiKey: () -> Unit,
    onOpenKeyHelp: (() -> Unit)?,
    selectedModel: String,
    onSelectModel: (String) -> Unit,
    apiKeyNotice: String?,
    statusColors: OnboardingStatusColors,
    canContinue: Boolean,
    accent: Color,
    isDark: Boolean,
    inkPrimary: Color,
    inkSecondary: Color,
    inkTertiary: Color,
    glassFill: Color,
    glassBorder: Color,
    onContinue: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            EyebrowBadge(if (authMode == OnboardingAuthMode.SIGN_IN) "TONO ACCOUNT" else "DEEPSEEK ENGINE", accent)
            Text(
                text = OnboardingCopy.connectTitle(),
                color = inkPrimary,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = if (authMode == OnboardingAuthMode.SIGN_IN) {
                    OnboardingCopy.connectSubtitleSignIn()
                } else {
                    OnboardingCopy.connectSubtitleApiKey()
                },
                color = inkSecondary,
                fontSize = 13.5.sp,
                textAlign = TextAlign.Center,
            )
        }

        // Two-option capsule switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(glassFill)
                .border(0.85.dp, glassBorder, CircleShape)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AuthTabPill(
                title = OnboardingCopy.tabSignIn(),
                icon = PdshIcon.PERSON_CIRCLE,
                selected = authMode == OnboardingAuthMode.SIGN_IN,
                isDark = isDark,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectMode(OnboardingAuthMode.SIGN_IN) },
            )
            AuthTabPill(
                title = OnboardingCopy.tabApiKey(),
                icon = PdshIcon.KEY,
                selected = authMode == OnboardingAuthMode.API_KEY,
                isDark = isDark,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectMode(OnboardingAuthMode.API_KEY) },
            )
        }

        if (authMode == OnboardingAuthMode.SIGN_IN) {
            if (tonoAccount.signedIn) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(accent.copy(alpha = if (isDark) 0.14f else 0.10f))
                        .border(1.1.dp, accent.copy(alpha = 0.68f), RoundedCornerShape(22.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(statusColors.success.copy(alpha = 0.20f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        PdshIconView(PdshIcon.CHECK, size = 18.dp, tint = statusColors.success, contentDescription = null)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(OnboardingCopy.signedInTitle(), color = inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = tonoAccount.phoneHint?.let { OnboardingCopy.phoneEnding(it) } ?: OnboardingCopy.signedInFallback(),
                            color = inkSecondary,
                            fontSize = 12.5.sp,
                        )
                    }
                    Text(
                        text = OnboardingCopy.switchAccount(),
                        color = inkSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(glassFill)
                            .clickable(enabled = !tonoAccount.busy, onClick = onSignOut)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(glassFill)
                            .border(0.9.dp, glassBorder, RoundedCornerShape(20.dp))
                            .padding(start = 18.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (phoneNumber.isEmpty()) {
                                Text(OnboardingCopy.phonePlaceholder(), color = inkTertiary, fontSize = 15.sp)
                            }
                            BasicTextField(
                                value = phoneNumber,
                                onValueChange = onPhoneChange,
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                textStyle = TextStyle(color = inkPrimary, fontSize = 15.sp),
                                cursorBrush = SolidColor(accent),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .height(38.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.06f))
                                .border(0.8.dp, glassBorder, RoundedCornerShape(14.dp))
                                .clickable(enabled = !tonoAccount.busy && phoneNumber.isNotBlank(), onClick = onRequestCode)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (tonoAccount.busy && !tonoAccount.codeSent) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = inkPrimary)
                            } else {
                                Text(
                                    text = if (tonoAccount.codeSent) OnboardingCopy.resendCode() else OnboardingCopy.getCode(),
                                    color = inkPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    if (tonoAccount.codeSent) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(glassFill)
                                .border(0.9.dp, accent.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                                .padding(start = 18.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                if (smsCode.isEmpty()) {
                                    Text(OnboardingCopy.smsPlaceholder(), color = inkTertiary, fontSize = 15.sp)
                                }
                                BasicTextField(
                                    value = smsCode,
                                    onValueChange = onSmsCodeChange,
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    textStyle = TextStyle(color = inkPrimary, fontSize = 15.sp, fontFamily = FontFamily.Monospace),
                                    cursorBrush = SolidColor(accent),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(accent)
                                    .clickable(enabled = !tonoAccount.busy && smsCode.isNotBlank(), onClick = onSignIn)
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (tonoAccount.busy) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                } else {
                                    Text(OnboardingCopy.signIn(), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    val tonoStatusText = tonoAccount.status?.toText()?.resolve().orEmpty()
                    if (tonoStatusText.isNotBlank()) {
                        Text(
                            text = tonoStatusText,
                            color = if (tonoAccount.failed) statusColors.danger else inkSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                }
            }
        } else {
            val isKeyValid = apiKey.trim().length >= 8
            var keyVisible by remember { mutableStateOf(false) }
            val keyToggleLabel = if (keyVisible) OnboardingCopy.hideKey() else OnboardingCopy.showKey()
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (isKeyValid) accent.copy(alpha = if (isDark) 0.14f else 0.10f) else glassFill)
                        .border(
                            width = if (isKeyValid) 1.2.dp else 0.9.dp,
                            color = if (isKeyValid) accent.copy(alpha = 0.80f) else glassBorder,
                            shape = RoundedCornerShape(22.dp),
                        )
                        .padding(start = 18.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (apiKey.isEmpty()) {
                            Text(OnboardingCopy.apiKeyPlaceholder(), color = inkTertiary, fontSize = 14.5.sp, fontFamily = FontFamily.Monospace)
                        }
                        BasicTextField(
                            value = apiKey,
                            onValueChange = onApiKeyChange,
                            singleLine = true,
                            // Password keyboard with autocorrect off keeps the key out of the IME's
                            // learned dictionary and suggestion strip.
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = TextStyle(color = inkPrimary, fontSize = 14.5.sp, fontFamily = FontFamily.Monospace),
                            cursorBrush = SolidColor(accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (apiKey.isNotEmpty()) {
                        Text(
                            text = if (keyVisible) OnboardingCopy.hideShort() else OnboardingCopy.showShort(),
                            color = inkSecondary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Button) { keyVisible = !keyVisible }
                                .semantics { contentDescription = keyToggleLabel }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.06f))
                            .border(0.8.dp, glassBorder, RoundedCornerShape(14.dp))
                            .clickable(onClick = onPasteApiKey)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (apiKey.isEmpty()) OnboardingCopy.pasteKey() else OnboardingCopy.repasteKey(),
                            color = inkPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (model in listOf("deepseek-flash", "deepseek-v4-pro")) {
                            val selected = selectedModel == model
                            Text(
                                text = model,
                                color = if (selected) inkPrimary else inkSecondary,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (selected) accent.copy(alpha = 0.20f) else glassFill)
                                    .border(0.8.dp, if (selected) accent.copy(alpha = 0.60f) else glassBorder, CircleShape)
                                    .clickable { onSelectModel(model) }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Text("api.deepseek.com", color = inkTertiary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }

                if (onOpenKeyHelp != null) {
                    Text(
                        text = OnboardingCopy.whereToFindKey(),
                        color = inkSecondary,
                        fontSize = 12.sp,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier
                            .align(Alignment.Start)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button, onClick = onOpenKeyHelp)
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }

                if (!apiKeyNotice.isNullOrBlank()) {
                    Text(
                        text = apiKeyNotice,
                        color = statusColors.warning,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    )
                }
            }
        }

        OnboardingPrimaryCta(
            title = OnboardingCopy.continueCta(),
            isDark = isDark,
            enabled = canContinue,
            onClick = onContinue,
        )
    }
}

@Composable
private fun Step2LivingStudio(
    botName: String,
    onBotNameChange: (String) -> Unit,
    appearance: BotFishAppearance,
    onSelectHairstyle: (BotFishHairstyle) -> Unit,
    onSelectColor: (BotFishColor) -> Unit,
    accent: Color,
    isDark: Boolean,
    inkPrimary: Color,
    inkSecondary: Color,
    inkTertiary: Color,
    glassFill: Color,
    glassBorder: Color,
    onNext: () -> Unit,
) {
    val orderedColors = remember {
        listOf(
            BotFishColor.BLUE, BotFishColor.TEAL, BotFishColor.PURPLE, BotFishColor.MAGENTA,
            BotFishColor.ORANGE, BotFishColor.AMBER, BotFishColor.GREEN, BotFishColor.SKY,
            BotFishColor.RED, BotFishColor.PEACH, BotFishColor.SILVER, BotFishColor.WHITE,
            BotFishColor.BROWN, BotFishColor.GRAY, BotFishColor.BLACK,
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Inline centered Bot name input + quick presets
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                if (botName.isEmpty()) {
                    Text(OnboardingCopy.namePlaceholder(), color = inkTertiary, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                }
                BasicTextField(
                    value = botName,
                    onValueChange = onBotNameChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = inkPrimary,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    ),
                    cursorBrush = SolidColor(accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Box(
                modifier = Modifier
                    .width(88.dp)
                    .height(2.dp)
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, accent, Color.Transparent))),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in OnboardingCopy.namePresets()) {
                    val active = botName.trim() == preset
                    Text(
                        text = preset,
                        color = if (active) inkPrimary else inkSecondary,
                        fontSize = 12.5.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (active) accent.copy(alpha = 0.18f) else glassFill)
                            .border(0.8.dp, if (active) accent.copy(alpha = 0.55f) else glassBorder, CircleShape)
                            .clickable { onBotNameChange(preset) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }

        // Studio dock: 4 hairstyles + 15 coat colors
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(glassFill)
                .border(0.9.dp, glassBorder, RoundedCornerShape(24.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                for (style in BotFishHairstyle.entries) {
                    val selected = appearance.hairstyle == style
                    val label = OnboardingCopy.hairstyle(style)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (selected) {
                                    if (isDark) Color.White.copy(alpha = 0.13f) else Color.White.copy(alpha = 0.94f)
                                } else {
                                    Color.Transparent
                                },
                            )
                            .border(0.8.dp, if (selected) glassBorder else Color.Transparent, RoundedCornerShape(14.dp))
                            .clickable { onSelectHairstyle(style) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = if (selected) inkPrimary else inkSecondary,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    orderedColors.take(8).forEach { color ->
                        ColorOrb(
                            fishColor = color,
                            selected = appearance.color == color,
                            isDark = isDark,
                            inkPrimary = inkPrimary,
                            onClick = { onSelectColor(color) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    orderedColors.drop(8).forEach { color ->
                        ColorOrb(
                            fishColor = color,
                            selected = appearance.color == color,
                            isDark = isDark,
                            inkPrimary = inkPrimary,
                            onClick = { onSelectColor(color) },
                        )
                    }
                }
            }
        }

        OnboardingPrimaryCta(
            title = OnboardingCopy.nextCta(),
            isDark = isDark,
            enabled = true,
            onClick = onNext,
        )
    }
}

@Composable
private fun Step3Capabilities(
    notificationsOn: Boolean,
    notificationsDenied: Boolean,
    micOn: Boolean,
    micDenied: Boolean,
    cameraOn: Boolean,
    cameraDenied: Boolean,
    onTapNotifications: () -> Unit,
    onTapMic: () -> Unit,
    onTapCamera: () -> Unit,
    accent: Color,
    isDark: Boolean,
    statusColors: OnboardingStatusColors,
    inkPrimary: Color,
    inkSecondary: Color,
    inkTertiary: Color,
    glassFill: Color,
    glassBorder: Color,
    onComplete: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            EyebrowBadge("LOCAL CAPABILITIES", accent)
            Text(OnboardingCopy.capabilitiesTitle(), color = inkPrimary, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(
                text = OnboardingCopy.capabilitiesSubtitle(),
                color = inkSecondary,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            CapabilityNode(
                title = OnboardingCopy.notifications(),
                icon = PdshIcon.BELL,
                isOn = notificationsOn,
                isDenied = notificationsDenied,
                accent = accent,
                isDark = isDark,
                warning = statusColors.warning,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
                glassFill = glassFill,
                glassBorder = glassBorder,
                modifier = Modifier.weight(1f),
                onClick = onTapNotifications,
            )
            CapabilityNode(
                title = OnboardingCopy.voiceChat(),
                icon = PdshIcon.MICROPHONE_PERMISSION,
                isOn = micOn,
                isDenied = micDenied,
                accent = accent,
                isDark = isDark,
                warning = statusColors.warning,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
                glassFill = glassFill,
                glassBorder = glassBorder,
                modifier = Modifier.weight(1f),
                onClick = onTapMic,
            )
            CapabilityNode(
                title = OnboardingCopy.cameraVision(),
                icon = PdshIcon.CAMERA,
                isOn = cameraOn,
                isDenied = cameraDenied,
                accent = accent,
                isDark = isDark,
                warning = statusColors.warning,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
                glassFill = glassFill,
                glassBorder = glassBorder,
                modifier = Modifier.weight(1f),
                onClick = onTapCamera,
            )
        }

        OnboardingPrimaryCta(
            title = OnboardingCopy.completeCta(),
            isDark = isDark,
            enabled = true,
            onClick = onComplete,
        )
    }
}

@Composable
private fun Step4Ready(
    botName: String,
    signedIn: Boolean,
    hasApiKey: Boolean,
    selectedModel: String,
    notificationsOn: Boolean,
    micOn: Boolean,
    cameraOn: Boolean,
    isFirstRun: Boolean,
    accent: Color,
    isDark: Boolean,
    statusColors: OnboardingStatusColors,
    inkPrimary: Color,
    inkSecondary: Color,
    glassFill: Color,
    glassBorder: Color,
    onDone: () -> Unit,
    onReplay: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.14f))
                .border(0.9.dp, accent.copy(alpha = 0.45f), CircleShape)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(statusColors.success))
            Text(
                text = when {
                    signedIn -> OnboardingCopy.readySignedIn()
                    hasApiKey -> OnboardingCopy.readyApiKey(selectedModel)
                    else -> OnboardingCopy.readyNotConnected()
                },
                color = inkPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        Text(
            text = OnboardingCopy.greeting(botName),
            color = inkPrimary,
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = OnboardingCopy.readySubtitle(),
            color = inkSecondary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )

        val notificationsChip = OnboardingCopy.notifications()
        val voiceChip = OnboardingCopy.voiceChat()
        val cameraChip = OnboardingCopy.cameraVision()
        val chips = buildList {
            if (notificationsOn) add("✦ $notificationsChip")
            if (micOn) add("✦ $voiceChip")
            if (cameraOn) add("✦ $cameraChip")
        }
        if (chips.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                chips.forEach { label ->
                    Text(
                        text = label,
                        color = inkSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(glassFill)
                            .border(0.8.dp, glassBorder, CircleShape)
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        OnboardingPrimaryCta(
            title = OnboardingCopy.startChatCta(),
            isDark = isDark,
            enabled = true,
            onClick = onDone,
        )

        if (!isFirstRun) {
            Text(
                text = OnboardingCopy.replay(),
                color = inkSecondary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onReplay)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun GlassIconCircleButton(
    icon: PdshIcon,
    label: String,
    tint: Color,
    fill: Color,
    border: Color,
    onClick: () -> Unit,
) {
    // 36 dp glass disc, 48 dp touch target (Material minimum); the label is what TalkBack reads.
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .size(36.dp)
            .clip(CircleShape)
            .background(fill)
            .border(0.9.dp, border, CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = label
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(icon, size = 16.dp, tint = tint, contentDescription = null)
    }
}

@Composable
private fun EyebrowBadge(text: String, accent: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(accent))
        Text(
            text = text,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.4.sp,
        )
    }
}

@Composable
private fun AuthTabPill(
    title: String,
    icon: PdshIcon,
    selected: Boolean,
    isDark: Boolean,
    inkPrimary: Color,
    inkSecondary: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(CircleShape)
            .background(
                if (selected) {
                    if (isDark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.96f)
                } else {
                    Color.Transparent
                },
            )
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PdshIconView(icon, size = 15.dp, tint = if (selected) inkPrimary else inkSecondary, contentDescription = null)
        Spacer(Modifier.width(6.dp))
        Text(
            text = title,
            color = if (selected) inkPrimary else inkSecondary,
            fontSize = 13.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun ColorOrb(
    fishColor: BotFishColor,
    selected: Boolean,
    isDark: Boolean,
    inkPrimary: Color,
    onClick: () -> Unit,
) {
    val swatch = remember(fishColor) { onboardingAccentColor(fishColor) }
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .border(2.dp, if (isDark) Color.White else inkPrimary, CircleShape),
            )
        }
        Box(
            modifier = Modifier
                .size(25.dp)
                .clip(CircleShape)
                .background(swatch)
                .border(
                    width = 0.8.dp,
                    color = when (fishColor) {
                        BotFishColor.BLACK -> Color.White.copy(alpha = 0.32f)
                        BotFishColor.WHITE -> Color.Black.copy(alpha = 0.18f)
                        else -> Color.Transparent
                    },
                    shape = CircleShape,
                ),
        )
    }
}

@Composable
private fun CapabilityNode(
    title: String,
    icon: PdshIcon,
    isOn: Boolean,
    isDenied: Boolean,
    accent: Color,
    isDark: Boolean,
    warning: Color,
    inkPrimary: Color,
    inkSecondary: Color,
    inkTertiary: Color,
    glassFill: Color,
    glassBorder: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .background(if (isOn) accent.copy(alpha = if (isDark) 0.14f else 0.10f) else glassFill)
            .border(
                width = if (isOn) 1.2.dp else 0.9.dp,
                color = if (isOn) accent.copy(alpha = 0.68f) else glassBorder,
                shape = RoundedCornerShape(22.dp),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 18.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (isOn) accent else if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(icon, size = 20.dp, tint = if (isOn) Color.White else inkSecondary, contentDescription = null)
        }
        Text(
            text = title,
            color = inkPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = when {
                isOn -> OnboardingCopy.capabilityGranted()
                isDenied -> OnboardingCopy.capabilityOpenSettings()
                else -> OnboardingCopy.capabilityTapToAllow()
            },
            color = when {
                isOn -> accent
                isDenied -> warning
                else -> inkTertiary
            },
            fontSize = 11.sp,
            fontWeight = if (isOn) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun OnboardingPrimaryCta(
    title: String,
    isDark: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    trailingArrow: Boolean = false,
) {
    val ink = if (isDark) Color(0xFF080A0F) else Color.White
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .alpha(if (enabled) 1f else 0.34f)
            .clip(CircleShape)
            .background(if (isDark) Color.White else Color(0xFF0C1017))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                color = ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (trailingArrow) {
                Text(
                    text = "→",
                    color = ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private tailrec fun Context.findOnboardingActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findOnboardingActivity()
    else -> null
}

/**
 * Every user-visible onboarding string, bilingual through [pdshText] so the active
 * `LocalAppLocale` (English / Chinese) decides. The screen reads only from here, and
 * `AndroidOnboardingLocalizationTest` composes these same functions in both locales.
 */
internal object OnboardingCopy {
    @Composable @ReadOnlyComposable
    fun pokeHints(): List<String> = listOf(
        pdshText("✦ 轻点小智互动", "✦ Tap your bot to say hi"),
        pdshText("✦ 小智对你眨了眨眼", "✦ Your bot just winked at you"),
        pdshText("✦ 哇，好痒！再点一下试试", "✦ Hey, that tickles! Tap again"),
        pdshText("✦ 已感受到你的指尖温度", "✦ It can feel your fingertip"),
        pdshText("✦ 随时准备好陪你出发", "✦ Ready to go whenever you are"),
    )

    // Top bar
    @Composable @ReadOnlyComposable fun back(): String = pdshText("返回", "Back")
    @Composable @ReadOnlyComposable
    fun themeToggle(isDark: Boolean): String =
        if (isDark) pdshText("浅色模式", "Light Mode") else pdshText("深色模式", "Dark Mode")
    @Composable @ReadOnlyComposable fun skip(): String = pdshText("跳过", "Skip")
    @Composable @ReadOnlyComposable fun skipOnboarding(): String = pdshText("跳过引导", "Skip onboarding")

    // Step 0
    @Composable @ReadOnlyComposable fun welcomeTitle(): String = pdshText("认识你的\n私人小智", "Meet Your\nPersonal Bot")
    @Composable @ReadOnlyComposable
    fun welcomeSubtitle(): String =
        pdshText("常驻手机的 AI 伙伴，随时响应你的想法与日常。", "Your on-device AI companion, ready whenever you are.")
    @Composable @ReadOnlyComposable fun welcomeCta(): String = pdshText("开始唤醒", "Begin Awakening")

    // Step 1
    @Composable @ReadOnlyComposable fun connectTitle(): String = pdshText("连接模型服务", "Connect AI Service")
    @Composable @ReadOnlyComposable
    fun connectSubtitleSignIn(): String =
        pdshText("登录 Tono 账号即刻使用，或切换填写自有 Key。", "Sign in with Tono to start right away, or use your own key.")
    @Composable @ReadOnlyComposable
    fun connectSubtitleApiKey(): String =
        pdshText("仅加密存于本机 Keystore，直连官方端点。", "Encrypted in this device's Keystore, sent only to the official endpoint.")
    @Composable @ReadOnlyComposable fun tabSignIn(): String = pdshText("账号登录", "Sign In")
    @Composable @ReadOnlyComposable fun tabApiKey(): String = pdshText("填写 Key", "API Key")
    @Composable @ReadOnlyComposable fun signedInTitle(): String = pdshText("Tono 账号已登录", "Signed in to Tono")
    @Composable @ReadOnlyComposable fun phoneEnding(hint: String): String = pdshText("手机号尾号 $hint", "Phone ending $hint")
    @Composable @ReadOnlyComposable fun signedInFallback(): String = pdshText("已自动启用云端模型与联网搜索", "Cloud model & web search ready")
    @Composable @ReadOnlyComposable fun switchAccount(): String = pdshText("切换", "Switch")
    @Composable @ReadOnlyComposable fun phonePlaceholder(): String = pdshText("输入手机号", "Phone number")
    @Composable @ReadOnlyComposable fun getCode(): String = pdshText("获取验证码", "Get Code")
    @Composable @ReadOnlyComposable fun resendCode(): String = pdshText("重发", "Resend")
    @Composable @ReadOnlyComposable fun smsPlaceholder(): String = pdshText("输入短信验证码", "SMS verification code")
    @Composable @ReadOnlyComposable fun signIn(): String = pdshText("登录", "Sign In")
    @Composable @ReadOnlyComposable fun apiKeyPlaceholder(): String = pdshText("粘贴 API 密钥", "Paste API key")
    @Composable @ReadOnlyComposable fun pasteKey(): String = pdshText("粘贴 Key", "Paste Key")
    @Composable @ReadOnlyComposable fun repasteKey(): String = pdshText("重贴", "Paste")
    @Composable @ReadOnlyComposable fun showKey(): String = pdshText("显示密钥", "Show key")
    @Composable @ReadOnlyComposable fun hideKey(): String = pdshText("隐藏密钥", "Hide key")
    @Composable @ReadOnlyComposable fun showShort(): String = pdshText("显示", "Show")
    @Composable @ReadOnlyComposable fun hideShort(): String = pdshText("隐藏", "Hide")
    @Composable @ReadOnlyComposable fun whereToFindKey(): String = pdshText("去哪里获取？", "Where do I find it?")
    @Composable @ReadOnlyComposable
    fun clipboardEmpty(): String = pdshText("剪贴板为空，请先复制 API Key", "Clipboard is empty — copy your API key first")
    @Composable @ReadOnlyComposable fun continueCta(): String = pdshText("继续", "Continue")

    // Step 2
    @Composable @ReadOnlyComposable fun namePlaceholder(): String = pdshText("给它起个名字", "Name your bot")

    /** Name presets; the first is the roster's canonical default Bot name (a proper noun). */
    @Composable @ReadOnlyComposable
    fun namePresets(): List<String> = listOf(
        AppBotRoster.DEFAULT_BOT_NAME,
        pdshText("首席助理", "Chief Assistant"),
        pdshText("极客搭子", "Geek Buddy"),
    )

    @Composable @ReadOnlyComposable
    fun hairstyle(style: BotFishHairstyle): String = when (style) {
        BotFishHairstyle.LONG -> pdshText("长发", "Long")
        BotFishHairstyle.TWIN_TAIL -> pdshText("双马尾", "Twins")
        BotFishHairstyle.BOB -> pdshText("短发", "Bob")
        BotFishHairstyle.SIDE_BRAID -> pdshText("侧辫", "Braid")
    }
    @Composable @ReadOnlyComposable fun nextCta(): String = pdshText("下一步", "Next")

    // Step 3
    @Composable @ReadOnlyComposable fun capabilitiesTitle(): String = pdshText("连接手机能力", "Connect Capabilities")
    @Composable @ReadOnlyComposable
    fun capabilitiesSubtitle(): String =
        pdshText("按需点亮节点，随时可在设置里开关。", "Toggle nodes on demand; change anytime in Settings.")
    @Composable @ReadOnlyComposable fun notifications(): String = pdshText("消息通知", "Alerts")
    @Composable @ReadOnlyComposable fun voiceChat(): String = pdshText("语音对话", "Voice Chat")
    @Composable @ReadOnlyComposable fun cameraVision(): String = pdshText("相机识图", "Camera Vision")
    @Composable @ReadOnlyComposable fun capabilityGranted(): String = pdshText("已授权", "Allowed")
    @Composable @ReadOnlyComposable fun capabilityOpenSettings(): String = pdshText("去设置开启", "Settings")
    @Composable @ReadOnlyComposable fun capabilityTapToAllow(): String = pdshText("轻点授权", "Allow")
    @Composable @ReadOnlyComposable fun completeCta(): String = pdshText("唤醒完成", "Complete Awakening")

    // Step 4
    @Composable @ReadOnlyComposable fun readySignedIn(): String = pdshText("Tono 账号 · 已登录", "Tono Account · Signed In")
    @Composable @ReadOnlyComposable
    fun readyApiKey(model: String): String = pdshText("DeepSeek · $model 已连接", "DeepSeek · $model Ready")
    @Composable @ReadOnlyComposable fun readyNotConnected(): String = pdshText("待登录或配置密钥", "Not connected yet")
    @Composable @ReadOnlyComposable fun greeting(botName: String): String = pdshText("你好，我是$botName", "Hi, I'm $botName")
    @Composable @ReadOnlyComposable
    fun readySubtitle(): String =
        pdshText("一切就绪，随时可以开始你的第一句对话。", "Everything is ready for your first conversation.")
    @Composable @ReadOnlyComposable fun startChatCta(): String = pdshText("开始对话", "Start Chatting")
    @Composable @ReadOnlyComposable fun replay(): String = pdshText("重新体验一遍", "Replay Onboarding")
}

/**
 * Status colours for the onboarding's own light/dark flag (independent of the app theme).
 * Warning and danger are the registered `pageWarning` / `pageDanger` tokens; success keeps
 * `#33D499` on the dark ground and uses `#15803D` on the light `#F7F8FA` ground, where
 * `#33D499` is only 1.79:1 (non-text needs 3:1).
 */
@androidx.compose.runtime.Immutable
internal data class OnboardingStatusColors(
    val warning: Color,
    val danger: Color,
    val success: Color,
) {
    companion object {
        fun resolve(dark: Boolean): OnboardingStatusColors {
            val tokens = UiTokens.resolve(dark).colors
            return OnboardingStatusColors(
                warning = tokens.pageWarning,
                danger = tokens.pageDanger,
                success = if (dark) Color(0xFF33D499) else Color(0xFF15803D),
            )
        }
    }
}

/** True when the system animator duration scale is 0 (Reduce Motion / "Remove animations"). */
internal fun onboardingReducedMotion(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/**
 * The provider console page where a user creates an API key, or null when none is known
 * (the "Where do I find it?" link is then hidden). Mirrors `OnboardingTestFlowView.providerKeyPageURL`.
 */
internal fun onboardingProviderKeyPageUrl(model: String): String? =
    PROVIDER_KEY_PAGES.entries.firstOrNull { model.startsWith(it.key) }?.value

/** Model-id prefix → official provider key console URL (allow-listed in hygiene-allow.txt). */
private val PROVIDER_KEY_PAGES: Map<String, String> = mapOf(
    "deepseek" to "https://platform.deepseek.com/api_keys",
)

private fun openExternalUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

private fun onboardingAccentColor(color: BotFishColor): Color {
    val clean = color.hex.removePrefix("#")
    val rgb = clean.toLongOrNull(16) ?: return Color(0xFF1680F3)
    return Color((0xFF000000L or rgb))
}

private fun isPermissionGranted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun isNotificationsGranted(context: Context): Boolean {
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        isPermissionGranted(context, Manifest.permission.POST_NOTIFICATIONS)
    } else {
        true
    }
}

private fun openAppNotificationSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
