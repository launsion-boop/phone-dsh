// SPDX-License-Identifier: MIT
package com.phonedsh.probe.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.browser.BrowserActionResult
import com.phonedsh.browser.BrowserAutomationScripts
import com.phonedsh.browser.BrowserDriverException
import com.phonedsh.browser.BrowserDriving
import com.phonedsh.browser.BrowserElementInfo
import com.phonedsh.browser.BrowserFetchResult
import com.phonedsh.browser.BrowserScreenshotResult
import com.phonedsh.browser.BrowserSearchEngine
import com.phonedsh.browser.BrowserSnapshotResult
import com.phonedsh.browser.BrowserTabSummary
import com.phonedsh.browser.BrowserUrlPolicy
import com.phonedsh.browser.BrowserUserHandoffResult
import com.phonedsh.browser.BrowserUserHandoffStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

public data class AndroidBrowserTabUi(
    val id: String,
    val url: String,
    val title: String,
    val isLoading: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val desktopMode: Boolean,
)

public data class AndroidBrowserHandoffUi(
    val id: String,
    val reason: String,
    val tabId: String,
    val url: String,
    val title: String,
)

/**
 * Lightweight state observed by `HostShell` so page loads / progress ticks NEVER
 * trigger recomposition of the root application shell.
 */
public data class AndroidBrowserShellState(
    val isPresented: Boolean = false,
    val activeHandoff: AndroidBrowserHandoffUi? = null,
    val summaryLabel: String? = null,
)

public data class AndroidBrowserUiState(
    val tabs: List<AndroidBrowserTabUi> = emptyList(),
    val activeTabId: String = "",
    val activeHandoff: AndroidBrowserHandoffUi? = null,
    val lastNotice: String? = null,
    val isAgentOperating: Boolean = false,
    val searchEngine: BrowserSearchEngine = BrowserSearchEngine.defaultForLocale(),
) {
    val activeTab: AndroidBrowserTabUi?
        get() = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
}

/**
 * Process-owned, hidden-by-default Android System WebView browser runtime.
 * Uses [MutableContextWrapper] so WebViews bind to the active Activity window while
 * visible (full hardware acceleration & IME) and drop back to applicationContext when
 * hidden (zero leaks, zero reloads).
 */
internal class AndroidBrowserHost private constructor(context: Context) : BrowserDriving {
    private val appContext = context.applicationContext
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class ManagedTab(
        val id: String,
        val contextWrapper: MutableContextWrapper,
        val webView: WebView,
        var url: String = "about:blank",
        var title: String = "",
        var isLoading: Boolean = false,
        var desktopMode: Boolean = false,
        val loadWaiters: MutableList<CompletableDeferred<Unit>> = mutableListOf(),
    )

    private val managedTabs = mutableListOf<ManagedTab>()
    private var nextTabSeq = 1
    private var activeTabId = ""
    private var isPresented = false
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var searchEngine: BrowserSearchEngine =
        BrowserSearchEngine.fromStoredId(prefs.getString(BrowserSearchEngine.STORAGE_KEY, null))
    private var handoffDeferred: CompletableDeferred<BrowserUserHandoffResult>? = null
    private var handoffTimeoutJob: Job? = null
    private var agentActivityResetJob: Job? = null
    private val dnsCheckCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    private val _shellState = MutableStateFlow(AndroidBrowserShellState())
    val shellState: StateFlow<AndroidBrowserShellState> = _shellState.asStateFlow()

    private val _state = MutableStateFlow(AndroidBrowserUiState(searchEngine = searchEngine))
    val state: StateFlow<AndroidBrowserUiState> = _state.asStateFlow()

    /** Isolated progress flow so 1..100% progress ticks only redraw the 2dp hairline. */
    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    // MARK: - UI Actions

    fun openBrowserUi() {
        mainScope.launch {
            ensureAtLeastOneTab()
            isPresented = true
            updateRendererPriorities()
            _shellState.update { it.copy(isPresented = true) }
            syncState()
        }
    }

    fun hideBrowserUi() {
        mainScope.launch {
            isPresented = false
            managedTabs.forEach { it.contextWrapper.baseContext = appContext }
            updateRendererPriorities()
            _shellState.update { it.copy(isPresented = false) }
        }
    }

    fun setSearchEngine(engine: BrowserSearchEngine) {
        mainScope.launch {
            searchEngine = engine
            prefs.edit().putString(BrowserSearchEngine.STORAGE_KEY, engine.storedId).apply()
            _state.update { it.copy(searchEngine = engine) }
        }
    }

    fun takeOverFromAgent() {
        mainScope.launch {
            agentActivityResetJob?.cancel()
            agentActivityResetJob = null
            _state.update { it.copy(isAgentOperating = false) }
            if (handoffDeferred != null) {
                resolveHandoffOnMain(BrowserUserHandoffStatus.CANCELLED)
            }
            currentTabOrNull()?.webView?.stopLoading()
        }
    }

    private fun noteAgentActivityOnMain() {
        _state.update { it.copy(isAgentOperating = true) }
        agentActivityResetJob?.cancel()
        agentActivityResetJob = mainScope.launch {
            delay(3_000L)
            _state.update { it.copy(isAgentOperating = false) }
        }
    }

    fun navigateFromOmnibar(input: String) {
        mainScope.launch {
            _state.update { it.copy(lastNotice = null) }
            try {
                val url = BrowserUrlPolicy.normalizeUserInput(input, searchEngine)
                val tab = ensureAtLeastOneTab()
                tab.url = url
                tab.isLoading = url != "about:blank"
                _progress.value = if (tab.isLoading) 0.1f else 0f
                tab.webView.loadUrl(url)
                syncState()
            } catch (err: Exception) {
                _state.update { it.copy(lastNotice = err.message ?: "无效的网址。") }
            }
        }
    }

    fun goBackUi() {
        mainScope.launch {
            val tab = currentTabOrNull() ?: return@launch
            if (tab.webView.canGoBack()) tab.webView.goBack()
        }
    }

    fun goForwardUi() {
        mainScope.launch {
            val tab = currentTabOrNull() ?: return@launch
            if (tab.webView.canGoForward()) tab.webView.goForward()
        }
    }

    fun reloadOrStopUi() {
        mainScope.launch {
            val tab = currentTabOrNull() ?: return@launch
            if (tab.isLoading) {
                tab.webView.stopLoading()
                tab.isLoading = false
                _progress.value = 0f
                syncState()
            } else {
                tab.isLoading = true
                _progress.value = 0.1f
                tab.webView.reload()
                syncState()
            }
        }
    }

    fun toggleDesktopModeUi() {
        mainScope.launch {
            val tab = currentTabOrNull() ?: return@launch
            tab.desktopMode = !tab.desktopMode
            tab.webView.settings.userAgentString = if (tab.desktopMode) DESKTOP_UA else MOBILE_UA
            tab.webView.settings.useWideViewPort = tab.desktopMode
            tab.webView.settings.loadWithOverviewMode = tab.desktopMode
            syncState()
            if (tab.url.isNotBlank() && tab.url != "about:blank") {
                tab.webView.reload()
            }
        }
    }

    fun newTabUi(url: String? = null) {
        mainScope.launch {
            createTabOnMain(url, activate = true)
        }
    }

    fun selectTabUi(tabId: String) {
        mainScope.launch {
            if (managedTabs.any { it.id == tabId }) {
                activeTabId = tabId
                val cur = currentTabOrNull()
                _progress.value = if (cur?.isLoading == true) 0.25f else 0f
                syncState()
            }
        }
    }

    fun closeTabUi(tabId: String) {
        mainScope.launch {
            removeTabOnMain(tabId)
        }
    }

    fun clearDataUi(scope: String = "all") {
        mainScope.launch {
            clearDataOnMain(scope)
            _state.update {
                it.copy(lastNotice = if (scope == "cookies") "已清除站点 Cookie。" else "已清除浏览数据与 Cookie。")
            }
        }
    }

    fun completeHandoff() {
        mainScope.launch {
            resolveHandoffOnMain(BrowserUserHandoffStatus.COMPLETED)
            isPresented = false
            managedTabs.forEach { it.contextWrapper.baseContext = appContext }
            updateRendererPriorities()
            _shellState.update { it.copy(isPresented = false) }
        }
    }

    fun cancelHandoff() {
        mainScope.launch {
            resolveHandoffOnMain(BrowserUserHandoffStatus.CANCELLED)
            isPresented = false
            managedTabs.forEach { it.contextWrapper.baseContext = appContext }
            updateRendererPriorities()
            _shellState.update { it.copy(isPresented = false) }
        }
    }

    fun attachActiveWebView(container: FrameLayout, visible: Boolean) {
        container.visibility = if (visible) View.VISIBLE else View.GONE
        val tab = ensureAtLeastOneTab()
        val wv = tab.webView
        if (container.tag == tab.id && wv.parent === container) return
        tab.contextWrapper.baseContext = container.context
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.removeAllViews()
        container.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        container.tag = tab.id
        wv.onResume()
    }

    fun detachFromContainer(container: FrameLayout) {
        container.removeAllViews()
        container.tag = null
        managedTabs.forEach { it.contextWrapper.baseContext = appContext }
    }

    // MARK: - BrowserDriving Implementation

    override suspend fun navigate(url: String, tabId: String?, timeoutMs: Int): BrowserActionResult =
        withContext(Dispatchers.Main.immediate) {
            noteAgentActivityOnMain()
            val tab = requireTabOnMain(tabId)
            activeTabId = tab.id
            tab.isLoading = true
            tab.url = url
            _progress.value = 0.1f
            syncState()
            val waiter = CompletableDeferred<Unit>()
            tab.loadWaiters += waiter
            tab.webView.loadUrl(url)
            try {
                withTimeout(timeoutMs.toLong()) { waiter.await() }
            } catch (_: Exception) {
                tab.loadWaiters.remove(waiter)
                tab.webView.stopLoading()
                tab.isLoading = false
                _progress.value = 0f
                syncState()
                throw BrowserDriverException("navigation_timeout", "页面加载超时（${timeoutMs}ms），已停止当前加载。")
            }
            BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty())
        }

    override suspend fun goBack(tabId: String?): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        val tab = requireTabOnMain(tabId)
        if (!tab.webView.canGoBack()) {
            throw BrowserDriverException("cannot_go_back", "当前标签页没有上一页。")
        }
        val waiter = CompletableDeferred<Unit>()
        tab.loadWaiters += waiter
        tab.webView.goBack()
        withTimeoutOrNull(12_000L) { waiter.await() }
        tab.loadWaiters.remove(waiter)
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty())
    }

    override suspend fun goForward(tabId: String?): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        val tab = requireTabOnMain(tabId)
        if (!tab.webView.canGoForward()) {
            throw BrowserDriverException("cannot_go_forward", "当前标签页没有下一页。")
        }
        val waiter = CompletableDeferred<Unit>()
        tab.loadWaiters += waiter
        tab.webView.goForward()
        withTimeoutOrNull(12_000L) { waiter.await() }
        tab.loadWaiters.remove(waiter)
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty())
    }

    override suspend fun reload(tabId: String?): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        val tab = requireTabOnMain(tabId)
        val waiter = CompletableDeferred<Unit>()
        tab.loadWaiters += waiter
        tab.webView.reload()
        withTimeoutOrNull(20_000L) { waiter.await() }
        tab.loadWaiters.remove(waiter)
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty())
    }

    override suspend fun snapshot(
        tabId: String?,
        scope: String,
        maxTextChars: Int,
        maxElements: Int,
    ): BrowserSnapshotResult = withContext(Dispatchers.Main.immediate) {
        noteAgentActivityOnMain()
        val tab = requireTabOnMain(tabId)
        ensureMeasuredForHeadless(tab.webView)
        val raw = evalStringOnMain(tab.webView, BrowserAutomationScripts.snapshot(scope, maxTextChars, maxElements))
        val obj = parseJsonObject(raw)
        val url = (obj["url"] as? JsonString)?.value ?: tab.webView.url ?: tab.url
        val title = (obj["title"] as? JsonString)?.value ?: tab.webView.title.orEmpty()
        val moreBelow = (obj["moreBelow"] as? JsonBool)?.value ?: false
        val text = (obj["text"] as? JsonString)?.value.orEmpty()
        val elements = ((obj["elements"] as? JsonArray)?.values.orEmpty()).mapNotNull { item ->
            val m = item as? JsonObject ?: return@mapNotNull null
            val ref = (m["ref"] as? JsonString)?.value ?: return@mapNotNull null
            val tag = (m["tag"] as? JsonString)?.value ?: return@mapNotNull null
            BrowserElementInfo(
                ref = ref,
                tag = tag,
                role = (m["role"] as? JsonString)?.value.orEmpty(),
                type = (m["type"] as? JsonString)?.value.orEmpty(),
                name = (m["name"] as? JsonString)?.value.orEmpty(),
                value = (m["value"] as? JsonString)?.value.orEmpty(),
                placeholder = (m["placeholder"] as? JsonString)?.value.orEmpty(),
                href = (m["href"] as? JsonString)?.value.orEmpty(),
                disabled = (m["disabled"] as? JsonBool)?.value ?: false,
                checked = (m["checked"] as? JsonBool)?.value,
            )
        }
        BrowserSnapshotResult(
            tabId = tab.id,
            url = url,
            title = title,
            loading = tab.isLoading,
            desktopMode = tab.desktopMode,
            scope = scope,
            moreBelow = moreBelow,
            elements = elements,
            text = text,
        )
    }

    override suspend fun click(target: String, tabId: String?): BrowserActionResult =
        withContext(Dispatchers.Main.immediate) {
            noteAgentActivityOnMain()
            val tab = requireTabOnMain(tabId)
            val detail = runMutationOnMain(tab.webView, BrowserAutomationScripts.click(target))
            delay(350)
            BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), detail)
        }

    override suspend fun fill(
        target: String?,
        text: String,
        clear: Boolean,
        submit: Boolean,
        tabId: String?,
    ): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        noteAgentActivityOnMain()
        val tab = requireTabOnMain(tabId)
        val detail = runMutationOnMain(tab.webView, BrowserAutomationScripts.fill(target, text, clear, submit))
        if (submit) delay(450)
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), detail)
    }

    override suspend fun press(key: String, target: String?, tabId: String?): BrowserActionResult =
        withContext(Dispatchers.Main.immediate) {
            noteAgentActivityOnMain()
            val tab = requireTabOnMain(tabId)
            val detail = runMutationOnMain(tab.webView, BrowserAutomationScripts.press(key, target))
            delay(250)
            BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), detail)
        }

    override suspend fun selectOption(
        target: String,
        value: String?,
        label: String?,
        index: Int?,
        tabId: String?,
    ): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        noteAgentActivityOnMain()
        val tab = requireTabOnMain(tabId)
        val detail = runMutationOnMain(tab.webView, BrowserAutomationScripts.selectOption(target, value, label, index))
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), detail)
    }

    override suspend fun scroll(
        direction: String,
        amount: Int,
        selector: String?,
        tabId: String?,
    ): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        noteAgentActivityOnMain()
        val tab = requireTabOnMain(tabId)
        val detail = runMutationOnMain(tab.webView, BrowserAutomationScripts.scroll(direction, amount, selector))
        BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), detail)
    }

    override suspend fun waitFor(
        selector: String?,
        urlContains: String?,
        expression: String?,
        timeoutMs: Int,
        tabId: String?,
    ): BrowserActionResult = withContext(Dispatchers.Main.immediate) {
        val tab = requireTabOnMain(tabId)
        if (selector == null && urlContains == null && expression == null) {
            delay(minOf(timeoutMs, 10_000).toLong())
            return@withContext BrowserActionResult(tab.id, tab.webView.url ?: tab.url, tab.webView.title.orEmpty(), "waited")
        }
        val script = BrowserAutomationScripts.waitCheck(selector, urlContains, expression)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val raw = runCatching { evalStringOnMain(tab.webView, script) }.getOrNull()
            val obj = raw?.let { runCatching { parseJsonObject(it) }.getOrNull() }
            if ((obj?.get("ready") as? JsonBool)?.value == true) {
                return@withContext BrowserActionResult(
                    tab.id,
                    (obj["url"] as? JsonString)?.value ?: tab.webView.url ?: tab.url,
                    (obj["title"] as? JsonString)?.value ?: tab.webView.title.orEmpty(),
                    "condition_met",
                )
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BrowserDriverException("wait_timeout", "等待页面条件超时（${timeoutMs}ms）。")
            }
            delay(200)
        }
        @Suppress("UNREACHABLE_CODE")
        BrowserActionResult(tab.id, tab.url, tab.title)
    }

    override suspend fun fetch(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
        tabId: String?,
    ): BrowserFetchResult = withContext(Dispatchers.Main.immediate) {
        noteAgentActivityOnMain()
        val tab = requireTabOnMain(tabId)
        val slotId = "f-${UUID.randomUUID()}"
        evalStringOnMain(tab.webView, BrowserAutomationScripts.startPageFetch(slotId, url, method, headers, body, timeoutMs))
        val deadline = System.currentTimeMillis() + timeoutMs + 2_000L
        val pollScript = BrowserAutomationScripts.pollPageFetch(slotId)
        while (true) {
            delay(120)
            val raw = evalStringOnMain(tab.webView, pollScript)
            val obj = parseJsonObject(raw)
            if ((obj["done"] as? JsonBool)?.value == true) {
                val err = (obj["error"] as? JsonString)?.value
                if (!err.isNullOrEmpty()) throw BrowserDriverException("fetch_failed", err)
                val payload = obj["payload"] as? JsonObject
                    ?: throw BrowserDriverException("fetch_failed", "页面 fetch 未返回响应体。")
                val hdrs = LinkedHashMap<String, String>()
                (payload["headers"] as? JsonObject)?.members?.forEach { (k, v) ->
                    (v as? JsonString)?.value?.let { hdrs[k] = it }
                }
                return@withContext BrowserFetchResult(
                    ok = (payload["ok"] as? JsonBool)?.value ?: false,
                    status = (payload["status"] as? JsonNumber)?.raw?.toDoubleOrNull()?.toInt() ?: 0,
                    statusText = (payload["statusText"] as? JsonString)?.value.orEmpty(),
                    url = (payload["url"] as? JsonString)?.value ?: url,
                    headers = hdrs,
                    body = (payload["body"] as? JsonString)?.value.orEmpty(),
                )
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BrowserDriverException("fetch_timeout", "页面 fetch 超时（${timeoutMs}ms）。")
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw BrowserDriverException("fetch_failed", "页面 fetch 异常结束。")
    }

    override suspend fun evaluate(expression: String, tabId: String?): String =
        withContext(Dispatchers.Main.immediate) {
            noteAgentActivityOnMain()
            val tab = requireTabOnMain(tabId)
            val raw = evalStringOnMain(tab.webView, BrowserAutomationScripts.evaluate(expression))
            val obj = parseJsonObject(raw)
            if ((obj["ok"] as? JsonBool)?.value == false) {
                throw BrowserDriverException("eval_failed", (obj["error"] as? JsonString)?.value ?: "JS 执行失败。")
            }
            (obj["value"] as? JsonString)?.value.orEmpty()
        }

    override suspend fun screenshot(tabId: String?): BrowserScreenshotResult =
        withContext(Dispatchers.Main.immediate) {
            val tab = requireTabOnMain(tabId)
            val wv = tab.webView
            ensureMeasuredForHeadless(wv)
            val srcW = wv.width.coerceAtLeast(360)
            val srcH = wv.height.coerceAtLeast(640)
            val scale = minOf(1f, 720f / srcW.toFloat())
            val outW = (srcW * scale).toInt().coerceAtLeast(1)
            val outH = (srcH * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.scale(scale, scale)
                canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
                wv.draw(canvas)
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 72, out)
                BrowserScreenshotResult(
                    tabId = tab.id,
                    url = wv.url ?: tab.url,
                    title = wv.title.orEmpty(),
                    mimeType = "image/jpeg",
                    data = out.toByteArray(),
                    width = outW,
                    height = outH,
                )
            } finally {
                bmp.recycle()
            }
        }

    override suspend fun listTabs(): List<BrowserTabSummary> = withContext(Dispatchers.Main.immediate) {
        ensureAtLeastOneTab()
        managedTabs.map { it.toSummary() }
    }

    override suspend fun newTab(url: String?, activate: Boolean): BrowserTabSummary =
        withContext(Dispatchers.Main.immediate) {
            val tab = createTabOnMain(url, activate)
            if (!url.isNullOrBlank() && url != "about:blank") {
                val waiter = CompletableDeferred<Unit>()
                tab.loadWaiters += waiter
                withTimeoutOrNull(20_000L) { waiter.await() }
                tab.loadWaiters.remove(waiter)
            }
            tab.toSummary()
        }

    override suspend fun switchTab(tabId: String): BrowserTabSummary = withContext(Dispatchers.Main.immediate) {
        val tab = requireTabOnMain(tabId)
        activeTabId = tab.id
        syncState()
        tab.toSummary()
    }

    override suspend fun closeTab(tabId: String): List<BrowserTabSummary> = withContext(Dispatchers.Main.immediate) {
        if (managedTabs.none { it.id == tabId }) {
            throw BrowserDriverException("tab_not_found", "未找到标签页：$tabId")
        }
        removeTabOnMain(tabId)
        managedTabs.map { it.toSummary() }
    }

    override suspend fun clearData(scope: String): String = withContext(Dispatchers.Main.immediate) {
        clearDataOnMain(scope)
        if (scope == "cookies") "已清除 Cookie。" else "已清除全部浏览数据与 Cookie。"
    }

    override suspend fun handoffToUser(
        reason: String,
        url: String?,
        tabId: String?,
        timeoutSeconds: Int,
    ): BrowserUserHandoffResult {
        val deferred = withContext(Dispatchers.Main.immediate) {
            val tab = requireTabOnMain(tabId)
            activeTabId = tab.id
            if (!url.isNullOrBlank()) {
                val waiter = CompletableDeferred<Unit>()
                tab.loadWaiters += waiter
                tab.webView.loadUrl(url)
                withTimeoutOrNull(12_000L) { waiter.await() }
                tab.loadWaiters.remove(waiter)
            }
            resolveHandoffOnMain(BrowserUserHandoffStatus.CANCELLED)
            val currentUrl = tab.webView.url ?: url ?: "about:blank"
            val currentTitle = tab.webView.title?.trim().orEmpty()
            val gate = CompletableDeferred<BrowserUserHandoffResult>()
            handoffDeferred = gate
            val banner = AndroidBrowserHandoffUi(
                id = UUID.randomUUID().toString(),
                reason = reason,
                tabId = tab.id,
                url = currentUrl,
                title = currentTitle,
            )
            _state.update { it.copy(activeHandoff = banner) }
            _shellState.update { it.copy(activeHandoff = banner) }
            handoffTimeoutJob?.cancel()
            handoffTimeoutJob = mainScope.launch {
                delay(timeoutSeconds * 1000L)
                resolveHandoffOnMain(BrowserUserHandoffStatus.TIMEOUT)
            }
            gate
        }
        return deferred.await()
    }

    override suspend fun cancelPendingUserHandoff() {
        withContext(Dispatchers.Main.immediate) {
            resolveHandoffOnMain(BrowserUserHandoffStatus.CANCELLED)
        }
    }

    // MARK: - Internal Main-Thread WebView Management

    private fun ensureAtLeastOneTab(): ManagedTab =
        currentTabOrNull() ?: createTabOnMain(null, activate = true)

    private fun currentTabOrNull(): ManagedTab? =
        managedTabs.firstOrNull { it.id == activeTabId } ?: managedTabs.firstOrNull()

    private fun requireTabOnMain(tabId: String?): ManagedTab {
        if (!tabId.isNullOrBlank()) {
            return managedTabs.firstOrNull { it.id == tabId }
                ?: throw BrowserDriverException("tab_not_found", "未找到标签页：$tabId")
        }
        return ensureAtLeastOneTab()
    }

    private fun updateRendererPriorities() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val priority = if (isPresented) WebView.RENDERER_PRIORITY_IMPORTANT else WebView.RENDERER_PRIORITY_BOUND
            managedTabs.forEach {
                it.webView.setRendererPriorityPolicy(priority, false)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTabOnMain(initialUrl: String?, activate: Boolean): ManagedTab {
        val wrapper = MutableContextWrapper(appContext)
        val webView = WebView(wrapper)
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isNestedScrollingEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val priority = if (isPresented) WebView.RENDERER_PRIORITY_IMPORTANT else WebView.RENDERER_PRIORITY_BOUND
            webView.setRendererPriorityPolicy(priority, false)
        }

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        // Strictly block local file / content provider access; zero @JavascriptInterface bridges.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.userAgentString = MOBILE_UA

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        val id = "tab-${nextTabSeq++}"
        val tab = ManagedTab(id = id, contextWrapper = wrapper, webView = webView)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url ?: return false
                if (isAllowedAndroidUriFast(uri)) return false
                if (request.isForMainFrame) {
                    val hostOrScheme = uri.host ?: uri.scheme ?: ""
                    _state.update { it.copy(lastNotice = "已拦截不安全的地址：$hostOrScheme") }
                }
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url ?: return null
                // Zero-allocation fast path: avoid URI() parsing & exceptions on every image/JS/CSS sub-resource.
                if (!isAllowedAndroidUriFast(uri) || resolvesToBlockedLoopback(uri)) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Blocked",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                tab.url = url ?: tab.url
                tab.isLoading = true
                if (tab.id == activeTabId) _progress.value = 0.1f
                syncState()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                tab.url = url ?: view.url ?: tab.url
                tab.title = view.title?.trim().orEmpty()
                tab.isLoading = false
                if (tab.id == activeTabId) _progress.value = 1f
                // Never block the main UI thread with synchronous SQLite cookie flush!
                ioScope.launch {
                    runCatching { CookieManager.getInstance().flush() }
                }
                val waiters = tab.loadWaiters.toList()
                tab.loadWaiters.clear()
                waiters.forEach { it.complete(Unit) }
                syncState()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                // ONLY update the isolated progress flow — zero HostShell or tab list recomposition!
                if (tab.id == activeTabId) {
                    _progress.value = (newProgress / 100f).coerceIn(0f, 1f)
                }
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                val clean = title?.trim().orEmpty()
                if (clean != tab.title) {
                    tab.title = clean
                    syncState()
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = createTabOnMain(null, activate = true)
                transport.webView = popup.webView
                resultMsg.sendToTarget()
                return true
            }
        }

        managedTabs.add(tab)
        if (activate || activeTabId.isEmpty()) {
            activeTabId = id
        }
        if (!initialUrl.isNullOrBlank() && initialUrl != "about:blank") {
            tab.url = initialUrl
            tab.isLoading = true
            webView.loadUrl(initialUrl)
        }
        syncState()
        return tab
    }

    /** Zero-allocation fast path checking an already-parsed Android [Uri]. */
    private fun isAllowedAndroidUriFast(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "about") return uri.schemeSpecificPart.equals("blank", ignoreCase = true)
        // Allow data:/blob: for inline subresources only? Block data:/file:/content:/javascript: everywhere for top-level,
        // and only allow http/https with non-loopback hosts.
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        return !BrowserUrlPolicy.isBlockedHost(host)
    }

    /**
     * Runs on WebView's IO thread inside [WebViewClient.shouldInterceptRequest] to defend
     * against DNS rebinding: if a public hostname resolves to loopback or unspecified,
     * block the request with HTTP 403. Cached briefly (10s) to keep sub-resource loads fast.
     */
    private fun resolvesToBlockedLoopback(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        if (host.contains(':') || host.all { it in '0'..'9' || it == '.' }) return false
        val now = System.currentTimeMillis()
        dnsCheckCache[host]?.let { (expiresAt, blocked) ->
            if (now < expiresAt) return blocked
        }
        val blocked = try {
            InetAddress.getAllByName(host).any { BrowserUrlPolicy.isBlockedAddress(it) }
        } catch (_: Exception) {
            false
        }
        if (dnsCheckCache.size > 256) dnsCheckCache.clear()
        dnsCheckCache[host] = (now + DNS_CACHE_TTL_MS) to blocked
        return blocked
    }

    private fun removeTabOnMain(tabId: String) {
        val idx = managedTabs.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        val removed = managedTabs.removeAt(idx)
        removed.loadWaiters.forEach { it.cancel() }
        removed.loadWaiters.clear()
        (removed.webView.parent as? ViewGroup)?.removeView(removed.webView)
        removed.contextWrapper.baseContext = appContext
        removed.webView.stopLoading()
        removed.webView.destroy()

        if (managedTabs.isEmpty()) {
            createTabOnMain(null, activate = true)
        } else if (activeTabId == tabId) {
            activeTabId = managedTabs[minOf(idx, managedTabs.lastIndex)].id
            syncState()
        } else {
            syncState()
        }
    }

    private fun clearDataOnMain(scope: String) {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        ioScope.launch { runCatching { cm.flush() } }
        if (scope != "cookies") {
            WebStorage.getInstance().deleteAllData()
            managedTabs.forEach { it.webView.clearCache(true) }
        }
    }

    private fun resolveHandoffOnMain(status: BrowserUserHandoffStatus) {
        handoffTimeoutJob?.cancel()
        handoffTimeoutJob = null
        val active = _state.value.activeHandoff
        _state.update { it.copy(activeHandoff = null) }
        _shellState.update { it.copy(activeHandoff = null) }
        val deferred = handoffDeferred ?: return
        handoffDeferred = null
        val tab = managedTabs.firstOrNull { it.id == active?.tabId } ?: currentTabOrNull()
        deferred.complete(
            BrowserUserHandoffResult(
                status = status,
                tabId = tab?.id ?: active?.tabId ?: activeTabId,
                url = tab?.webView?.url ?: tab?.url ?: active?.url ?: "about:blank",
                title = tab?.webView?.title?.trim() ?: tab?.title ?: active?.title.orEmpty(),
            ),
        )
    }

    private fun ensureMeasuredForHeadless(webView: WebView) {
        if (webView.width > 0 && webView.height > 0) return
        val w = 1080
        val h = 2160
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        webView.layout(0, 0, w, h)
    }

    private suspend fun evalStringOnMain(webView: WebView, script: String): String =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { raw ->
                if (!cont.isActive) return@evaluateJavascript
                cont.resume(decodeJsEvalString(raw))
            }
        }

    private suspend fun runMutationOnMain(webView: WebView, script: String): String {
        val raw = evalStringOnMain(webView, script)
        val obj = parseJsonObject(raw)
        if ((obj["ok"] as? JsonBool)?.value == false) {
            val code = (obj["code"] as? JsonString)?.value?.takeIf { it.isNotBlank() } ?: "action_failed"
            throw BrowserDriverException(code, (obj["error"] as? JsonString)?.value ?: "页面操作失败。")
        }
        return (obj["detail"] as? JsonString)?.value.orEmpty()
    }

    private fun decodeJsEvalString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return try {
            val parsed = JsonValue.parse(raw)
            (parsed as? JsonString)?.value ?: raw
        } catch (_: Exception) {
            raw
        }
    }

    private fun parseJsonObject(raw: String): JsonObject = try {
        (JsonValue.parse(raw) as? JsonObject) ?: JsonObject(emptyMap())
    } catch (_: Exception) {
        JsonObject(emptyMap())
    }

    private fun syncState() {
        val tabUis = managedTabs.map { tab ->
            AndroidBrowserTabUi(
                id = tab.id,
                url = tab.webView.url ?: tab.url,
                title = tab.webView.title?.trim()?.takeIf { it.isNotEmpty() } ?: tab.title,
                isLoading = tab.isLoading,
                canGoBack = tab.webView.canGoBack(),
                canGoForward = tab.webView.canGoForward(),
                desktopMode = tab.desktopMode,
            )
        }
        val active = tabUis.firstOrNull { it.id == activeTabId } ?: tabUis.firstOrNull()
        val summary = active?.let { t ->
            if (t.url.isBlank() || t.url == "about:blank") {
                null
            } else {
                runCatching { Uri.parse(t.url).host }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: if (tabUis.size > 1) "${tabUis.size}" else null
            }
        }
        _state.update { prev ->
            val updatedHandoff = prev.activeHandoff?.let { h ->
                val t = tabUis.firstOrNull { it.id == h.tabId }
                if (t != null) h.copy(url = t.url, title = t.title) else h
            }
            prev.copy(
                tabs = tabUis,
                activeTabId = activeTabId,
                activeHandoff = updatedHandoff,
            )
        }
        _shellState.update { prev ->
            val updatedHandoff = prev.activeHandoff?.let { h ->
                val t = tabUis.firstOrNull { it.id == h.tabId }
                if (t != null) h.copy(url = t.url, title = t.title) else h
            }
            if (prev.summaryLabel == summary && prev.activeHandoff == updatedHandoff && prev.isPresented == isPresented) {
                prev
            } else {
                prev.copy(
                    isPresented = isPresented,
                    activeHandoff = updatedHandoff,
                    summaryLabel = summary,
                )
            }
        }
    }

    private fun ManagedTab.toSummary(): BrowserTabSummary = BrowserTabSummary(
        tabId = id,
        url = webView.url ?: url,
        title = webView.title?.trim()?.takeIf { it.isNotEmpty() } ?: title,
        active = id == activeTabId,
        loading = isLoading,
        desktopMode = desktopMode,
    )

    companion object {
        private const val PREFS_NAME = "pdsh_browser_prefs"
        private const val DNS_CACHE_TTL_MS = 10_000L
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        @Volatile
        private var instance: AndroidBrowserHost? = null

        fun get(context: Context): AndroidBrowserHost =
            instance ?: synchronized(this) {
                instance ?: AndroidBrowserHost(context).also { instance = it }
            }
    }
}
