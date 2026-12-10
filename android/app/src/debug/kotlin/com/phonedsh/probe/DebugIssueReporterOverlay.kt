// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.phonedsh.adb.AdbTelemetry
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private enum class IssueAnnotationTool { PEN, RECT }

private sealed interface IssueAnnotationItem {
    val color: Color

    data class Freehand(
        override val color: Color,
        val points: List<Pair<Float, Float>>,
    ) : IssueAnnotationItem

    data class RectBox(
        override val color: Color,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) : IssueAnnotationItem
}

private data class IssueReportResult(
    val ok: Boolean,
    val message: String,
)

private val ISSUE_ANNOTATION_COLORS = listOf(
    Color(0xFFFF3B30), // Red
    Color(0xFFFFD60A), // Yellow
    Color(0xFF32D2FF), // Cyan
)

private val ISSUE_CATEGORIES = listOf(
    "ADB 问题",
    "UI / 手势",
    "对话 / 模型",
    "其他",
)

private const val MAX_REPORT_BITMAP_DIM = 1440
private const val DEBUG_FAB_VIEW_TAG = "pdsh_debug_fab_window_host"

/**
 * DEBUG-only floating issue-report FAB + live screenshot annotation & upload overlay.
 *
 * Mounted in [HostShell] strictly under `BuildConfig.DEBUG` and never active in Release.
 * On real Android devices the FAB lives in a dedicated non-focusable `TYPE_APPLICATION`
 * [WindowManager] window that automatically re-elevates above `ModalBottomSheet` / `PdshSheet`
 * / `Dialog` / `BuiltInBrowserOverlay`, while the annotation editor renders in a top-level
 * full-screen [Dialog] so it also appears above any open sheet or dialog.
 */
@Composable
internal fun DebugIssueReporterOverlay(
    screen: String,
    activeBot: String,
    adbEndpoint: String,
) {
    if (!BuildConfig.DEBUG) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val isRobolectric = remember { Build.FINGERPRINT.equals("robolectric", ignoreCase = true) }

    var fabHiddenForCapture by remember { mutableStateOf(false) }
    var editorOpen by remember { mutableStateOf(false) }
    var capturedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var recentEvents by remember { mutableStateOf<List<Map<String, Any?>>>(emptyList()) }
    var captureInFlight by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            capturedBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            capturedBitmap = null
        }
    }

    fun closeEditor() {
        editorOpen = false
        val old = capturedBitmap
        capturedBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    fun launchCapture() {
        if (captureInFlight || editorOpen) return
        captureInFlight = true
        scope.launch {
            try {
                fabHiddenForCapture = true
                delay(70L)
                val activity = context.findActivity()
                val snapshotEvents = runCatching { AdbTelemetry.recentEventsSnapshot() }.getOrDefault(emptyList())
                val bitmap = captureActivityDecorBitmap(activity)
                val previous = capturedBitmap
                capturedBitmap = bitmap
                if (previous != null && previous !== bitmap && !previous.isRecycled) {
                    previous.recycle()
                }
                recentEvents = snapshotEvents
                editorOpen = true
            } finally {
                fabHiddenForCapture = false
                captureInFlight = false
            }
        }
    }

    val fabVisible = !editorOpen && !fabHiddenForCapture
    val activity = remember(context) { context.findActivity() }
    val useWindowOverlay = !isRobolectric && activity != null

    if (useWindowOverlay && activity != null) {
        DebugFabWindowHost(
            activity = activity,
            visible = fabVisible,
            elevationTrigger = "$screen|$editorOpen",
            onTap = ::launchCapture,
        )
    } else if (fabVisible) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(1000f),
        ) {
            val maxW = with(density) { maxWidth.toPx() }
            val maxH = with(density) { maxHeight.toPx() }
            val fabSizePx = with(density) { 44.dp.toPx() }
            val marginPx = with(density) { 10.dp.toPx() }
            val minY = with(density) { 64.dp.toPx() }
            val maxY = (maxH - fabSizePx - with(density) { 84.dp.toPx() }).coerceAtLeast(minY)
            val maxX = (maxW - fabSizePx - marginPx).coerceAtLeast(marginPx)

            var initialized by remember { mutableStateOf(false) }
            var fabX by remember { mutableFloatStateOf(maxX) }
            var fabY by remember { mutableFloatStateOf((maxH * 0.62f - fabSizePx / 2f).coerceIn(minY, maxY)) }
            var snapJob by remember { mutableStateOf<Job?>(null) }

            LaunchedEffect(maxW, maxH) {
                if (!initialized && maxW > 0f && maxH > 0f) {
                    fabX = maxX
                    fabY = (maxH * 0.62f - fabSizePx / 2f).coerceIn(minY, maxY)
                    initialized = true
                } else if (initialized) {
                    fabX = if (fabX + fabSizePx / 2f < maxW / 2f) marginPx else maxX
                    fabY = fabY.coerceIn(minY, maxY)
                }
            }

            val latestOnTap by rememberUpdatedState(::launchCapture)

            Box(
                modifier = Modifier
                    .offset { IntOffset(fabX.roundToInt(), fabY.roundToInt()) }
                    .size(44.dp)
                    .shadow(elevation = 8.dp, shape = CircleShape)
                    .clip(CircleShape)
                    .background(Color(0xEB181B22))
                    .border(width = 1.25.dp, color = Color(0xFFFF453A).copy(alpha = 0.85f), shape = CircleShape)
                    .semantics { contentDescription = "问题反馈悬浮按钮" }
                    .testTag("debug.issueReporter.fab")
                    .pointerInput(maxW, maxH) {
                        val slop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            snapJob?.cancel()
                            var totalDx = 0f
                            var totalDy = 0f
                            var dragged = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (!dragged) {
                                        latestOnTap()
                                    } else {
                                        val targetX = if (fabX + fabSizePx / 2f < maxW / 2f) marginPx else maxX
                                        val startX = fabX
                                        snapJob = scope.launch {
                                            animate(
                                                initialValue = startX,
                                                targetValue = targetX,
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMedium,
                                                ),
                                            ) { value, _ ->
                                                fabX = value
                                            }
                                        }
                                    }
                                    break
                                }
                                val delta = change.positionChange()
                                totalDx += delta.x
                                totalDy += delta.y
                                if (!dragged && hypot(totalDx, totalDy) > slop) {
                                    dragged = true
                                }
                                if (dragged) {
                                    fabX = (fabX + delta.x).coerceIn(marginPx, maxX)
                                    fabY = (fabY + delta.y).coerceIn(minY, maxY)
                                    change.consume()
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.WARNING,
                    size = 20.dp,
                    tint = Color(0xFFFF6961),
                    contentDescription = null,
                )
            }
        }
    }

    if (editorOpen) {
        if (useWindowOverlay) {
            Dialog(
                onDismissRequest = { closeEditor() },
                properties = DialogProperties(
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
                DisposableEffect(dialogWindow) {
                    dialogWindow?.apply {
                        setDimAmount(0f)
                        setLayout(
                            WindowManager.LayoutParams.MATCH_PARENT,
                            WindowManager.LayoutParams.MATCH_PARENT,
                        )
                    }
                    onDispose {}
                }
                DebugIssueAnnotationScreen(
                    bitmap = capturedBitmap,
                    onReplaceBitmap = { next ->
                        val old = capturedBitmap
                        capturedBitmap = next
                        if (old != null && old !== next && !old.isRecycled) old.recycle()
                    },
                    screen = screen,
                    activeBot = activeBot,
                    adbEndpoint = adbEndpoint,
                    recentEvents = recentEvents,
                    onClose = ::closeEditor,
                )
            }
        } else {
            DebugIssueAnnotationScreen(
                bitmap = capturedBitmap,
                onReplaceBitmap = { next ->
                    val old = capturedBitmap
                    capturedBitmap = next
                    if (old != null && old !== next && !old.isRecycled) old.recycle()
                },
                screen = screen,
                activeBot = activeBot,
                adbEndpoint = adbEndpoint,
                recentEvents = recentEvents,
                onClose = ::closeEditor,
            )
        }
    }
}

/**
 * Hosts the DEBUG floating FAB in its own non-focusable `TYPE_APPLICATION` [WindowManager]
 * window sized tightly to the button so all outside touches pass straight through, and
 * automatically re-elevates the window above newly opened `ModalBottomSheet` / `Dialog` overlays.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
private fun DebugFabWindowHost(
    activity: Activity,
    visible: Boolean,
    elevationTrigger: String,
    onTap: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnTap by rememberUpdatedState(onTap)
    val latestVisible by rememberUpdatedState(visible)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val holder = remember(activity) {
        DebugFabWindowHolder(
            activity = activity,
            handler = mainHandler,
            isResumed = { lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
            isVisible = { latestVisible },
            onTap = { latestOnTap() },
        )
    }

    LaunchedEffect(visible) {
        holder.setVisible(visible)
    }

    // Note: Do NOT call `scheduleElevate()` on internal route/drawer transitions
    // (`elevationTrigger`). The FAB is already a `TYPE_APPLICATION_PANEL` sub-window
    // floating above all in-window Compose drawers and routes; detaching & re-adding
    // the native `ViewRootImpl` + `BLASTBufferQueue` on every drawer/route switch
    // blocked the main thread during animations (`MAIN_BLOCKED`).
    DisposableEffect(activity, lifecycleOwner, holder) {
        val decorView = activity.window?.decorView
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            // When the Activity window loses focus while still RESUMED, a Dialog /
            // ModalBottomSheet / BuiltInBrowserOverlay just opened above it — re-add our
            // non-focusable FAB window so it floats on top of that overlay too.
            if (!hasFocus && latestVisible) {
                holder.scheduleElevate()
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    holder.ensureAttached()
                    holder.setVisible(latestVisible)
                }
                Lifecycle.Event.ON_DESTROY -> holder.detach()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        holder.ensureAttached()
        holder.setVisible(visible)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            runCatching {
                if (decorView?.viewTreeObserver?.isAlive == true) {
                    decorView.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                }
            }
            holder.detach()
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
private class DebugFabWindowHolder(
    private val activity: Activity,
    private val handler: Handler,
    private val isResumed: () -> Boolean,
    private val isVisible: () -> Boolean,
    private val onTap: () -> Unit,
) {
    private val dm = activity.resources.displayMetrics
    private val density = dm.density
    private val fabSizePx = (44f * density).roundToInt()
    private val padPx = (6f * density).roundToInt()
    private val containerSizePx = fabSizePx + padPx * 2
    private val marginPx = (10f * density).roundToInt() - padPx
    private val minY = (64f * density).roundToInt() - padPx
    private val bottomMarginPx = (84f * density).roundToInt()
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()

    private val params = WindowManager.LayoutParams(
        containerSizePx,
        containerSizePx,
        WindowManager.LayoutParams.TYPE_APPLICATION,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val maxX = (screenW - containerSizePx - marginPx).coerceAtLeast(marginPx)
        val maxY = (screenH - containerSizePx - bottomMarginPx).coerceAtLeast(minY)
        x = maxX
        y = (screenH * 0.62f - containerSizePx / 2f).roundToInt().coerceIn(minY, maxY)
    }

    private var snapAnimator: ValueAnimator? = null
    private var attached = false
    private var disposed = false

    private val elevateRunnables = mutableListOf<Runnable>()

    private val containerView: FrameLayout = FrameLayout(activity).apply {
        tag = DEBUG_FAB_VIEW_TAG
        clipChildren = false
        clipToPadding = false
        contentDescription = "问题反馈悬浮按钮"

        val badge = DebugWarningCircleView(activity, density).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(android.graphics.Color.argb(0xEB, 0x18, 0x1B, 0x22))
                setStroke(
                    (1.25f * density).roundToInt().coerceAtLeast(1),
                    android.graphics.Color.argb(0xD9, 0xFF, 0x45, 0x3A),
                )
            }
            elevation = 8f * density
        }
        addView(
            badge,
            FrameLayout.LayoutParams(fabSizePx, fabSizePx, Gravity.CENTER),
        )

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        setOnTouchListener { _, event ->
            val currentDm = activity.resources.displayMetrics
            val screenW = currentDm.widthPixels
            val screenH = currentDm.heightPixels
            val minX = marginPx
            val maxX = (screenW - containerSizePx - marginPx).coerceAtLeast(minX)
            val maxY = (screenH - containerSizePx - bottomMarginPx).coerceAtLeast(minY)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && hypot(dx, dy) > touchSlop) {
                        dragged = true
                    }
                    if (dragged) {
                        params.x = (startX + dx).roundToInt().coerceIn(minX, maxX)
                        params.y = (startY + dy).roundToInt().coerceIn(minY, maxY)
                        updateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onTap()
                    } else {
                        snapToEdge(minX, maxX, screenW)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragged) {
                        snapToEdge(minX, maxX, screenW)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge(minX: Int, maxX: Int, screenW: Int) {
        val targetX = if (params.x + containerSizePx / 2 < screenW / 2) minX else maxX
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 240L
            interpolator = OvershootInterpolator(1.05f)
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                updateLayout()
            }
            start()
        }
    }

    private fun updateLayout() {
        if (!attached || disposed || activity.isFinishing || activity.isDestroyed) return
        runCatching {
            activity.windowManager.updateViewLayout(containerView, params)
        }
    }

    fun ensureAttached() {
        if (disposed || attached || activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.decorView ?: return
        val attachNow = {
            if (!disposed && !attached && !activity.isFinishing && !activity.isDestroyed && decor.windowToken != null) {
                runCatching {
                    activity.windowManager.addView(containerView, params)
                    attached = true
                }
            }
        }
        if (decor.isAttachedToWindow && decor.windowToken != null) {
            attachNow()
        } else {
            decor.post { attachNow() }
        }
    }

    fun setVisible(show: Boolean) {
        if (disposed) return
        if (show) {
            ensureAttached()
            containerView.visibility = View.VISIBLE
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            updateLayout()
        } else {
            containerView.visibility = View.INVISIBLE
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updateLayout()
        }
    }

    fun scheduleElevate() {
        if (disposed) return
        cancelPendingElevations()
        val r = Runnable { bringToFront() }
        elevateRunnables.add(r)
        handler.postDelayed(r, 120L)
    }

    private fun bringToFront() {
        if (disposed || !isVisible() || !isResumed() || activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.decorView ?: return
        if (!decor.isAttachedToWindow || decor.windowToken == null) return
        if (!attached) {
            ensureAttached()
            return
        }
        runCatching {
            activity.windowManager.removeViewImmediate(containerView)
            attached = false
        }
        runCatching {
            activity.windowManager.addView(containerView, params)
            attached = true
        }
    }

    private fun cancelPendingElevations() {
        elevateRunnables.forEach { handler.removeCallbacks(it) }
        elevateRunnables.clear()
    }

    fun detach() {
        disposed = true
        cancelPendingElevations()
        snapAnimator?.cancel()
        snapAnimator = null
        if (attached) {
            runCatching { activity.windowManager.removeViewImmediate(containerView) }
            attached = false
        }
    }
}

/** Crisp vector warning-triangle glyph matching [PdshIcon.WARNING] inside the native FAB window. */
private class DebugWarningCircleView(
    context: Context,
    private val density: Float,
) : View(context) {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.rgb(0xFF, 0x69, 0x61)
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.rgb(0xFF, 0x69, 0x61)
        style = Paint.Style.FILL
    }
    private val trianglePath = android.graphics.Path()

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val half = 9.2f * density
        val topY = cy - half * 0.88f
        val bottomY = cy + half * 0.80f
        trianglePath.reset()
        trianglePath.moveTo(cx, topY)
        trianglePath.lineTo(cx + half, bottomY)
        trianglePath.lineTo(cx - half, bottomY)
        trianglePath.close()
        canvas.drawPath(trianglePath, strokePaint)

        // Exclamation bar
        canvas.drawLine(cx, cy - 2.6f * density, cx, cy + 2.2f * density, strokePaint)
        // Exclamation dot
        canvas.drawCircle(cx, cy + 5.1f * density, 1.15f * density, fillPaint)
    }
}

@Composable
private fun DebugIssueAnnotationScreen(
    bitmap: Bitmap?,
    onReplaceBitmap: (Bitmap) -> Unit,
    screen: String,
    activeBot: String,
    adbEndpoint: String,
    recentEvents: List<Map<String, Any?>>,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var screenshotSource by remember { mutableStateOf("in_app_window") }

    var tool by remember { mutableStateOf(IssueAnnotationTool.PEN) }
    var selectedColor by remember { mutableStateOf(ISSUE_ANNOTATION_COLORS.first()) }
    val annotations = remember { mutableStateListOf<IssueAnnotationItem>() }
    var activePenPoints by remember { mutableStateOf<List<Pair<Float, Float>>>(emptyList()) }
    var activeRectStart by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var activeRectEnd by remember { mutableStateOf<Pair<Float, Float>?>(null) }

    val prefs = remember(context) {
        context.getSharedPreferences("pdsh_debug_telemetry", Context.MODE_PRIVATE)
    }
    var selectedCategory by remember { mutableStateOf(ISSUE_CATEGORIES.first()) }
    var note by remember { mutableStateOf("") }
    var collectorOriginInput by remember {
        val initial = AdbTelemetry.collectorOrigin()
            .orEmpty()
            .trim()
            .ifEmpty { prefs.getString("collector_origin", "").orEmpty().trim() }
        if (initial.isNotEmpty()) {
            AdbTelemetry.setCollectorOrigin(initial)
        }
        mutableStateOf(initial)
    }
    var showCollectorConfig by remember { mutableStateOf(collectorOriginInput.isBlank()) }
    var submitting by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<IssueReportResult?>(null) }

    val screenshotPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val decoded = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
                if (decoded != null) {
                    withContext(Dispatchers.Main) {
                        annotations.clear()
                        screenshotSource = "system_screenshot"
                        onReplaceBitmap(decoded)
                    }
                }
            }
        }
    }

    BackHandler(enabled = true) {
        if (!submitting) onClose()
    }

    val imageBitmap = remember(bitmap) {
        bitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
    }
    val bitmapAspect = remember(bitmap) {
        if (bitmap != null && !bitmap.isRecycled && bitmap.height > 0) {
            (bitmap.width.toFloat() / bitmap.height.toFloat()).coerceIn(0.35f, 2.5f)
        } else {
            9f / 16f
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(60f)
            .background(Color(0xFF0D0F14))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { focusManager.clearFocus() }
            .testTag("debug.issueReporter.overlay"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    text = "问题标注与上报 (DEBUG)",
                    style = TextStyle(
                        color = Color(0xFFF8FAFC),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.14f))
                            .clickable(role = Role.Button, enabled = !submitting) {
                                screenshotPicker.launch("image/*")
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        BasicText(
                            text = "导入系统全屏图",
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.10f))
                            .clickable(role = Role.Button, enabled = !submitting) { onClose() }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        BasicText(
                            text = "关闭",
                            style = TextStyle(
                                color = Color(0xFFE2E8F0),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                }
            }

            // Annotation toolbar: 画笔 / 框选, colors, 撤销, 清空
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ToolChip(
                    label = "画笔",
                    selected = tool == IssueAnnotationTool.PEN,
                    onClick = { tool = IssueAnnotationTool.PEN },
                )
                ToolChip(
                    label = "框选",
                    selected = tool == IssueAnnotationTool.RECT,
                    onClick = { tool = IssueAnnotationTool.RECT },
                )
                Spacer(Modifier.width(4.dp))
                ISSUE_ANNOTATION_COLORS.forEach { swatch ->
                    val active = selectedColor == swatch
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(swatch)
                            .border(
                                width = if (active) 2.5.dp else 1.dp,
                                color = if (active) Color.White else Color.White.copy(alpha = 0.25f),
                                shape = CircleShape,
                            )
                            .clickable(role = Role.Button) { selectedColor = swatch },
                    )
                }
                Spacer(Modifier.weight(1f))
                ToolChip(
                    label = "撤销",
                    selected = false,
                    enabled = annotations.isNotEmpty(),
                    onClick = {
                        if (annotations.isNotEmpty()) annotations.removeAt(annotations.lastIndex)
                    },
                )
                ToolChip(
                    label = "清空",
                    selected = false,
                    enabled = annotations.isNotEmpty(),
                    onClick = { annotations.clear() },
                )
            }

            // Screenshot + Canvas area
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .aspectRatio(bitmapAspect, matchHeightConstraintsFirst = true)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A1D26))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                        .pointerInput(tool, selectedColor) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val w = size.width.toFloat().coerceAtLeast(1f)
                                val h = size.height.toFloat().coerceAtLeast(1f)
                                fun norm(offset: Offset): Pair<Float, Float> =
                                    (offset.x / w).coerceIn(0f, 1f) to (offset.y / h).coerceIn(0f, 1f)

                                val start = norm(down.position)
                                down.consume()
                                if (tool == IssueAnnotationTool.PEN) {
                                    val stroke = mutableListOf(start)
                                    activePenPoints = stroke.toList()
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        val pt = norm(change.position)
                                        stroke.add(pt)
                                        activePenPoints = stroke.toList()
                                        change.consume()
                                    }
                                    if (stroke.isNotEmpty()) {
                                        annotations.add(IssueAnnotationItem.Freehand(selectedColor, stroke.toList()))
                                    }
                                    activePenPoints = emptyList()
                                } else {
                                    activeRectStart = start
                                    activeRectEnd = start
                                    var end = start
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        end = norm(change.position)
                                        activeRectEnd = end
                                        change.consume()
                                    }
                                    val left = min(start.first, end.first)
                                    val top = min(start.second, end.second)
                                    val right = max(start.first, end.first)
                                    val bottom = max(start.second, end.second)
                                    if (right - left > 0.008f || bottom - top > 0.008f) {
                                        annotations.add(
                                            IssueAnnotationItem.RectBox(
                                                color = selectedColor,
                                                left = left,
                                                top = top,
                                                right = right,
                                                bottom = bottom,
                                            ),
                                        )
                                    }
                                    activeRectStart = null
                                    activeRectEnd = null
                                }
                            }
                        },
                ) {
                    if (imageBitmap != null) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = "当前页面截图",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            BasicText(
                                text = "未能捕获截图，仍可填写说明并上报埋点",
                                style = TextStyle(color = Color(0xFF94A3B8), fontSize = 13.sp),
                            )
                        }
                    }

                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val strokeWidth = (size.width * 0.01f).coerceIn(3f, 8f)
                        val strokeStyle = Stroke(
                            width = strokeWidth,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )

                        fun drawFreehand(color: Color, points: List<Pair<Float, Float>>) {
                            if (points.isEmpty()) return
                            if (points.size == 1) {
                                drawCircle(
                                    color = color,
                                    radius = strokeWidth * 0.6f,
                                    center = Offset(points[0].first * size.width, points[0].second * size.height),
                                )
                                return
                            }
                            val path = Path().apply {
                                moveTo(points[0].first * size.width, points[0].second * size.height)
                                for (i in 1 until points.size) {
                                    lineTo(points[i].first * size.width, points[i].second * size.height)
                                }
                            }
                            drawPath(path = path, color = color, style = strokeStyle)
                        }

                        annotations.forEach { item ->
                            when (item) {
                                is IssueAnnotationItem.Freehand -> drawFreehand(item.color, item.points)
                                is IssueAnnotationItem.RectBox -> {
                                    val l = item.left * size.width
                                    val t = item.top * size.height
                                    val r = item.right * size.width
                                    val b = item.bottom * size.height
                                    drawRect(
                                        color = item.color,
                                        topLeft = Offset(l, t),
                                        size = Size((r - l).coerceAtLeast(1f), (b - t).coerceAtLeast(1f)),
                                        style = strokeStyle,
                                    )
                                }
                            }
                        }

                        if (activePenPoints.isNotEmpty()) {
                            drawFreehand(selectedColor, activePenPoints)
                        }
                        val rs = activeRectStart
                        val re = activeRectEnd
                        if (rs != null && re != null) {
                            val l = min(rs.first, re.first) * size.width
                            val t = min(rs.second, re.second) * size.height
                            val r = max(rs.first, re.first) * size.width
                            val b = max(rs.second, re.second) * size.height
                            drawRect(
                                color = selectedColor,
                                topLeft = Offset(l, t),
                                size = Size((r - l).coerceAtLeast(1f), (b - t).coerceAtLeast(1f)),
                                style = strokeStyle,
                            )
                        }
                    }
                }
            }

            // Bottom report form card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF161922))
                    .border(width = 0.75.dp, color = Color.White.copy(alpha = 0.10f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Category chips
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ISSUE_CATEGORIES.forEach { cat ->
                        val active = selectedCategory == cat
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (active) Color(0xFF2563EB) else Color.White.copy(alpha = 0.08f),
                                )
                                .border(
                                    width = 0.8.dp,
                                    color = if (active) Color(0xFF60A5FA) else Color.White.copy(alpha = 0.14f),
                                    shape = CircleShape,
                                )
                                .clickable(role = Role.Button) { selectedCategory = cat }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            BasicText(
                                text = cat,
                                style = TextStyle(
                                    color = if (active) Color.White else Color(0xFFCBD5E1),
                                    fontSize = 12.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                            )
                        }
                    }
                }

                // Multiline note field
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp, max = 92.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0E1016))
                        .border(0.8.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    BasicTextField(
                        value = note,
                        onValueChange = { note = it },
                        textStyle = TextStyle(
                            color = Color(0xFFF8FAFC),
                            fontSize = 13.5.sp,
                            lineHeight = 18.sp,
                        ),
                        cursorBrush = SolidColor(Color(0xFF32D2FF)),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                        decorationBox = { inner ->
                            if (note.isEmpty()) {
                                BasicText(
                                    text = "补充复现步骤或异常现象（可选）…",
                                    style = TextStyle(
                                        color = Color(0xFF64748B),
                                        fontSize = 13.5.sp,
                                        lineHeight = 18.sp,
                                    ),
                                )
                            }
                            inner()
                        },
                    )
                }

                // Auto-attached telemetry hint + collector config toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BasicText(
                        text = "已自动附带设备信息 + 最近 ${recentEvents.size} 条 ADB 埋点",
                        style = TextStyle(
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    BasicText(
                        text = if (collectorOriginInput.isBlank()) "配置地址" else "上报地址",
                        style = TextStyle(
                            color = Color(0xFF60A5FA),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        modifier = Modifier
                            .clickable(role = Role.Button) { showCollectorConfig = !showCollectorConfig }
                            .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                    )
                }

                if (showCollectorConfig) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF1E293B))
                            .border(0.8.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        BasicTextField(
                            value = collectorOriginInput,
                            onValueChange = { collectorOriginInput = it },
                            textStyle = TextStyle(
                                color = Color(0xFFF8FAFC),
                                fontSize = 12.5.sp,
                            ),
                            cursorBrush = SolidColor(Color(0xFF32D2FF)),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { inner ->
                                if (collectorOriginInput.isEmpty()) {
                                    BasicText(
                                        text = "http://<电脑IP>:18923",
                                        style = TextStyle(
                                            color = Color(0xFF64748B),
                                            fontSize = 12.5.sp,
                                        ),
                                    )
                                }
                                inner()
                            },
                        )
                    }
                }

                // Instant success/error banner
                val banner = result
                if (banner != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (banner.ok) Color(0xFF14532D).copy(alpha = 0.75f)
                                else Color(0xFF7F1D1D).copy(alpha = 0.75f),
                            )
                            .border(
                                width = 0.8.dp,
                                color = if (banner.ok) Color(0xFF4ADE80).copy(alpha = 0.6f)
                                else Color(0xFFF87171).copy(alpha = 0.6f),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        BasicText(
                            text = banner.message,
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 12.5.sp,
                                lineHeight = 17.sp,
                            ),
                        )
                    }
                }

                // Submit button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (submitting) Color(0xFF334155) else Color(0xFF2563EB))
                        .clickable(role = Role.Button, enabled = !submitting) {
                            focusManager.clearFocus()
                            val normalizedOrigin = normalizeCollectorOriginInput(
                                collectorOriginInput.ifBlank { AdbTelemetry.collectorOrigin().orEmpty() },
                            )
                            if (normalizedOrigin == null) {
                                showCollectorConfig = true
                                result = IssueReportResult(
                                    ok = false,
                                    message = "请先填写电脑采集器地址（例如 http://<电脑IP>:18923）",
                                )
                                return@clickable
                            }
                            collectorOriginInput = normalizedOrigin
                            AdbTelemetry.setCollectorOrigin(normalizedOrigin)
                            prefs.edit().putString("collector_origin", normalizedOrigin).apply()
                            submitting = true
                            result = null
                            val itemsSnapshot = annotations.toList()
                            val noteSnapshot = note.trim()
                            val categorySnapshot = selectedCategory
                            scope.launch {
                                val outcome = submitIssueReport(
                                    collectorOrigin = normalizedOrigin,
                                    sourceBitmap = bitmap,
                                    annotations = itemsSnapshot,
                                    screenshotSource = screenshotSource,
                                    screen = screen,
                                    activeBot = activeBot,
                                    adbEndpoint = adbEndpoint,
                                    category = categorySnapshot,
                                    note = noteSnapshot,
                                    recentEvents = recentEvents,
                                )
                                result = outcome
                                submitting = false
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = if (submitting) "正在上报到电脑…" else "上报到电脑",
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    selected -> Color(0xFF2563EB)
                    enabled -> Color.White.copy(alpha = 0.10f)
                    else -> Color.White.copy(alpha = 0.04f)
                },
            )
            .clickable(role = Role.Button, enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = when {
                    selected -> Color.White
                    enabled -> Color(0xFFE2E8F0)
                    else -> Color(0xFF64748B)
                },
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

private fun normalizeCollectorOriginInput(raw: String): String? {
    var trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.contains("://")) {
        trimmed = "http://$trimmed"
    }
    trimmed = trimmed.trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) return null
    return trimmed
}

private suspend fun submitIssueReport(
    collectorOrigin: String,
    sourceBitmap: Bitmap?,
    annotations: List<IssueAnnotationItem>,
    screenshotSource: String,
    screen: String,
    activeBot: String,
    adbEndpoint: String,
    category: String,
    note: String,
    recentEvents: List<Map<String, Any?>>,
): IssueReportResult = withContext(Dispatchers.IO) {
    val endpointUrl = "${collectorOrigin.trimEnd('/')}/report"

    val screenshotBase64 = if (sourceBitmap != null && !sourceBitmap.isRecycled) {
        runCatching { renderAnnotatedPngBase64(sourceBitmap, annotations) }.getOrDefault("")
    } else {
        ""
    }

    val deviceLabel = listOf(Build.MANUFACTURER, Build.MODEL)
        .map { it.orEmpty().trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
    val osLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    val payload = JSONObject().apply {
        put("app_id", "phone-dsh")
        put("platform", "android")
        put("device", deviceLabel)
        put("os", osLabel)
        put("screen", screen)
        put("active_bot", activeBot)
        put("adb_endpoint", adbEndpoint)
        put("screenshot_source", screenshotSource)
        put("category", category)
        put("note", note)
        put("recent_adb_events", toJsonValue(recentEvents))
        put("screenshot_base64", screenshotBase64)
    }

    var conn: HttpURLConnection? = null
    try {
        conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(bodyBytes.size)
        conn.outputStream.use { it.write(bodyBytes) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty().trim()
        if (code in 200..299) {
            IssueReportResult(ok = true, message = "已上报到电脑（HTTP $code）")
        } else {
            val detail = respText.take(120).ifEmpty { endpointUrl }
            IssueReportResult(ok = false, message = "上报失败（HTTP $code）：$detail")
        }
    } catch (e: Throwable) {
        IssueReportResult(
            ok = false,
            message = "上报失败（$endpointUrl）：${e.message ?: e.javaClass.simpleName}",
        )
    } finally {
        conn?.disconnect()
    }
}

private fun renderAnnotatedPngBase64(
    source: Bitmap,
    annotations: List<IssueAnnotationItem>,
): String {
    val maxSide = max(source.width, source.height).coerceAtLeast(1)
    val scale = min(1f, MAX_REPORT_BITMAP_DIM.toFloat() / maxSide.toFloat())
    val outW = (source.width * scale).roundToInt().coerceAtLeast(1)
    val outH = (source.height * scale).roundToInt().coerceAtLeast(1)
    val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(output)
        val srcRect = android.graphics.Rect(0, 0, source.width, source.height)
        val dstRect = android.graphics.Rect(0, 0, outW, outH)
        val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, srcRect, dstRect, bitmapPaint)

        val strokeWidth = (outW * 0.008f).coerceIn(4f, 12f)
        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        annotations.forEach { item ->
            drawPaint.color = item.color.toArgb()
            when (item) {
                is IssueAnnotationItem.Freehand -> {
                    val pts = item.points
                    if (pts.size == 1) {
                        canvas.drawPoint(pts[0].first * outW, pts[0].second * outH, drawPaint)
                    } else if (pts.size > 1) {
                        val path = android.graphics.Path().apply {
                            moveTo(pts[0].first * outW, pts[0].second * outH)
                            for (i in 1 until pts.size) {
                                lineTo(pts[i].first * outW, pts[i].second * outH)
                            }
                        }
                        canvas.drawPath(path, drawPaint)
                    }
                }
                is IssueAnnotationItem.RectBox -> {
                    canvas.drawRect(
                        item.left * outW,
                        item.top * outH,
                        item.right * outW,
                        item.bottom * outH,
                        drawPaint,
                    )
                }
            }
        }

        val baos = ByteArrayOutputStream()
        output.compress(Bitmap.CompressFormat.PNG, 100, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    } finally {
        output.recycle()
    }
}

private fun toJsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Boolean, is Int, is Long, is Double, is Float -> value
    is Number -> value.toDouble()
    is Map<*, *> -> JSONObject().apply {
        for ((k, v) in value) {
            if (k != null) put(k.toString(), toJsonValue(v))
        }
    }
    is Iterable<*> -> JSONArray().apply {
        for (item in value) put(toJsonValue(item))
    }
    is Array<*> -> JSONArray().apply {
        for (item in value) put(toJsonValue(item))
    }
    else -> value.toString()
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext?.findActivity()
    else -> null
}

private suspend fun captureActivityDecorBitmap(activity: Activity?): Bitmap? {
    val window = activity?.window ?: return null
    val decorView = window.decorView
    val width = decorView.width
    val height = decorView.height
    if (width <= 0 || height <= 0) return null

    val bitmap = runCatching {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }.getOrNull() ?: return null

    val baseCaptured = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        requestPixelCopy(window, bitmap)
    } else {
        false
    }

    if (!baseCaptured) {
        val drewBase = withContext(Dispatchers.Main.immediate) {
            runCatching {
                val canvas = android.graphics.Canvas(bitmap)
                decorView.draw(canvas)
                true
            }.getOrDefault(false)
        }
        if (!drewBase) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return null
        }
    }

    // Best-effort composite any visible Dialog / ModalBottomSheet overlay windows owned by
    // this app on top of the base Activity capture (DEBUG-only visual reporting).
    withContext(Dispatchers.Main.immediate) {
        runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val wmg = wmgClass.getMethod("getInstance").invoke(null)
            val viewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val views = (viewsField.get(wmg) as? List<View>)?.toList().orEmpty()
            val decorLoc = IntArray(2)
            decorView.getLocationOnScreen(decorLoc)
            val canvas = android.graphics.Canvas(bitmap)
            for (v in views) {
                if (v === decorView || v.tag == DEBUG_FAB_VIEW_TAG || !v.isShown || v.width <= 0 || v.height <= 0) {
                    continue
                }
                val lp = v.layoutParams as? WindowManager.LayoutParams
                if (lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 && lp.dimAmount > 0f) {
                    val alpha = (lp.dimAmount.coerceIn(0f, 1f) * 255f).roundToInt()
                    canvas.drawARGB(alpha, 0, 0, 0)
                }
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                canvas.save()
                canvas.translate((loc[0] - decorLoc[0]).toFloat(), (loc[1] - decorLoc[1]).toFloat())
                v.draw(canvas)
                canvas.restore()
            }
        }
    }
    return bitmap
}

@RequiresApi(Build.VERSION_CODES.O)
private suspend fun requestPixelCopy(window: android.view.Window, bitmap: Bitmap): Boolean =
    runCatching {
        suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(
                    window,
                    bitmap,
                    { result ->
                        if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                    },
                    Handler(Looper.getMainLooper()),
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }.getOrDefault(false)
