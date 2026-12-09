// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotFishColor
import com.phonedsh.bot.profile.BotFishHairstyle
import com.phonedsh.ui.bot.fish.BotFishView
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.page.TonoAccountFacts
import kotlinx.coroutines.delay

/**
 * Full-screen Spatial Liquid Onboarding flow on Android, mirroring iOS
 * `OnboardingTestFlowView.swift`:
 * - Step 0: Awaken (interactive hero BotFish)
 * - Step 1: Connect AI Service (real Tono SMS sign-in OR DeepSeek API Key save)
 * - Step 2: Living Studio (real main-Bot name + 4 hairstyles + 15 coat colors)
 * - Step 3: Local Capabilities (real Notifications / Microphone / Camera runtime permissions)
 * - Step 4: Awakened Ready ("开始对话")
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
    var authMode by remember { mutableStateOf(restored?.authMode ?: OnboardingAuthMode.SIGN_IN) }
    var phoneNumber by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var apiKeySaved by remember { mutableStateOf(false) }
    var apiKeyNotice by remember { mutableStateOf<String?>(null) }
    var selectedModel by remember { mutableStateOf("deepseek-flash") }
    var botName by remember { mutableStateOf(restored?.botName ?: initialBotName.ifBlank { "大肥鱼" }) }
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
            onSaveBotCustomization(botName.trim().ifBlank { "大肥鱼" }, appearance)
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
    val glassFill = if (isDark) Color.White.copy(alpha = 0.07f) else Color.White.copy(alpha = 0.80f)
    val glassBorder = if (isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f)

    val floatTransition = rememberInfiniteTransition(label = "fishFloat")
    val floatY by floatTransition.animateFloat(
        initialValue = -5f,
        targetValue = 4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "floatY",
    )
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

    val pokeHints = remember {
        listOf(
            "✦ 轻点大肥鱼互动",
            "✦ 大肥鱼对你眨了眨眼",
            "✦ 哇，好痒！再点一下试试",
            "✦ 已感受到你的指尖温度",
            "✦ 随时准备好陪你出发",
        )
    }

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
                        icon = PdshIcon.MOON,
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
                            text = "跳过",
                            color = inkSecondary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    focusManager.clearFocus()
                                    step += 1
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                    GlassIconCircleButton(
                        icon = PdshIcon.CLOSE,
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
                        (fadeIn(tween(260)) + slideInVertically { it / 8 })
                            .togetherWith(fadeOut(tween(180)) + slideOutVertically { -it / 12 })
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
                                apiKeyNotice = null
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
                                apiKeyNotice = null
                            },
                            onPasteApiKey = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val pasted = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                if (!pasted.isNullOrEmpty()) {
                                    apiKey = pasted
                                    apiKeySaved = false
                                    apiKeyNotice = null
                                    fishBounce = true
                                } else {
                                    apiKeyNotice = "剪贴板为空，请先复制 API Key"
                                }
                            },
                            selectedModel = selectedModel,
                            onSelectModel = { selectedModel = it },
                            apiKeyNotice = apiKeyNotice,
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
                                onSaveBotCustomization(botName.trim().ifBlank { "大肥鱼" }, appearance)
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
                            botName = botName.trim().ifBlank { "大肥鱼" },
                            signedIn = tonoAccount.signedIn,
                            hasApiKey = isKeyValid,
                            selectedModel = selectedModel,
                            notificationsOn = notificationsOn,
                            micOn = micOn,
                            cameraOn = cameraOn,
                            isFirstRun = isFirstRun,
                            accent = accent,
                            isDark = isDark,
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
                .background(glassFill)
                .border(0.8.dp, glassBorder, CircleShape)
                .padding(horizontal = 14.dp, vertical = 7.dp),
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = "认识你的\n私人大肥鱼",
            color = inkPrimary,
            fontSize = 34.sp,
            lineHeight = 40.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "常驻手机的 AI 伙伴，随时响应你的想法与日常。",
            color = inkSecondary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(26.dp))
        OnboardingPrimaryCta(
            title = "开始唤醒",
            isDark = isDark,
            enabled = true,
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
    selectedModel: String,
    onSelectModel: (String) -> Unit,
    apiKeyNotice: String?,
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
                text = "连接模型服务",
                color = inkPrimary,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = if (authMode == OnboardingAuthMode.SIGN_IN) {
                    "登录 Tono 账号即刻使用，或切换填写自有 Key。"
                } else {
                    "仅加密存于本机 Keystore，直连官方端点。"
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
                title = "账号登录",
                icon = PdshIcon.PERSON_CIRCLE,
                selected = authMode == OnboardingAuthMode.SIGN_IN,
                isDark = isDark,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                modifier = Modifier.weight(1f),
                onClick = { onSelectMode(OnboardingAuthMode.SIGN_IN) },
            )
            AuthTabPill(
                title = "填写 Key",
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
                            .background(Color(0xFF33D499).copy(alpha = 0.20f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        PdshIconView(PdshIcon.CHECK, size = 18.dp, tint = Color(0xFF33D499), contentDescription = null)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Tono 账号已登录", color = inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = tonoAccount.phoneHint?.let { "手机号尾号 $it" } ?: "已自动启用云端模型与联网搜索",
                            color = inkSecondary,
                            fontSize = 12.5.sp,
                        )
                    }
                    Text(
                        text = "切换",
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
                                Text("输入手机号", color = inkTertiary, fontSize = 15.sp)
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
                                    text = if (tonoAccount.codeSent) "重发" else "获取验证码",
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
                                    Text("输入短信验证码", color = inkTertiary, fontSize = 15.sp)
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
                                    Text("登录", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    if (tonoAccount.status.isNotBlank()) {
                        Text(
                            text = tonoAccount.status,
                            color = if (tonoAccount.failed) Color(0xFFEF4444) else inkSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                }
            }
        } else {
            val isKeyValid = apiKey.trim().length >= 8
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
                            Text("粘贴 sk- 密钥…", color = inkTertiary, fontSize = 14.5.sp, fontFamily = FontFamily.Monospace)
                        }
                        BasicTextField(
                            value = apiKey,
                            onValueChange = onApiKeyChange,
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            textStyle = TextStyle(color = inkPrimary, fontSize = 14.5.sp, fontFamily = FontFamily.Monospace),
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
                            .clickable(onClick = onPasteApiKey)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (apiKey.isEmpty()) "粘贴 Key" else "重贴",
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

                if (!apiKeyNotice.isNullOrBlank()) {
                    Text(
                        text = apiKeyNotice,
                        color = Color(0xFFF59E0B),
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    )
                }
            }
        }

        OnboardingPrimaryCta(
            title = "继续",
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
                    Text("给它起个名字", color = inkTertiary, fontSize = 28.sp, fontWeight = FontWeight.Bold)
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
                for (preset in listOf("大肥鱼", "首席助理", "极客搭子")) {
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
                    val label = when (style) {
                        BotFishHairstyle.LONG -> "长发"
                        BotFishHairstyle.TWIN_TAIL -> "双马尾"
                        BotFishHairstyle.BOB -> "短发"
                        BotFishHairstyle.SIDE_BRAID -> "侧辫"
                    }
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
            title = "下一步",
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
            Text("连接手机能力", color = inkPrimary, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(
                text = "按需点亮节点，随时可在设置里开关。",
                color = inkSecondary,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            CapabilityNode(
                title = "消息通知",
                icon = PdshIcon.BELL,
                isOn = notificationsOn,
                isDenied = notificationsDenied,
                accent = accent,
                isDark = isDark,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
                glassFill = glassFill,
                glassBorder = glassBorder,
                modifier = Modifier.weight(1f),
                onClick = onTapNotifications,
            )
            CapabilityNode(
                title = "语音对话",
                icon = PdshIcon.MICROPHONE_PERMISSION,
                isOn = micOn,
                isDenied = micDenied,
                accent = accent,
                isDark = isDark,
                inkPrimary = inkPrimary,
                inkSecondary = inkSecondary,
                inkTertiary = inkTertiary,
                glassFill = glassFill,
                glassBorder = glassBorder,
                modifier = Modifier.weight(1f),
                onClick = onTapMic,
            )
            CapabilityNode(
                title = "相机识图",
                icon = PdshIcon.CAMERA,
                isOn = cameraOn,
                isDenied = cameraDenied,
                accent = accent,
                isDark = isDark,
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
            title = "唤醒完成",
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
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF33D499)))
            Text(
                text = when {
                    signedIn -> "Tono 账号 · 已登录"
                    hasApiKey -> "DeepSeek · $selectedModel 已连接"
                    else -> "待登录或配置密钥"
                },
                color = inkPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        Text(
            text = "你好，我是$botName",
            color = inkPrimary,
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "一切就绪，随时可以开始你的第一句对话。",
            color = inkSecondary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
        )

        val chips = buildList {
            if (notificationsOn) add("✦ 消息通知")
            if (micOn) add("✦ 语音对话")
            if (cameraOn) add("✦ 相机识图")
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
            title = "开始对话",
            isDark = isDark,
            enabled = true,
            onClick = onDone,
        )

        if (!isFirstRun) {
            Text(
                text = "重新体验一遍",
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
    tint: Color,
    fill: Color,
    border: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(fill)
            .border(0.9.dp, border, CircleShape)
            .clickable(onClick = onClick),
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
                isOn -> "已授权"
                isDenied -> "去设置开启"
                else -> "轻点授权"
            },
            color = when {
                isOn -> accent
                isDenied -> Color(0xFFF59E0B)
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
) {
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
        Text(
            text = title,
            color = if (isDark) Color(0xFF080A0F) else Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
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
