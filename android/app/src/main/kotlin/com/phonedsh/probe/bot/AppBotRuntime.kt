// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.authz.BotApprovalCoordinator
import com.phonedsh.bot.authz.BotApprovalDecision
import com.phonedsh.bot.authz.BotApprovalResolution
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.authz.BotGrantStore
import com.phonedsh.bot.gateway.BotAttributionRegistry
import com.phonedsh.bot.gateway.BotIdentityRegistrationService
import com.phonedsh.bot.gateway.BotIdentityRegistrationRequest
import com.phonedsh.bot.session.BotSessionTokenRegistry
import com.phonedsh.bot.mcp.BotAttributionPort
import com.phonedsh.bot.mcp.BotMCPHandler
import com.phonedsh.bot.mcp.BotNativeMCPForwarder
import com.phonedsh.bot.mcp.BotMCPToolRuntime
import com.phonedsh.bot.mcp.BotToolCatalog
import com.phonedsh.bot.mcp.BotVolatileContextProducer
import com.phonedsh.bot.mcp.BotDomainVolatileContextProvider
import com.phonedsh.bot.mcp.BotResolvedToolCall as McpResolvedToolCall
import com.phonedsh.bot.memory.BotMemory
import com.phonedsh.bot.memory.BotSqlMemoryDocumentStore
import com.phonedsh.bot.proactive.ProactiveSettings
import com.phonedsh.bot.proactive.ProactiveSettingsPersistence
import com.phonedsh.bot.proactive.ProactiveSettingsStore
import com.phonedsh.bot.routines.BotRoutineStore
import com.phonedsh.bot.routines.RoutineMachine
import com.phonedsh.bot.routines.RoutineQuietSettings
import com.phonedsh.bot.routines.RoutineResultSink
import com.phonedsh.bot.routines.RoutineScheduler
import com.phonedsh.bot.routines.RoutineAutomation
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.session.BotSessionRuntime
import com.phonedsh.bot.session.BotSessionTransport
import com.phonedsh.bot.authz.BotApprovalDurableStatus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.bot.wake.BotWakeInboxStore
import com.phonedsh.bot.wake.WakeInbox
import com.phonedsh.engine.WorkerEnvironment
import com.phonedsh.loopback.BotMcpEndpoint
import com.phonedsh.loopback.BotMcpEnsureResult
import com.phonedsh.loopback.BotMcpListener
import com.phonedsh.loopback.BotMcpRequest
import com.phonedsh.loopback.BotMcpRequestHandler
import com.phonedsh.loopback.BotMcpResponse
import com.phonedsh.loopback.BotMcpStartResult
import com.phonedsh.loopback.NativeMcpRequest
import com.phonedsh.loopback.NativeMcpServing
import com.phonedsh.probe.bot.store.AndroidBotSqlDriver
import com.phonedsh.bot.wake.ConnectorUpdateOutbox
import com.phonedsh.bot.wake.DeviceTaskResultOutbox
import com.phonedsh.probe.HostWakeScheduler
import com.phonedsh.probe.WakeDemand
import com.phonedsh.probe.WakeDemandKey
import com.phonedsh.probe.WakeDemandKind
import com.phonedsh.probe.WakeDemandSource
import com.phonedsh.probe.connectors.GmailWakeScan
import com.phonedsh.ui.bot.driver.BotChatDriver
import com.phonedsh.ui.bot.state.BotDrawerIntent
import java.io.File
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** The small lifecycle seam the runtime test replaces with a fake server. */
interface AppBotMcpServer {
    val url: String?
    val endpoint: BotMcpEndpoint? get() = null
    fun start()
    fun ensureListening(): BotMcpEndpoint? = endpoint
    fun stop()
}

/** The routine scheduler's foreground lifecycle, kept replaceable for tests. */
interface AppBotRoutineService {
    fun presence(botID: String, foreground: Boolean): com.phonedsh.bot.routines.RoutinePresence? = null
    fun start()
    fun stop()

    /** A routine session turn is live; the Worker must not be restarted under it. */
    fun isTurnBusy(): Boolean = false

    suspend fun recoverHeldWake() {}
    fun catchUpRoutines() {}
    suspend fun scanConnectors() {}
    fun reconcileApprovals() {}
    fun hasAnyBusyTurn(): Boolean = false
    fun close() {}
}

private class SchedulerRoutineService(
    private val scheduler: RoutineScheduler,
    private val runner: AppBotRoutineRunner,
    private val approvals: BotApprovalCoordinator,
    private val replay: suspend () -> Unit,
    private val scan: suspend () -> Unit,
    private val refreshApprovals: () -> Unit,
) : AppBotRoutineService {
    private val approvalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        approvals.setResolutionHandler { notice ->
            if (notice.principal.botId == scheduler.botId && notice.principal.kind == BotSessionKind.ROUTINE) {
                // The approval coordinator publishes while it holds its lock.
                approvalScope.launch {
                    scheduler.approvalResolved(notice.approvalID, notice.principal.sessionId,
                        notice.allowed, notice.expired, notice.cancelled)
                }
            }
        }
    }

    override fun presence(botID: String, foreground: Boolean) =
        if (botID == scheduler.botId) scheduler.presenceSnapshot(foreground, keepingAlive = false) else null

    override fun start() = scheduler.start()
    override fun stop() = scheduler.stop()
    override fun isTurnBusy(): Boolean = runner.isTurnBusy()
    override suspend fun recoverHeldWake() = replay()
    override fun catchUpRoutines() { scheduler.tick() }
    override suspend fun scanConnectors() = scan()

    override fun reconcileApprovals() {
        approvals.restoreDurable()
        for (waiting in scheduler.waitingApprovalEntries()) {
            when (val status = approvals.durableStatus(waiting.approvalId)) {
                BotApprovalDurableStatus.ALLOWED -> scheduler.approvalResolved(
                    waiting.approvalId, waiting.sessionId, allowed = true)
                BotApprovalDurableStatus.DENIED, BotApprovalDurableStatus.EXPIRED,
                BotApprovalDurableStatus.CANCELLED -> {
                    scheduler.approvalResolved(waiting.approvalId, waiting.sessionId, allowed = false,
                        expired = status == BotApprovalDurableStatus.EXPIRED,
                        cancelled = status == BotApprovalDurableStatus.CANCELLED)
                }
                else -> Unit
            }
        }
        refreshApprovals()
    }

    override fun hasAnyBusyTurn(): Boolean = runner.hasAnyBusyTurn()

    override fun close() {
        approvals.setResolutionHandler(null)
        approvalScope.cancel()
        runner.close()
    }
}

/** Production Bot MCP listener, with failures logged and never thrown at the UI. */
class ListenerAppBotMcpServer(
    private val listener: BotMcpListener,
    private val logger: (String) -> Unit = { Log.i(TAG, it) },
) : AppBotMcpServer {
    @Volatile
    private var started = false

    override val endpoint: BotMcpEndpoint? get() = listener.endpoint()
    override val url: String? get() = endpoint?.mcpUrl()

    override fun start() {
        if (started) return
        when (val result = listener.start()) {
            is BotMcpStartResult.Started -> {
                started = true
                logger("bot mcp listening on ${result.endpoint.origin} (token redacted)")
            }
            is BotMcpStartResult.Failed -> {
                logger(
                    "bot mcp listener did not start on ${result.attemptedPorts}: " +
                        (result.cause.message ?: result.cause.javaClass.simpleName),
                )
            }
        }
    }

    override fun ensureListening(): BotMcpEndpoint? {
        if (!started) {
            start()
            return endpoint
        }
        return when (val result = listener.ensureListening()) {
            is BotMcpEnsureResult.Unchanged -> result.endpoint
            is BotMcpEnsureResult.Recovered -> {
                logger(
                    "bot mcp listener recovered from ${result.previous.origin} to ${result.endpoint.origin} (token redacted)",
                )
                result.endpoint
            }
            is BotMcpEnsureResult.Failed -> {
                started = false
                logger(
                    "bot mcp listener recovery failed: " +
                        (result.cause.message ?: result.cause.javaClass.simpleName),
                )
                null
            }
        }
    }

    override fun stop() {
        if (!started) return
        started = false
        listener.stop()
    }

    companion object {
        const val TAG: String = "AppBotRuntime"
    }
}

/** Android SharedPreferences implementation of P18's six-member settings blob. */
class SharedPreferencesProactiveSettingsStore(
    private val preferences: SharedPreferences,
    storageKey: String = "phone-dsh.bot.proactive-settings.v1",
) : ProactiveSettingsStore {
    override val key: String = storageKey

    override fun load(): ProactiveSettings {
        val raw = preferences.getString(key, null)
        val decoded = if (raw == null) null else runCatching { JsonValue.parse(raw) }.getOrNull()
        return ProactiveSettingsPersistence.decodeOrProductionDefault(decoded)
    }

    override fun save(settings: ProactiveSettings) {
        check(preferences.edit().putString(key, ProactiveSettingsPersistence.encode(settings).toJsonString()).commit()) {
            "无法保存打扰设置"
        }
    }
}

/**
 * The App composition root for the Bot runtime: one P25 store, one memory
 * facade, one routine machine/scheduler, one token/grant/approval/attribution
 * stack and one MCP listener.
 *
 * Startup is best-effort by design. A store or listener failure is logged and
 * leaves the UI on the driver's durable rows; it never crashes the App. [start]
 * and [stop] are idempotent and follow the Activity's foreground/background.
 */
class AppBotRuntime internal constructor(
    val store: BotDomainStore,
    val driver: BotChatDriver,
    val roster: List<com.phonedsh.ui.bot.state.BotRosterEntry>,
    private val initialPlatform: BotPlatformConfig,
    val proactiveSettings: ProactiveSettingsStore,
    private val mcpServer: AppBotMcpServer,
    private val routines: AppBotRoutineService,
    private val logger: (String) -> Unit,
    private val rosterController: AppBotRosterController? = null,
    internal val info: AppBotInfo? = null,
    internal val egress: AppBotWriteApproval? = null,
    private val deviceDiscoveryHost: com.phonedsh.bot.devicebot.BotDeviceDiscoveryHost? = null,
    private val storeLock: Any = Any(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onDomainChanged: (String) -> Unit = {},
    internal val deviceBotRegistry: com.phonedsh.probe.blelink.AndroidDeviceBotRegistry? = null,
    internal val metalioController: com.phonedsh.probe.metalio.MetalioTransferController? = null,
    private val onboardingScope: CoroutineScope? = null,
    private val routineAvailable: () -> Boolean = { false },
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val routinesRunning = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    val platformConfig: BotPlatformConfig get() = platformState?.value ?: initialPlatform
    val platformState: StateFlow<BotPlatformConfig>? get() = rosterController?.state

    internal suspend fun recoverHeldWake() = routines.recoverHeldWake()

    internal fun presence(botID: String, foreground: Boolean) = routines.presence(botID, foreground)

    internal fun updateAppearance(botID: String, intent: com.phonedsh.ui.bot.state.BotAppearanceIntent) {
        rosterController?.updateAppearance(botID, intent)
    }

    internal fun catchUpRoutines() = routines.catchUpRoutines()

    internal suspend fun scanConnectors() = routines.scanConnectors()

    internal fun reconcileApprovals() = routines.reconcileApprovals()

    /** Clears cached Bot session claims & synced model state after a Worker hot-reload (BUG-AND-721). */
    internal fun onWorkerReloaded() {
        rosterController?.forgetWorkerAfterErasure()
    }

    internal fun hasAnyBusyTurn(): Boolean =
        (rosterController?.hasAnyBusyTurn() == true) || routines.hasAnyBusyTurn()

    /** Wakes any pending first-run onboarding once model credentials and runtime are ready. */
    internal fun wakePendingOnboardings(preferredBotId: String? = null) {
        if (closed.get() || !routineAvailable()) return
        val controller = rosterController ?: return
        val scope = onboardingScope ?: return
        val ids = buildList {
            if (!preferredBotId.isNullOrBlank()) add(preferredBotId)
            val selected = controller.state.value.context.botID
            if (selected.isNotBlank() && selected !in this) add(selected)
            controller.state.value.roster.forEach { entry ->
                if (entry.id !in this) add(entry.id)
            }
        }
        scope.launch {
            for (id in ids) {
                if (!routineAvailable()) break
                runCatching { controller.driverFor(id)?.wakeHeldMessages() }
                    .onFailure { error -> logger("bot onboarding wake failed for $id: ${error.message}") }
            }
        }
    }

    internal suspend fun deliverAdmission(botId: String, text: String, downstreamId: String): Boolean =
        rosterController?.driverFor(botId)?.deliverAdmission(text, downstreamId) == true

    /**
     * Client-local `device_connect` rescan (`spec/bot/v1/cards.md` §10):
     * performs live discovery without invoking the LLM, then appends a durable
     * `device_connect.refresh` event collapsing into the original card via
     * `cardKey` plus an updated companion rollback-safe fallback text row.
     */
    internal suspend fun refreshDeviceConnectCard(
        botId: String,
        cardRowId: String,
        cardKey: String?,
        categories: List<String>,
        query: String?,
    ) {
        val host = deviceDiscoveryHost ?: return
        val allowedCategories = com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest.DEFAULT_CATEGORIES
        val normalizedCategories = categories
            .map { it.trim().lowercase() }
            .filter { it in allowedCategories }
            .distinct()
            .ifEmpty { allowedCategories }
        val request = com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest(
            categories = normalizedCategories,
            query = query?.trim()?.takeIf { it.isNotEmpty() },
            timeoutMs = com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest.DEFAULT_TIMEOUT_MS,
        )
        val snapshot = host.discover(request)
        val effectiveKey = cardKey?.trim()?.takeIf { it.isNotEmpty() } ?: cardRowId
        val card = com.phonedsh.bot.devicebot.BotDeviceConnectCardBuilder.buildCard(
            request = request,
            snapshot = snapshot,
            cardKey = effectiveKey,
        )
        val eventFields = LinkedHashMap(card.members)
        eventFields["card"] = card
        eventFields["id"] = JsonString(cardRowId)
        eventFields["cardKey"] = JsonString(effectiveKey)
        eventFields["tool"] = JsonString(com.phonedsh.bot.devicebot.BotDeviceDiscoveryToolNames.DISCOVER_DEVICES)
        val now = clock()
        val principal = com.phonedsh.bot.store.BotPrincipal(
            botId = botId,
            sessionId = null,
            kind = "chat",
            capabilities = emptyList(),
        )
        val refreshId = "device-connect-refresh-${java.util.UUID.randomUUID().toString().lowercase()}"
        val refreshEvent = com.phonedsh.bot.store.BotEvent(
            schemaVersion = com.phonedsh.bot.store.BotEventCodec.CURRENT_SCHEMA_VERSION,
            type = "device_connect.refresh",
            eventId = refreshId,
            commitSeq = null,
            time = now,
            origin = com.phonedsh.bot.store.BotEventOrigin.Local("card-bridge"),
            traceId = "trace:$cardRowId",
            principal = principal,
            causationId = null,
            correlationId = cardRowId,
            ignorable = true,
            data = JsonObject(eventFields),
        )
        val fallbackText = (card.members["fallbackText"] as? JsonString)?.value?.trim().orEmpty()
        synchronized(storeLock) {
            store.append(refreshEvent)
            if (fallbackText.isNotEmpty()) {
                store.append(
                    com.phonedsh.bot.store.BotEvent(
                        schemaVersion = com.phonedsh.bot.store.BotEventCodec.CURRENT_SCHEMA_VERSION,
                        type = "ui.send_to_user",
                        eventId = "device-connect-fallback-${java.util.UUID.randomUUID().toString().lowercase()}",
                        commitSeq = null,
                        time = now,
                        origin = com.phonedsh.bot.store.BotEventOrigin.Local("card-bridge"),
                        traceId = "trace:$cardRowId",
                        principal = principal,
                        causationId = refreshId,
                        correlationId = cardRowId,
                        data = BotJson.objectOf(
                            "id" to JsonString("fallback-$cardRowId"),
                            "type" to JsonString("text"),
                            "role" to JsonString("assistant"),
                            "text" to JsonString(fallbackText),
                            "content" to JsonString(fallbackText),
                            "fallbackForCardID" to JsonString(cardRowId),
                        ),
                    ),
                )
            }
        }
        onDomainChanged(botId)
    }

    fun handleDrawer(intent: BotDrawerIntent) {
        rosterController?.apply(intent)
    }

    /** Idempotently creates or reuses a dedicated Android TV Device Bot (`adb:tv:<id>`) and selects it. */
    fun ensureAndSelectAndroidTvBot(deviceId: String? = null, label: String? = null): String? =
        rosterController?.ensureAndroidTvBot(deviceId, label)

    fun hasAndroidTvBots(): Boolean =
        rosterController?.hasAndroidTvBots() == true

    internal fun isAndroidTvBot(botId: String): Boolean =
        (deviceBotRegistry?.isAndroidTvBot(botId) == true) ||
            (rosterController?.isAndroidTvBot(botId) == true)

    val mcpUrl: String? get() = mcpServer.url
    val mcpEndpoint: BotMcpEndpoint? get() = mcpServer.endpoint

    /**
     * Any Bot session turn is live: a chat turn of any Bot in the roster, or a
     * routine/held-wake turn on the shared transport
     * (`spec/bot/v1/mcp-endpoint.md` §10). The Worker restart that repoints
     * `PDSH_PHONE_MCP_URL` waits for this to clear so it never cuts a turn into
     * `worker_restarted`.
     */
    internal fun isAnyTurnBusy(): Boolean =
        (rosterController?.anyTurnBusy() ?: (driver as? AppBotChatDriver)?.isTurnBusy() ?: false) ||
            routines.isTurnBusy()

    /** Probes the Bot MCP listener and heals/rebinds it when the OS reaped the socket (spec §10). */
    fun ensureMcpListening(): BotMcpEndpoint? {
        if (closed.get()) return null
        return runCatching { mcpServer.ensureListening() }
            .onFailure { logger("bot mcp ensureListening failed: ${it.message}") }
            .getOrNull()
    }

    /** The Worker env keys for this listener; empty until it publishes a URL. */
    fun workerEnvironment(): Map<String, String> {
        if (!running.get()) return emptyMap()
        val url = mcpServer.url ?: return emptyMap()
        return linkedMapOf(
            WorkerEnvironment.PHONE_MCP_URL to url,
            WorkerEnvironment.PHONE_MCP_TOKEN to WorkerEnvironment.BOT_MCP_TOKEN_PLACEHOLDER,
        )
    }

    fun start() {
        if (closed.get()) return
        if (running.compareAndSet(false, true)) {
            runCatching { mcpServer.start() }
                .onFailure { logger("bot mcp start failed: ${it.message}") }
            if (routinesRunning.compareAndSet(false, true)) {
                runCatching { routines.start() }
                    .onFailure { logger("routine scheduler start failed: ${it.message}") }
            }
            return
        }
        if (routinesRunning.compareAndSet(false, true)) {
            runCatching { routines.start() }
                .onFailure { logger("routine scheduler start failed: ${it.message}") }
        }
    }

    /**
     * Pauses background routine scheduling without tearing down the live Bot MCP listener.
     * Used on Activity `onStop` while the WebView Worker is still booting or running so
     * screen sleep / brief app switches never sever the live Worker's `PDSH_PHONE_MCP_URL`.
     */
    fun pauseRoutines() {
        if (routinesRunning.compareAndSet(true, false)) {
            runCatching { routines.stop() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (routinesRunning.compareAndSet(true, false)) {
            runCatching { routines.stop() }
        }
        runCatching { mcpServer.stop() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stop()
        runCatching { onboardingScope?.cancel() }
        runCatching { routines.close() }
        runCatching { mcpServer.stop() }
        if (rosterController != null) runCatching(rosterController::close)
        else runCatching { (driver as? AutoCloseable)?.close() }
        runCatching { store.close() }
    }

    companion object {
        /**
         * Builds the production runtime. [transport] is the same ordered
         * HostChannel adapter the chat lane uses; a null transport still builds
         * the durable/MCP half, and the driver records a notice instead of a
         * turn. Any construction failure returns null (the Bot tab is absent).
         */
        fun create(
            context: Context,
            transport: BotSessionTransport,
            logger: (String) -> Unit = { Log.i(ListenerAppBotMcpServer.TAG, it) },
            clock: () -> Long = { System.currentTimeMillis() },
            nativeMcp: NativeMcpServing? = null,
            nativeAdmission: () -> Boolean = { true },
            routineAvailable: () -> Boolean = { false },
            materializedSessions: Path? = null,
            materializedWorkspace: Path? = null,
            erasureWriter: com.phonedsh.log.ClosedSessionRewrite? = null,
            acquireErasurePark: (() -> AutoCloseable)? = null,
            targetModel: () -> com.phonedsh.bot.session.BotModelSelection? = { null },
            onAllTurnsIdle: () -> Unit = {},
        ): AppBotRuntime? = runCatching {
            build(context, transport, logger, clock, nativeMcp, nativeAdmission, routineAvailable, materializedSessions, materializedWorkspace, erasureWriter, acquireErasurePark, targetModel, onAllTurnsIdle)
        }.onFailure { error ->
            Log.w(
                ListenerAppBotMcpServer.TAG,
                "Bot runtime unavailable: ${error.javaClass.simpleName}: ${error.message}",
            )
        }.getOrNull()

        private fun build(
            context: Context,
            transport: BotSessionTransport,
            logger: (String) -> Unit,
            clock: () -> Long,
            nativeMcp: NativeMcpServing?,
            nativeAdmission: () -> Boolean,
            routineAvailable: () -> Boolean,
            materializedSessions: Path?,
            materializedWorkspace: Path?,
            erasureWriter: com.phonedsh.log.ClosedSessionRewrite?,
            acquireErasurePark: (() -> AutoCloseable)?,
            targetModel: () -> com.phonedsh.bot.session.BotModelSelection?,
            onAllTurnsIdle: () -> Unit,
        ): AppBotRuntime {
            val store = BotDomainStore(AndroidBotSqlDriver.open(context))
            val botId = AppBotRoster.DEFAULT_BOT_ID
            val profileStore = AppBotProfileStore(File(context.filesDir, "PhoneDSHBot"), clock)
            val newlySeededMain = runCatching { profileStore.read().bots.isEmpty() }.getOrDefault(false)
            val newlySeededDeviceHub = runCatching { profileStore.bootstrapDeviceHubPresetIfNeeded() }
                .onFailure { logger("device-hub preset bootstrap failed: ${it.message}") }
                .getOrDefault(false)
            val preferences = context.getSharedPreferences("phone-dsh-bot", Context.MODE_PRIVATE)
            val proactiveSettings = SharedPreferencesProactiveSettingsStore(preferences)
            runCatching { proactiveSettings.load() }
                .onFailure { logger("proactive settings load failed: ${it.message}") }
            val memories = ConcurrentHashMap<String, BotMemory>()
            fun memoryFor(id: String) = memories.computeIfAbsent(id) {
                BotMemory(store = BotSqlMemoryDocumentStore.forDomainStore(store, id, clock), botId = id, now = clock)
            }
            val hostWake = HostWakeScheduler.get(context)
            val routineStore = BotRoutineStore(store, clock) { changedBot, snapshot ->
                val identity = WakeDemandKey(WakeDemandSource.botRoutine, changedBot)
                val due = snapshot.routines.filter { it.enabled }.mapNotNull { it.nextRunAt }.minOrNull()
                if (due == null) hostWake.remove(identity)
                else hostWake.set(WakeDemand(identity, due, WakeDemandKind.recurring, true))
            }
            val inboxes = ConcurrentHashMap<String, WakeInbox>()
            fun inboxFor(id: String): WakeInbox = inboxes.computeIfAbsent(id) {
                WakeInbox(BotWakeInboxStore(store, clock), id)
            }
            val routineMachine = RoutineMachine(routineStore)
            val wakeInbox = inboxFor(botId)

            val memoryLookup = AppBotMemoryLookup(::memoryFor, clock)
            val routineLookup = AppBotRoutineLookup(routineMachine, clock)
            val sessionTokens = BotSessionTokenRegistry(now = clock)
            val tokens = AppBotSessionPrincipals(sessionTokens)
            val storeLock = Any()
            val grantLog = AppBotAuthzEventLog(store, AppBotAuthzEventLog.GRANT_TYPES, clock, storeLock)
            var notifyBotChanged: (String?) -> Unit = {}
            val approvalLog = AppBotAuthzEventLog(store, AppBotAuthzEventLog.APPROVAL_TYPES, clock, storeLock) {
                notifyBotChanged(it)
            }
            val grantStore = BotGrantStore(grantLog, clock)
            runCatching { grantStore.recover() }
                .onFailure { logger("bot grant recovery failed: ${it.message}") }
            val attribution = BotAttributionRegistry(clock)
            val approvals = BotApprovalCoordinator(grantStore, approvalLog, clock)
            val routineRunner = AppBotRoutineRunner(
                BotSessionRuntime(
                    transport,
                    botId = botId,
                    tokens = sessionTokens,
                    targetModel = targetModel,
                    onAllTurnsIdle = onAllTurnsIdle,
                ),
                approvals,
            )
            val scheduler = RoutineScheduler(
                botId = botId,
                machine = routineMachine,
                inbox = wakeInbox,
                sink = object : RoutineResultSink {
                    override fun deliver(automation: RoutineAutomation): Boolean = false
                },
                runner = routineRunner,
                available = { routineAvailable() },
                // Verification is a separate session capability; keep those
                // runs due until Android's verifier flow is available.
                canRunRoutine = { it.completionCriteria.isBlank() },
                settingsProvider = {
                    val settings = proactiveSettings.load().normalized()
                    RoutineQuietSettings(
                        mode = settings.mode.wire,
                        dnd = settings.dnd,
                        quietStart = settings.quietStart,
                        quietEnd = settings.quietEnd,
                        routineQuietWeekends = settings.routineQuietWeekends,
                        timeZone = settings.timeZone,
                    )
                },
                clock = clock,
            )
            val identity = BotIdentityRegistrationService(
                tokens = tokens,
                attributions = attribution,
                approvals = approvals,
                now = clock,
            )
            val tokenPort = AppBotTokenPrincipalPort(tokens)
            // A claimed call leaves the identity registry, so the structural approval
            // port (Metalio install/remove, RequestApproval) resolves it from here.
            val claimedCalls = ConcurrentHashMap<String, com.phonedsh.bot.authz.BotResolvedToolCall>()
            val attributionPort = object : BotAttributionPort {
                override suspend fun claim(
                    runtimeId: String,
                    name: String,
                    arguments: JsonValue,
                ): McpResolvedToolCall? {
                    val nowMs = clock()
                    claimedCalls.entries.removeIf { it.value.attribution.expiresAt <= nowMs }
                    val call = identity.claim(runtimeId, name, arguments) ?: return null
                    claimedCalls[call.attribution.id] = call
                    return McpResolvedToolCall(
                        principal = call.principal.toMcp(),
                        callId = call.callId,
                        attributionId = call.attribution.id,
                    )
                }
            }
            val events = AppBotMCPEventSink(store, clock)
            val userMessages = AppBotUserMessagePort(store, events, clock)
            var rosterRef: AppBotRosterController? = null
            val onboardingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            fun enqueueAndWakeOnboarding(targetBotId: String) {
                onboardingScope.launch {
                    runCatching {
                        inboxFor(targetBotId).enqueue(
                            com.phonedsh.bot.wake.BotOnboarding.item(targetBotId, clock()),
                        )
                    }.onFailure { error ->
                        logger("bot onboarding enqueue failed for $targetBotId: ${error.message}")
                    }
                    if (routineAvailable()) {
                        runCatching {
                            rosterRef?.driverFor(targetBotId)?.wakeHeldMessages()
                        }.onFailure { error ->
                            logger("bot onboarding wake failed for $targetBotId: ${error.message}")
                        }
                    }
                }
            }
            val deviceBotStorage = com.phonedsh.probe.blelink.SharedPreferencesDeviceBotMapStorage(
                context.applicationContext.getSharedPreferences("phone-dsh-device-bots", Context.MODE_PRIVATE),
            )
            val deviceBotStore = com.phonedsh.bot.devicebot.DeviceBotMapStore(deviceBotStorage)
            val deviceBotCreatedMap = ConcurrentHashMap<String, String>()
            val deviceBotRegistry = com.phonedsh.probe.blelink.AndroidDeviceBotRegistry(
                store = deviceBotStore,
                host = object : com.phonedsh.bot.devicebot.DeviceBotHost {
                    override suspend fun roster(): List<com.phonedsh.bot.devicebot.DeviceBotRosterEntry> =
                        rosterRef?.deviceBotRoster().orEmpty()

                    override suspend fun createdBots(): Map<String, String> =
                        deviceBotCreatedMap.toMap()

                    override suspend fun createDeviceBot(
                        name: String,
                        description: String,
                        key: String,
                        creationId: String,
                    ): String {
                        deviceBotCreatedMap[creationId]?.let { return it }
                        val controller = rosterRef ?: error("Bot roster not initialized")
                        val id = controller.createDeviceBot(name = name, description = description)
                        deviceBotCreatedMap[creationId] = id
                        return id
                    }
                },
                nowMillis = clock,
                onDeviceBotCreated = ::enqueueAndWakeOnboarding,
            )
            val tvPersona = com.phonedsh.bot.devicebot.AndroidTvGuide.decorate(
                persona = { id, _, _ ->
                    val profile = profileStore.read().bots.firstOrNull { it.id == id }
                    val name = profile?.name ?: AppBotRoster.DEFAULT_BOT_NAME
                    val desc = profile?.description?.takeIf { it.isNotBlank() }
                    if (id == com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_PRESET_ID) {
                        com.phonedsh.bot.profile.BotProfile.deviceHubStewardPersona(
                            name ?: com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_DEFAULT_NAME,
                        )
                    } else if (desc != null) "你的名字是${name}。$desc"
                    else "你的名字是${name}。用户问起名字时如实回答。"
                },
                isAndroidTvBot = { id -> rosterRef?.isAndroidTvBot(id) == true },
                endpoint = {
                    val facts = com.phonedsh.probe.AndroidAdbHost.get(context).facts.value
                    if (facts.enabled && facts.host.isNotBlank()) "${facts.host}:${facts.port}" else null
                },
            )
            // device-skills.md §4: skills come after the authoring guide, in the same budget.
            val decoratedPersona = com.phonedsh.bot.deviceskills.DeviceSkills.decorate(
                persona = com.phonedsh.bot.metalio.MetalioAuthoringGuide.decorate(
                    persona = tvPersona,
                    isMetalioBot = { id -> deviceBotRegistry.isMetalioBot(id) },
                ),
                kind = { id ->
                    deviceBotRegistry.metalioKey(id)
                        ?.let(com.phonedsh.bot.deviceskills.DeviceSkills::kindForBindingKey)
                },
                deviceSkills = { id ->
                    deviceBotRegistry.metalioKey(id)
                        ?.let { com.phonedsh.bot.deviceskills.DeviceSkillCache.shared.skills(it) }
                        .orEmpty()
                },
            )
            val volatile = BotVolatileContextProducer(
                BotDomainVolatileContextProvider(
                    memory = memoryLookup,
                    routines = routineLookup,
                    persona = decoratedPersona,
                    now = clock,
                ),
            )
            val catalog = loadCatalog(context, logger)
            val resolveClaimedCall: (com.phonedsh.bot.mcp.BotToolCallContext) -> com.phonedsh.bot.authz.BotResolvedToolCall? =
                { callCtx ->
                    callCtx.call.attributionId?.let { claimedCalls[it] }
                        ?: identity.resolve(callCtx.runtimeId, callCtx.sessionId, callCtx.callId)
                }
            val decisionContextService = com.phonedsh.bot.mcp.BotDomainDecisionContextService(
                memoryForBot = ::memoryFor,
                permissionRevision = { botId, _ ->
                    val fingerprint = runCatching {
                        grantStore.list(botId)
                            .map { "${it.id}:${it.scope.wire}:${it.decision.wire}" }
                            .sorted()
                            .joinToString(",")
                    }.getOrDefault("")
                    "rev:" + com.phonedsh.bot.mcp.BotDomainDecisionContextService
                        .sha256Digest(fingerprint)
                        .removePrefix("sha256:")
                        .take(16)
                },
                now = clock,
            )
            val toolRuntime = BotMCPToolRuntime(
                catalogProvider = catalog,
                attribution = attributionPort,
                // The in-app confirmation card for structural approvals (Metalio
                // install/remove, RequestApproval). Without it the runtime falls back to
                // UnavailableBotApprovalPort and every such call fails with 「审批服务尚未接入」.
                approvals = AppBotApprovalPort(approvals, identity, BotMCPProtocolRuntimeId, resolveClaimedCall),
                volatileContext = volatile,
                memory = memoryLookup,
                routines = routineLookup,
                tasks = AppBotTaskPort,
                userMessages = userMessages,
                grants = AppBotGrantPort(grantStore, clock),
                modelImageReader = AppBotModelImageReader(context),
                team = AppBotTeamStub(),
                decisionContext = decisionContextService,
                events = events,
                runtimeId = BotMCPProtocolRuntimeId,
                now = clock,
            )
            val discoveryHost = AndroidDeviceDiscoveryHost(context)
            toolRuntime.setDeviceDiscoveryTools(discoveryHost)
            val metalioController = com.phonedsh.probe.metalio.MetalioTransferController(
                context = context,
                firmwareBuilder = com.phonedsh.probe.metalio.AndroidFirmwareBuilder(context),
            ).also { controller ->
                // metalio-elf-app-v1 §4 (PC-20261214-metalio-release-builds): every build
                // installs the host; a `metalio:`-bound Bot is the only caller that sees it.
                toolRuntime.setMetalioAppTools(
                    com.phonedsh.probe.metalio.MetalioAppWiring.makeHost(
                        deviceBotRegistry = deviceBotRegistry,
                        controller = controller,
                    ),
                )
            }
            val mcpHandler = BotMCPHandler(
                catalog = catalog,
                tools = toolRuntime,
                tokens = tokenPort,
            )
            if (nativeMcp != null) mcpHandler.attachNativeMCP(object : BotNativeMCPForwarder {
                override suspend fun handle(request: JsonValue, headers: Map<String, String>): JsonValue? {
                    val rpc = request as? JsonObject
                    if (rpc?.get("method") == JsonString("tools/call") && !nativeAdmission()) {
                        return BotJson.objectOf(
                            "jsonrpc" to JsonString("2.0"),
                            "id" to (rpc["id"] ?: com.phonedsh.agentcore.JsonNull),
                            "error" to BotJson.objectOf(
                                "code" to com.phonedsh.agentcore.JsonNumber("-32000"),
                                "message" to JsonString("phone tool admission is closed"),
                            ),
                        )
                    }
                    val result = nativeMcp.handle(NativeMcpRequest(
                        "POST", headers, request.toJsonString().toByteArray(Charsets.UTF_8),
                    ))
                    return result.body.takeIf { it.isNotEmpty() }
                        ?.let { JsonValue.parse(it.toString(Charsets.UTF_8)) }
                }
            })
            val httpHandler = AppBotMcpHttpHandler(
                handler = mcpHandler,
                identity = identity,
                approvals = approvals,
                runtimeId = BotMCPProtocolRuntimeId,
            )
            val listener = BotMcpListener(httpHandler)
            val mcpServer = ListenerAppBotMcpServer(listener, logger)
            var notifyMessageActivity: (String, Long) -> Unit = { _, _ -> }
            val metalioSdkMaterializer = com.phonedsh.probe.metalio.MetalioSdkWorkspaceMaterializer(
                transport = transport,
                materializedWorkspace = materializedWorkspace,
                headersProvider = { metalioController.firmwareBuilder.readMetalioSdkHeaders() },
                logger = logger,
            )
            // Turn-reply notifications (PC-20261215-bot-reply-notifications): the
            // production ProactiveEngine with the system-notification deliverer.
            val proactiveLog = AppProactiveEventLog(store, storeLock, clock)
            val proactiveEngine = com.phonedsh.bot.proactive.ProactiveEngine(
                settingsProvider = { proactiveSettings.load() },
                nowProvider = clock,
                deliverer = AndroidProactiveNotificationDelivery(context.applicationContext),
                considerationSink = proactiveLog,
            )
            runCatching { proactiveEngine.restoreAccounting(proactiveLog.restorable()) }
                .onFailure { logger("proactive accounting restore failed: ${it.message}") }
            val replyNotifier = BotReplyNotifier(
                engine = proactiveEngine,
                botName = { id -> runCatching { profileStore.read().bots.firstOrNull { it.id == id }?.name }.getOrNull() },
            )
            val rosterController = AppBotRosterController(
                store = profileStore,
                clock = clock,
                preferences = preferences,
                onBotCreated = ::enqueueAndWakeOnboarding,
            ) { selectedId ->
                AppBotChatDriver(
                    store = store,
                    transport = transport,
                    botId = selectedId,
                    clock = clock,
                    tokens = sessionTokens,
                    storeLock = storeLock,
                    materializedSessions = materializedSessions,
                    heldInbox = inboxFor(selectedId),
                    attachmentContext = context.applicationContext,
                    targetModel = targetModel,
                    onMessageActivity = { timestampMs -> notifyMessageActivity(selectedId, timestampMs) },
                    resolveApproval = { action ->
                        val id = checkNotNull(action.approvalID)
                        val decision = checkNotNull(BotApprovalDecision.fromWire(checkNotNull(action.decision).wire))
                        when (val result = approvals.resolve(id, decision, action.digest.orEmpty())) {
                            BotApprovalResolution.Resolved -> BotActionResult.Accepted(id)
                            is BotApprovalResolution.Stale -> BotActionResult.Rejected(result.reason)
                        }
                    },
                    onTurnBoundary = { id, starting ->
                        if (starting) toolRuntime.beginTurn(id) else toolRuntime.endTurn(id)
                    },
                    onAllTurnsIdle = onAllTurnsIdle,
                    prepareBotWorkspace = { targetBotId, ensureSession ->
                        if (deviceBotRegistry.metalioKey(targetBotId) != null) {
                            metalioSdkMaterializer.ensureMaterialized(targetBotId, ensureSession)
                        }
                    },
                    isWakeAvailable = routineAvailable,
                    onTurnReply = { reply -> replyNotifier.onTurnReply(reply) },
                )
            }
            rosterRef = rosterController
            if (newlySeededMain) {
                enqueueAndWakeOnboarding(botId)
            }
            if (newlySeededDeviceHub) {
                enqueueAndWakeOnboarding(com.phonedsh.bot.profile.BotProfile.DEVICE_HUB_PRESET_ID)
            }
            notifyBotChanged = rosterController::domainChanged
            notifyMessageActivity = rosterController::recordMessageActivity
            val eraser = if (materializedSessions != null && erasureWriter != null && acquireErasurePark != null) {
                BotSessionErasure(materializedSessions, store, rosterController, acquireErasurePark, erasureWriter) { identity.workerRestarted() }
            } else null
            val platform = rosterController.state.value
            val connectorOutboxes = ConcurrentHashMap<String, ConnectorUpdateOutbox>()
            val deviceResults = DeviceTaskResultOutbox(store, clock)
            fun connectorOutbox(id: String) = connectorOutboxes.computeIfAbsent(id) {
                ConnectorUpdateOutbox(store, inboxFor(id))
            }
            return AppBotRuntime(
                store = store,
                driver = platform.driver,
                roster = platform.roster,
                initialPlatform = platform,
                proactiveSettings = proactiveSettings,
                mcpServer = mcpServer,
                routines = SchedulerRoutineService(
                    scheduler, routineRunner, approvals,
                    replay = {
                        for (bot in rosterController.state.value.roster) {
                            val inbox = inboxFor(bot.id)
                            inbox.recover(excludingStagedPrefix = "held:")
                            connectorOutbox(bot.id).redeliver()
                            deviceResults.redeliver(bot.id, inbox)
                            if (routineAvailable() && inbox.items().isNotEmpty()) {
                                rosterController.driverFor(bot.id)?.wakeHeldMessages()
                            }
                        }
                    },
                    scan = {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            rosterController.mainBotId()?.let { id ->
                                GmailWakeScan(context, connectorOutbox(id)).run()
                            }
                        }
                    },
                    refreshApprovals = { rosterController.domainChanged(botId) },
                ),
                logger = logger,
                rosterController = rosterController,
                // PC-20261204: keep attribution and Task `task.network-write` checks
                // while allowing attributed product writes without approval cards.
                egress = AppBotWriteApproval(identity, tokens, approvals, clock, requireApprovalCard = false),
                info = AppBotInfo(store, preferences, proactiveSettings, grantStore, approvalLog, routineMachine, scheduler, rosterController, clock, eraser),
                deviceDiscoveryHost = discoveryHost,
                storeLock = storeLock,
                clock = clock,
                onDomainChanged = { changedBotId -> rosterController.domainChanged(changedBotId) },
                deviceBotRegistry = deviceBotRegistry,
                metalioController = metalioController,
                onboardingScope = onboardingScope,
                routineAvailable = routineAvailable,
            )
        }

        private const val BotMCPProtocolRuntimeId: String = "phone-worker"

        private fun loadCatalog(context: Context, logger: (String) -> Unit): BotToolCatalog = try {
            val upstream = readAsset(context, "bot/tool-catalog.json")
            val phone = readAsset(context, "bot/tool-catalog.phone.json")
            BotToolCatalog.fromGolden(upstream, phone)
        } catch (error: Exception) {
            logger("bot tool catalog unavailable: ${error.message}")
            BotToolCatalog.fromDefinitions(emptyList())
        }

        private fun readAsset(context: Context, name: String): JsonValue =
            context.assets.open(name).bufferedReader(Charsets.UTF_8).use { reader ->
                JsonValue.parse(reader.readText())
            }
    }
}

/** The App's HTTP/report handler over the B5a1 dispatcher and the authz stack. */
class AppBotMcpHttpHandler(
    private val handler: BotMCPHandler,
    private val identity: BotIdentityRegistrationService,
    private val approvals: BotApprovalCoordinator,
    private val runtimeId: String,
) : BotMcpRequestHandler {
    override val mcpSessionId: String get() = handler.mcpSessionId

    override suspend fun handle(request: BotMcpRequest): BotMcpResponse {
        val body = runCatching { JsonValue.parse(request.bodyText()) }.getOrNull()
        return when (request.path) {
            "/mcp" -> {
                if (body == null) return json(400, BotJson.objectOf(
                    "error" to JsonString("invalid JSON"),
                ))
                val result = handler.dispatch(body)
                val value = result.body
                if (value == null) {
                    BotMcpResponse.Json(status = result.status, body = ByteArray(0))
                } else {
                    json(result.status, value)
                }
            }
            "/identity/register" -> {
                val objectBody = body as? JsonObject
                val parsed = objectBody?.let { BotIdentityRegistrationRequest.fromJson(it) }
                if (parsed == null) {
                    json(200, BotJson.objectOf(
                        "ok" to JsonBool(false),
                        "error" to JsonString("invalid identity registration"),
                    ))
                } else {
                    json(200, identity.register(parsed).toJson())
                }
            }
            "/identity/cancel" -> {
                val id = ((body as? JsonObject)?.members?.get("id") as? JsonString)?.value.orEmpty()
                json(200, BotJson.objectOf(
                    "ok" to JsonBool(identity.cancel(id)),
                ))
            }
            "/approval" -> {
                val objectBody = body as? JsonObject
                    ?: return json(200, BotJson.objectOf(
                        "ok" to JsonBool(false),
                        "allowed" to JsonBool(false),
                        "pending" to JsonBool(false),
                    ))
                val parsed = com.phonedsh.bot.authz.BotApprovalRequest.parse(objectBody)
                val outcome = if (parsed == null) {
                    com.phonedsh.bot.authz.BotApprovalOutcome(
                        ok = false,
                        allowed = false,
                        pending = false,
                        message = "invalid approval request",
                    )
                } else {
                    approvals.approve(parsed, runtimeId, identity)
                }
                json(200, outcome.toJson())
            }
            else -> json(404, BotJson.objectOf(
                "error" to JsonString("not found"),
            ))
        }
    }

    private fun json(status: Int, value: JsonValue): BotMcpResponse =
        BotMcpResponse.Json(status, value.toJsonString().toByteArray(Charsets.UTF_8))
}
