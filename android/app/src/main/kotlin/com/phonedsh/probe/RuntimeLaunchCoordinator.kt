// Runtime launch snapshot, hot-reload coordination, and switchable engine wrapper (BUG-AND-712).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.view.View
import com.phonedsh.account.TonoAccountKeySource
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.dsh.host.HostLog
import com.phonedsh.dsh.host.ModelRoute
import com.phonedsh.dsh.host.ModelRouteFact
import com.phonedsh.engine.ChannelStatus
import com.phonedsh.engine.DemoEngine
import com.phonedsh.engine.EngineState
import com.phonedsh.engine.HandshakeSummary
import com.phonedsh.engine.WebViewKernelReport
import com.phonedsh.gateway.CredentialUnavailableException
import com.phonedsh.gateway.GatewayCredentialProvider
import com.phonedsh.gateway.HttpUrlConnectionGatewayTransport
import com.phonedsh.gateway.IndependentSearchWebToolsEgress
import com.phonedsh.gateway.ModelKeySource
import com.phonedsh.gateway.OfficialDeepSeekWebToolsEgress
import com.phonedsh.loopback.LoopbackHttpEgress
import com.phonedsh.loopback.LoopbackModelProxy
import com.phonedsh.platform.EngineHostState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates dynamic [RuntimeLaunchSnapshot] evaluation, [SwitchableDemoEngine]
 * rebuilding, and background-safe / turn-safe hot-reload transitions for
 * [ProbeEngineViewModel].
 */
internal class RuntimeLaunchCoordinator(
    engineScope: CoroutineScope,
    private val reloadScope: () -> CoroutineScope,
    initialSnapshot: RuntimeLaunchSnapshot,
    private val evaluateSnapshot: (ProbeLaunchConfig) -> RuntimeLaunchSnapshot,
    private val refreshLaunchConfig: () -> ProbeLaunchConfig = { ProbeLaunchConfig.refresh() },
    buildEngine: (RuntimeLaunchSnapshot) -> DemoEngine,
    private val log: HostLog,
    private val stopTimeoutMillis: Long = HOT_RELOAD_STOP_TIMEOUT_MILLIS,
    private val hostReadyTimeoutMillis: Long = ProbeEngineViewModel.HOST_READY_TIMEOUT_MILLIS,
    private val engineReadyTimeoutMillis: Long = ProbeEngineViewModel.ENGINE_READY_TIMEOUT_MILLIS,
) {
    private val _runtimeSnapshot = MutableStateFlow(initialSnapshot)
    val runtimeSnapshot: StateFlow<RuntimeLaunchSnapshot> = _runtimeSnapshot.asStateFlow()

    /** The snapshot currently loaded into the active [DemoEngine] instance. */
    private val _appliedRuntimeSnapshot = MutableStateFlow(initialSnapshot)
    val appliedRuntimeSnapshot: StateFlow<RuntimeLaunchSnapshot> = _appliedRuntimeSnapshot.asStateFlow()

    /** True when a config change landed during an active turn and will apply once idle. */
    private val _pendingConfigRestart = MutableStateFlow(false)
    val pendingConfigRestart: StateFlow<Boolean> = _pendingConfigRestart.asStateFlow()

    private val reloadMutex = Mutex()

    val engine: SwitchableDemoEngine = SwitchableDemoEngine(
        scope = engineScope,
        initial = buildEngine(initialSnapshot),
        rebuildEngine = {
            val latest = _runtimeSnapshot.value
            _appliedRuntimeSnapshot.value = latest
            _pendingConfigRestart.value = false
            buildEngine(latest)
        },
    )

    interface HostHooks {
        fun isAnyTurnBusy(): Boolean
        fun canStartAfterSwap(): Boolean
        fun isUserStoppedEngine(): Boolean
        fun stopHost()
        fun startHost()
        suspend fun awaitHostReady()
        fun resetHostFailure()
        suspend fun awaitHostRunning()
        fun cancelChatPreparation()
        fun clearChatError()
        fun onWorkerReloaded()
        fun onDeferredToForeground()
        fun onStartAfterSwapMarked()
        fun prepareChatSession()
    }

    /**
     * Re-evaluates the dynamic [RuntimeLaunchSnapshot] from disk/account stores and hot-reloads
     * the Worker when the effective model/search configuration changed (BUG-AND-712).
     *
     * When a turn is in flight, marks [pendingConfigRestart] and restarts smoothly once idle.
     */
    fun reloadRuntimeConfig(hooks: HostHooks, forceReload: Boolean = false) {
        val refreshed = refreshLaunchConfig()
        val next = evaluateSnapshot(refreshed)
        _runtimeSnapshot.value = next
        val changed = forceReload || next.workerFingerprint != _appliedRuntimeSnapshot.value.workerFingerprint
        if (!changed) return
        if (next.modelRoute.routable) {
            hooks.clearChatError()
        }
        val currentEngineState = engine.state.value
        if (currentEngineState is EngineHostState.Stopped || currentEngineState is EngineHostState.Failed) {
            engine.markRebuildPending()
            if (engine.swapWhenStopped()) {
                _appliedRuntimeSnapshot.value = next
                _pendingConfigRestart.value = false
                log.info("runtime config updated while stopped: ${modelRouteLine(next.modelRoute)}")
            }
            return
        }
        if (hooks.isAnyTurnBusy()) {
            _pendingConfigRestart.value = true
            log.info("runtime config changed mid-turn; deferring worker reload until idle")
            return
        }
        launchHotReload(hooks = hooks, forceReload = forceReload)
    }

    fun triggerPendingConfigReloadIfIdle(hooks: HostHooks) {
        if (!_pendingConfigRestart.value) return
        if (hooks.isAnyTurnBusy()) return
        launchHotReload(hooks = hooks, forceReload = true)
    }

    private fun launchHotReload(hooks: HostHooks, forceReload: Boolean) {
        reloadScope().launch {
            reloadMutex.withLock {
                if (hooks.isAnyTurnBusy()) {
                    _pendingConfigRestart.value = true
                    return@withLock
                }
                val target = _runtimeSnapshot.value
                if (!forceReload &&
                    !_pendingConfigRestart.value &&
                    target.workerFingerprint == _appliedRuntimeSnapshot.value.workerFingerprint
                ) {
                    return@withLock
                }
                hooks.cancelChatPreparation()
                log.info("hot-reloading runtime config: ${modelRouteLine(target.modelRoute)}")
                try {
                    val swapped = executeHotReloadTransition(
                        stopHost = { hooks.stopHost() },
                        engine = engine,
                        stopTimeoutMillis = stopTimeoutMillis,
                        canStartAfterSwap = { hooks.canStartAfterSwap() },
                        onPendingRestart = { _pendingConfigRestart.value = true },
                        onSwapCommitted = {
                            _appliedRuntimeSnapshot.value = _runtimeSnapshot.value
                            _pendingConfigRestart.value = false
                        },
                        onDeferredToForeground = {
                            if (!hooks.isUserStoppedEngine()) {
                                hooks.onDeferredToForeground()
                            }
                        },
                        onStartAfterSwap = {
                            if (hooks.canStartAfterSwap()) {
                                hooks.onStartAfterSwapMarked()
                                hooks.startHost()
                                withTimeout(hostReadyTimeoutMillis) { hooks.awaitHostReady() }
                                hooks.resetHostFailure()
                                withTimeout(engineReadyTimeoutMillis) {
                                    hooks.awaitHostRunning()
                                    engine.state.first { it is EngineHostState.Running }
                                }
                                hooks.clearChatError()
                                hooks.onWorkerReloaded()
                                hooks.prepareChatSession()
                            }
                        },
                    )
                    if (!swapped) {
                        log.warn("runtime hot-reload deferred: engine did not stop or swap; keeping pending restart")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    log.warn("runtime hot-reload failed: ${failure.javaClass.simpleName}")
                }
            }
        }
    }

    fun restartEngine(
        hooks: HostHooks,
        onBeforeStart: () -> Unit,
        onFailure: (Exception) -> Unit,
    ) {
        val refreshed = evaluateSnapshot(refreshLaunchConfig())
        _runtimeSnapshot.value = refreshed
        reloadScope().launch {
            reloadMutex.withLock {
                try {
                    hooks.stopHost()
                    withTimeoutOrNull(stopTimeoutMillis) {
                        engine.state.first { it is EngineHostState.Stopped || it is EngineHostState.Failed }
                    }
                    val latest = _runtimeSnapshot.value
                    engine.markRebuildPending()
                    if (engine.swapWhenStopped()) {
                        _appliedRuntimeSnapshot.value = latest
                        _pendingConfigRestart.value = false
                    }
                    onBeforeStart()
                    hooks.startHost()
                    withTimeout(hostReadyTimeoutMillis) { hooks.awaitHostReady() }
                    hooks.resetHostFailure()
                    withTimeout(engineReadyTimeoutMillis) {
                        hooks.awaitHostRunning()
                        engine.state.first { it is EngineHostState.Running }
                    }
                    hooks.clearChatError()
                    hooks.prepareChatSession()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    onFailure(failure)
                }
            }
        }
    }

    companion object {
        internal const val HOT_RELOAD_STOP_TIMEOUT_MILLIS: Long = 10_000L

        /**
         * The one line that records this launch's model route.
         *
         * Its counterpart is the Worker's refusal (`plugins/worker-entry/src/model-route.ts`):
         * the host publishes `PDSH_MODEL_ROUTE`, the Worker refuses on `none`, and
         * this line is what makes the two halves verifiable in one logcat capture.
         */
        internal fun modelRouteLine(routeFact: ModelRouteFact): String = buildString {
            append("model route: ").append(routeFact.route.wire)
            append(" (Worker env ").append(ModelRouteFact.ENV).append('=')
            append(routeFact.route.wire)
            routeFact.missing?.let {
                append(", ").append(ModelRouteFact.MISSING_ENV).append('=').append(it.wire)
            }
            append("); ")
            when (routeFact.route) {
                ModelRoute.HOST_EDGE -> append("model requests are answered by the host edge")
                ModelRoute.DIRECT -> append("the Worker talks to the launch's base URL directly")
                ModelRoute.NONE -> append(routeFact.missing!!.sentence)
                    .append(": the Worker refuses model requests locally instead of ")
                    .append("falling back to the public DeepSeek API")
            }
        }
    }
}

/**
 * Dynamic, re-evaluable runtime configuration snapshot (BUG-AND-712).
 *
 * Captures every launch-derived dependency that the Worker, model proxy, and
 * WebSearch egress consume, plus a non-secret [workerFingerprint] so hot-reload
 * triggers whenever model/key/search/account configuration changes.
 */
internal data class RuntimeLaunchSnapshot(
    val launchConfig: ProbeLaunchConfig,
    val modelCredential: GatewayCredentialProvider?,
    val modelProxy: LoopbackModelProxy?,
    val webSearchPlan: WebSearchLaunchPlan,
    val webSearchEgress: LoopbackHttpEgress?,
    val modelRoute: ModelRouteFact,
    val workerPageParams: Map<String, String>,
    val workerFingerprint: String,
    val directModelOrigin: String? = null,
)

/**
 * Pure builder for [RuntimeLaunchSnapshot], shared between [ProbeEngineViewModel]
 * and JVM unit tests.
 */
internal fun buildRuntimeLaunchSnapshot(
    config: ProbeLaunchConfig,
    singleFileLimitBytes: Long? = null,
    ordinaryHttpEgress: LoopbackHttpEgress? = null,
    credentialProvider: GatewayCredentialProvider? = config.modelCredentialProvider(),
    webSearchSettingsStore: WebSearchSettingsStore? = WebSearchSettingsStore.active(),
    accountCovers: (String) -> Boolean = { base ->
        TonoAccountKeySource.usesAccount(base, TonoAccountHost.activeSession())
    },
    modelKeyState: (String) -> ApiKeyState = { account -> ApiKeyStore.activeState(account) },
    onDirectLaunch: () -> Unit = {},
): RuntimeLaunchSnapshot {
    val base = config.deepseekBaseUrl
    val directModelOrigin: String? = if (!config.modelProxy) {
        com.phonedsh.loopback.normalizeDirectModelOrigin(base)
    } else {
        null
    }
    val proxy: LoopbackModelProxy? = if (base == null || credentialProvider == null || !config.modelProxy) {
        if (!config.modelProxy) onDirectLaunch()
        null
    } else {
        LoopbackModelProxy(baseUrl = base, credentialProvider = credentialProvider)
    }
    val searchPlan: WebSearchLaunchPlan = WebSearchLaunchPlan.resolve(
        settings = webSearchSettingsStore?.read() ?: WebSearchSettingsRead.Absent,
        independentKey = { webSearchSettingsStore?.keyState() ?: ApiKeyState.Absent },
        accountCovers = accountCovers,
        proxyRequested = config.modelProxy,
        official = {
            OfficialWebSearchLaunch.resolve(
                baseUrl = config.deepseekBaseUrl,
                proxyRequested = proxy != null,
                credentialAccount = config.credentialAccount,
                keyState = config.credentialAccount?.let(modelKeyState),
            )
        },
    )
    val searchEgress: LoopbackHttpEgress? = when (searchPlan) {
        is WebSearchLaunchPlan.Official -> ordinaryHttpEgress?.let { fallback ->
            OfficialDeepSeekWebToolsEgress(
                keys = ModelKeySource {
                    val store = ApiKeyStore.active() ?: throw CredentialUnavailableException()
                    store.readKey(searchPlan.launch.credentialAccount)
                },
                transport = HttpUrlConnectionGatewayTransport(),
                fallback = fallback,
            )
        }
        is WebSearchLaunchPlan.Independent -> ordinaryHttpEgress?.let { fallback ->
            IndependentSearchWebToolsEgress(
                base = searchPlan.base,
                keys = ModelKeySource {
                    val store = WebSearchSettingsStore.active() ?: throw CredentialUnavailableException()
                    store.readKey()
                }.let { stored ->
                    TonoAccountHost.activeSession()?.let { TonoAccountKeySource.overlay(searchPlan.base, it, stored) }
                        ?: stored
                },
                transport = HttpUrlConnectionGatewayTransport(),
                fallback = fallback,
            )
        }
        is WebSearchLaunchPlan.Off -> null
    }
    val route = ModelRouteFact.forLaunch(
        baseUrl = config.deepseekBaseUrl,
        proxyRequested = config.modelProxy,
        credentialAvailable = credentialProvider != null,
    )
    val hostEnv = config.workerEnvironment(
        modelProxyMounted = proxy != null,
        singleFileLimitBytes = singleFileLimitBytes,
    )
    val envMembers = linkedMapOf<String, JsonValue>()
    if (hostEnv != null) {
        val parsed = JsonValue.parse(hostEnv) as? JsonObject
        if (parsed != null) envMembers.putAll(parsed.members)
    }
    for ((name, value) in route.workerEnvironment()) envMembers[name] = JsonString(value)
    for ((name, value) in searchPlan.environment) envMembers[name] = JsonString(value)
    val envJson = JsonObject(envMembers).toJsonString()
    val keyFact = config.keyFact()
    val fingerprint = listOf(
        envJson,
        config.deepseekBaseUrl.orEmpty(),
        config.credentialAccount.orEmpty(),
        config.providerProfileId.orEmpty(),
        config.modelProxy.toString(),
        directModelOrigin.orEmpty(),
        (proxy != null).toString(),
        searchPlan.toString(),
        keyFact.status.name,
        keyFact.suffix.orEmpty(),
    ).joinToString("\u001f")
    return RuntimeLaunchSnapshot(
        launchConfig = config,
        modelCredential = credentialProvider,
        modelProxy = proxy,
        webSearchPlan = searchPlan,
        webSearchEgress = searchEgress,
        modelRoute = route,
        workerPageParams = mapOf("env" to envJson),
        workerFingerprint = fingerprint,
        directModelOrigin = directModelOrigin,
    )
}

/**
 * Delegating [DemoEngine] wrapper that allows rebuilding the underlying engine with
 * a fresh [RuntimeLaunchSnapshot] while preserving one stable set of [StateFlow]s
 * for [DefaultPhoneDshHost] and the UI, and strictly enforcing the single-WebView
 * invariant (swaps happen only while the previous engine is Stopped or Failed).
 */
internal class SwitchableDemoEngine(
    private val scope: CoroutineScope,
    initial: DemoEngine,
    private val rebuildEngine: () -> DemoEngine,
) : DemoEngine {
    private val lock = Any()
    @Volatile
    private var delegate: DemoEngine = initial
    private var rebuildPending: Boolean = false
    private val collectorJobs = ArrayList<Job>()

    private val _state = MutableStateFlow<EngineState>(initial.state.value)
    private val _channel = MutableStateFlow(initial.channel.value)
    private val _handshake = MutableStateFlow<HandshakeSummary?>(initial.handshake.value)

    override val state: StateFlow<EngineState> = _state.asStateFlow()
    override val channel: StateFlow<ChannelStatus> = _channel.asStateFlow()
    override val handshake: StateFlow<HandshakeSummary?> = _handshake.asStateFlow()

    init {
        synchronized(lock) { attachLocked(initial) }
    }

    override fun view(): View? = delegate.view()

    override fun kernelReport(): WebViewKernelReport? = delegate.kernelReport()

    override fun start() {
        val target = synchronized(lock) {
            if (rebuildPending && isStoppedState(delegate.state.value)) {
                rebuildPending = false
                val next = rebuildEngine()
                attachLocked(next)
                next
            } else {
                delegate
            }
        }
        target.start()
    }

    override fun stop() {
        delegate.stop()
    }

    fun markRebuildPending() {
        synchronized(lock) { rebuildPending = true }
    }

    /**
     * Swaps to a freshly rebuilt [DemoEngine] only when the current delegate is
     * already [EngineHostState.Stopped] or [EngineHostState.Failed].
     */
    fun swapWhenStopped(): Boolean = synchronized(lock) {
        if (!isStoppedState(delegate.state.value)) return@synchronized false
        rebuildPending = false
        val next = rebuildEngine()
        attachLocked(next)
        true
    }

    private fun isStoppedState(state: EngineState): Boolean =
        state is EngineHostState.Stopped || state is EngineHostState.Failed

    private fun attachLocked(next: DemoEngine) {
        collectorJobs.forEach { it.cancel() }
        collectorJobs.clear()
        delegate = next
        _state.value = next.state.value
        _channel.value = next.channel.value
        _handshake.value = next.handshake.value
        collectorJobs.add(scope.launch(start = CoroutineStart.UNDISPATCHED) { next.state.collect { _state.value = it } })
        collectorJobs.add(scope.launch(start = CoroutineStart.UNDISPATCHED) { next.channel.collect { _channel.value = it } })
        collectorJobs.add(scope.launch(start = CoroutineStart.UNDISPATCHED) { next.handshake.collect { _handshake.value = it } })
    }
}

/**
 * Performs the stop -> wait -> swap -> restart transition for a runtime hot-reload.
 *
 * When waiting for the engine to stop times out OR [SwitchableDemoEngine.swapWhenStopped]
 * returns `false`, this helper invokes [onPendingRestart] and returns `false` WITHOUT
 * invoking [onSwapCommitted] or [onStartAfterSwap].
 */
internal suspend fun executeHotReloadTransition(
    stopHost: () -> Unit,
    engine: SwitchableDemoEngine,
    stopTimeoutMillis: Long,
    canStartAfterSwap: () -> Boolean = { true },
    onPendingRestart: () -> Unit,
    onSwapCommitted: () -> Unit,
    onDeferredToForeground: () -> Unit = {},
    onStartAfterSwap: suspend () -> Unit,
): Boolean {
    stopHost()
    val stopped = withTimeoutOrNull(stopTimeoutMillis) {
        engine.state.first { it is EngineHostState.Stopped || it is EngineHostState.Failed }
    }
    if (stopped == null) {
        onPendingRestart()
        return false
    }
    engine.markRebuildPending()
    if (!engine.swapWhenStopped()) {
        onPendingRestart()
        return false
    }
    onSwapCommitted()
    if (canStartAfterSwap()) {
        onStartAfterSwap()
    } else {
        onDeferredToForeground()
    }
    return true
}
