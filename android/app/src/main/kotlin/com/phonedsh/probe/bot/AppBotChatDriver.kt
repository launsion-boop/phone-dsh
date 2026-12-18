// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import android.content.Context
import android.net.Uri
import com.phonedsh.ui.bot.driver.BotDraftImporter
import com.phonedsh.ui.bot.driver.BotDraftImportResult
import com.phonedsh.ui.bot.driver.BotDraftAttachment
import com.phonedsh.bot.attachments.BotAttachment
import com.phonedsh.bot.attachments.BotAttachmentPrompt
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.projection.BotProjectionEvent
import com.phonedsh.bot.projection.BotRowHistory
import com.phonedsh.bot.projection.BotRowPaging
import com.phonedsh.bot.projection.BotSessionEpochProjection
import com.phonedsh.bot.projection.BotSessionLogRecord
import com.phonedsh.bot.projection.BotSurfaceOp
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotRowBatch
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.bot.rows.BotUserActionValidation
import com.phonedsh.bot.session.BotSessionException
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.session.BotSessionLifecycleEvent
import com.phonedsh.bot.session.BotSessionLiveFrame
import com.phonedsh.bot.session.BotSessionPrincipal
import com.phonedsh.bot.session.BotSessionRemoteException
import com.phonedsh.bot.session.BotSessionRuntime
import com.phonedsh.bot.session.BotSessionStoredEvent
import com.phonedsh.bot.session.BotSessionTokenRegistry
import com.phonedsh.bot.session.BotSessionTransport
import com.phonedsh.bot.session.BotSessionWorkspace
import com.phonedsh.bot.store.BotDomainStore
import com.phonedsh.bot.store.BotEffectOutbox
import com.phonedsh.bot.store.BotEvent
import com.phonedsh.bot.store.BotEventCodec
import com.phonedsh.bot.store.BotEventOrigin
import com.phonedsh.bot.store.BotPrincipal
import com.phonedsh.bot.store.BotUserActionPlan
import com.phonedsh.bot.store.BotUserActionTransaction
import com.phonedsh.ui.bot.driver.BotChatDriver
import com.phonedsh.ui.bot.driver.BotLiveFrame
import com.phonedsh.ui.bot.driver.BotTurnProcess
import com.phonedsh.ui.bot.state.BotActivity
import com.phonedsh.ui.bot.state.BotActivityCategory
import com.phonedsh.ui.bot.state.BotActivityReducer
import com.phonedsh.ui.bot.state.BotActivityStatus
import com.phonedsh.ui.bot.state.BotRuntimePresentation
import com.phonedsh.ui.bot.state.BotUIHistoryPage
import com.phonedsh.bot.wake.BotOnboarding
import com.phonedsh.bot.wake.HeldMessages
import com.phonedsh.bot.wake.WakeInbox
import com.phonedsh.bot.wake.WakeInboxState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The App's rich [BotChatDriver] over the real P25 store and the P27
 * [BotSessionRuntime].
 *
 * Data flow (one direction only):
 *
 *   BotSessionTransport ──live frames──> records ──projector──> BotRowHistory
 *          │                               ▲                        │
 *          └── session/prompt/cancel ──────┘                        ├─ watch/history
 *   BotUserActionTransaction ──events──> BotDomainStore ────────────┘
 *
 * The runtime owns the DSH lifecycle; this class owns the row projection and
 * the P27 result vocabulary. It performs no network work on the caller's
 * thread: [perform] commits the local action and then starts the turn on the
 * driver scope, so the optimistic row and the durable event are visible even
 * while a Worker is still booting.
 *
 * History survives a force-stop because two independent durable sources are
 * read on reopen:
 *
 * 1. `runtime.started` / `runtime.exited` are written through to the P25 store
 *    ([onDurableLifecycle]); the epoch chain comes from those events
 *    (`session-lifecycle.md` §4/§7), not from process memory.
 * 2. Each epoch's DSH journal is read from the materialized session JSONL,
 *    with Worker history as a fallback ([BotSessionHistoryReader],
 *    `session-lifecycle.md` §7). The Swift host reads the same journal format.
 *
 * A pre-fix install has a Worker session (`gb-<botId>`) but no persisted
 * lifecycle. [discoverLegacySessions] reads `session/list` once and projects
 * those journals too, so old conversations are recovered without deleting or
 * rewriting Bot data. The projection deduplicates live records against the
 * journal by event id, DSH seq and user-action nonce, so a live turn never
 * appears twice after a rebuild.
 *
 * [storeLock] is the serialization seam for more than one Bot driver sharing
 * one [BotDomainStore] (one SQLite connection): every store read/write in this
 * class happens inside `synchronized(storeLock)`. A single-Bot composition may
 * omit it; a multi-Bot composition MUST pass the same lock object to every
 * driver that shares the store.
 *
 * [transport] is a real host adapter in the App and a fake/local adapter in
 * tests. This class never invents a successful assistant reply: if the
 * transport fails, a durable `ui.notice` row carries the failure.
 */
class AppBotChatDriver(
    private val store: BotDomainStore,
    private val transport: BotSessionTransport,
    private val botId: String = "main",
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val tokens: BotSessionTokenRegistry = BotSessionTokenRegistry(now = clock),
    seedRecords: List<BotSessionLogRecord> = emptyList(),
    /**
     * Shared serialization object for every driver over the same store. The
     * default is private to this driver; pass the same instance to every
     * driver that shares [store].
     */
    private val storeLock: Any = Any(),
    private val resolveApproval: ((com.phonedsh.bot.rows.BotUserAction) -> BotActionResult)? = null,
    private val onTurnBoundary: (String, Boolean) -> Unit = { _, _ -> },
    materializedSessions: Path? = null,
    private val heldInbox: WakeInbox? = null,
    private val attachmentContext: Context? = null,
    private val targetModel: () -> com.phonedsh.bot.session.BotModelSelection? = { null },
    private val onMessageActivity: (Long) -> Unit = {},
    private val onAllTurnsIdle: () -> Unit = {},
    private val prepareBotWorkspace: (suspend (botId: String, ensureSession: () -> String) -> Unit)? = null,
    private val isWakeAvailable: () -> Boolean = { false },
    /**
     * Host seam for the turn-reply notification source (README §3.0 "回合回复候选"):
     * called once per completed `turn/end` that has visible assistant text. The
     * visibility gate and the proactive chain are the host's.
     */
    private val onTurnReply: (BotTurnReply) -> Unit = {},
) : BotChatDriver, BotDraftImporter, AutoCloseable {
    override suspend fun importDraft(messageID: String, files: List<BotDraftAttachment>) =
        withContext(Dispatchers.IO) {
            val app = attachmentContext
            if (app == null) BotDraftImportResult(emptyList(), listOf("附件未附加：工作区不可用。"))
            else BotWorkspaceAttachmentImport(app.cacheDir,
                { uri -> app.contentResolver.openInputStream(Uri.parse(uri)) },
                transport, runtime::startMainSession, botId).run(messageID, files)
        }

    private val lock = Any()
    private val history = BotRowHistory()
    private val cachedUiEvents = ArrayList<BotProjectionEvent>()
    private var cachedUiEventsCursor: Int = 0

    /** Durable lifecycle seeded from the store before the runtime starts. */
    private val seedLifecycle: List<BotSessionStoredEvent> =
        seedLifecycleEvents(store, botId, storeLock)

    /** Ordered epoch chain (`session-lifecycle.md` §7); guarded by [lock]. */
    private val epochOrder = ArrayList<String>()
    private val recordsBySession = LinkedHashMap<String, MutableList<BotSessionLogRecord>>()
    private val loadedSessions = HashSet<String>()
    private var historyGeneration = 0L

    /** Records written before the runtime has chosen its main session. */
    private val pendingRecords = ArrayList<BotSessionLogRecord>(seedRecords)
    @Volatile
    private var legacyDiscoveryDone = false
    private val historyLoadRunning = AtomicBoolean(false)
    private val historyLoadRequested = AtomicBoolean(false)
    private val historyReader = BotSessionHistoryReader(transport, materializedSessions = materializedSessions)

    private val revision = MutableStateFlow(0L)
    private val presentationState = MutableStateFlow(BotRuntimePresentation())
    private val liveFrames = MutableSharedFlow<BotLiveFrame>(
        extraBufferCapacity = 512,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    private val closed = AtomicBoolean(false)
    private val outbox = BotEffectOutbox(store)
    private val actions = BotUserActionTransaction(store, outbox)
    private var activeTurnId: String? = null
    private var activity: BotActivity? = null
    private var liveIsReasoning: Boolean = false
    private var liveIsTextStreaming: Boolean = false
    private var liveStreamingToolName: String? = null
    private var liveStreamingToolBytes: Int = 0
    private var liveStreamPhaseStartedAt: Long? = null
    private val openTurnRecords = mutableListOf<BotSessionLogRecord>()
    // Local rows use a sequence domain far above DSH journal seqs: a live
    // optimistic row must never lose to an unrelated journal record merely
    // because their small integers happen to be equal before the journal has
    // committed the same message.
    private var localSeq: Long = maxOf(
        (seedRecords.maxOfOrNull { it.seq } ?: 0L) + 1L,
        LOCAL_SEQ_BASE,
    )
    private val started = AtomicBoolean(false)
    private val initialLocalHistoryLoaded = AtomicBoolean(false)
    @Volatile
    private var lastReportedMessageAt: Long = 0L

    private fun reportMessageActivity(timestampMs: Long) {
        if (timestampMs <= 0L) return
        val shouldNotify = synchronized(lock) {
            if (timestampMs > lastReportedMessageAt) {
                lastReportedMessageAt = timestampMs
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            runCatching { onMessageActivity(timestampMs) }
        }
    }

    private val runtime: BotSessionRuntime = BotSessionRuntime(
        transport = transport,
        botId = botId,
        tokens = tokens,
        now = clock,
        onSessionRegistered = { sessionId ->
            synchronized(lock) {
                ensureSessionLocked(sessionId)
                bumpLocked()
            }
        },
        onLifecycleEvent = ::onDurableLifecycle,
        seedEvents = seedLifecycle,
        targetModel = targetModel,
        onAllTurnsIdle = onAllTurnsIdle,
    )

    internal fun hasAnyBusyTurn(): Boolean = runtime.hasAnyBusyTurn()

    private val liveToken: Long = runtime.subscribeLiveFrames(::onRuntimeFrame)

    init {
        synchronized(lock) {
            for (event in seedLifecycle) {
                lifecycleSessionId(event.data, event.principal.sessionId)?.let(::ensureSessionLocked)
            }
            rebuildLocked()
        }
    }

    override suspend fun history(before: String?, limit: Int): BotUIHistoryPage =
        withContext(Dispatchers.IO) {
            requestHistoryLoad()
            val snapshot = synchronized(lock) {
                rebuildLocked()
                BotRowPaging.page(history.history(), before = before, limit = limit)
            }
            BotUIHistoryPage(
                rows = snapshot.rows,
                nextCursor = snapshot.nextCursor,
                hasMore = snapshot.hasMore,
            )
        }

    override fun watch(cursor: Long): Flow<BotRowBatch> = flow {
        requestHistoryLoad()
        maybeWakePendingOnboarding()
        var current = cursor
        var seen = revision.value
        while (coroutineContext.isActive && !closed.get()) {
            val batch = synchronized(lock) {
                rebuildLocked()
                history.watch(current)
            }
            current = batch.cursor
            emit(batch)
            if (closed.get()) break
            revision.first { it != seen }
            seen = revision.value
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun perform(action: BotUserAction): BotActionResult =
        withContext(Dispatchers.IO) {
            BotUserActionValidation.validate(action)?.let { return@withContext it }
            if (action.kind == BotUserActionKind.APPROVAL && resolveApproval != null) {
                return@withContext resolveApproval.invoke(action)
            }
            val plan = newPlanEvent(action)
            val result = try {
                synchronized(storeLock) {
                    actions.performAndRecord(action, BotUserActionPlan(event = plan))
                }
            } catch (error: Exception) {
                return@withContext BotActionResult.Rejected(
                    error.message ?: "action could not be recorded",
                )
            }
            if (result is BotActionResult.Accepted) {
                val messageAt = clock()
                synchronized(lock) {
                    if (action.kind == BotUserActionKind.CHAT) {
                        addRecordLocked(userRecord(action, result.eventID, nextSeqLocked()))
                    }
                    bumpLocked()
                }
                if (action.kind == BotUserActionKind.CHAT) {
                    reportMessageActivity(messageAt)
                    startChatTurn(action)
                }
            }
            result
        }

    /**
     * A Bot session turn of this driver is live (`spec/bot/v1/mcp-endpoint.md`
     * §10: a Worker restart must not cut one into `worker_restarted`). Unlike
     * [presentation]'s `runningTurnId`, this also covers the window between the
     * prompt and its first live frame.
     */
    internal fun isTurnBusy(): Boolean = runtime.isAnyTurnBusy()

    /**
     * Synchronous in-memory snapshot of the already-projected rows, so a cold
     * Bot switch can paint Frame 0 without a SQLite scan on the main thread.
     */
    override fun cachedRowsSnapshot(): List<com.phonedsh.bot.rows.BotRow> =
        synchronized(lock) { history.history() }

    /** True once the initial local history pass has completed. */
    override val initialHistoryLoaded: Boolean
        get() = initialLocalHistoryLoaded.get()

    internal fun startSessionForErasure(): String {
        check(synchronized(lock) { activeTurnId == null }) { "Bot 正在运行，请在本轮结束后重试" }
        return kotlinx.coroutines.runBlocking { startMainSession() }
    }

    internal fun switchForErasure(id: String, records: List<String>) =
        runtime.switchMainSessionForErasure(id, records)

    internal fun continueAfterErasure(text: String?) = runtime.setPendingContinuation(text)

    internal fun forgetWorkerAfterErasure() {
        runtime.workerReplaced()
        // Drop any stale live turn left behind by the dead/parked Worker so
        // `runningTurnId` and `TOOL_RUNNING` never wedge after park/resume.
        synchronized(lock) {
            if (activeTurnId != null || activity != null || liveIsReasoning ||
                liveIsTextStreaming || liveStreamingToolName != null
            ) {
                activeTurnId = null
                liveIsReasoning = false
                liveIsTextStreaming = false
                liveStreamingToolName = null
                liveStreamingToolBytes = 0
                liveStreamPhaseStartedAt = null
                openTurnRecords.clear()
                activity = null
                presentationState.value = currentPresentationLocked()
                bumpLocked()
            }
        }
    }

    internal fun invalidateErasedHistory() {
        synchronized(lock) {
            historyGeneration++
            recordsBySession.clear()
            pendingRecords.clear()
            loadedSessions.clear()
            bumpLocked()
        }
        requestHistoryLoad()
    }

    internal fun domainChanged() {
        synchronized(lock) { bumpLocked() }
    }

    override suspend fun stopCurrentTurn(turnID: String?) {
        if (runtime.mainSessionIdentifier() == null && activeTurnId == null) return
        withContext(Dispatchers.IO) {
            try {
                // BotChatModel's presentation uses `turn-<n>` (the live event's
                // display id); the P27 runtime's DSH turn id is the bare value.
                runtime.stopMainTurn(turnID?.removePrefix("turn-"))
            } catch (error: BotSessionException) {
                // No live turn is already stopped by definition; a stale id is
                // the caller's race with turn/end, not a driver failure.
                if (!error.message.orEmpty().contains("stale_turn")) throw error
            } catch (error: BotSessionRemoteException) {
                throw error
            } catch (_: Exception) {
                // The connection may already be gone; turn/end (if any) still
                // arrives as a live frame and clears the presentation.
            }
        }
    }

    override suspend fun turnProcesses(): Map<Int, BotTurnProcess> =
        synchronized(lock) {
            rebuildLocked()
            buildProcesses(currentRecordsLocked())
        }

    override fun liveFrames(): Flow<BotLiveFrame> = liveFrames

    override fun presentation(): Flow<BotRuntimePresentation> = presentationState.asStateFlow()

    private val heldWakeLane = Mutex()
    private val onboardingWakeScheduled = AtomicBoolean(false)

    private fun maybeWakePendingOnboarding() {
        if (closed.get()) return
        val inbox = heldInbox ?: return
        if (!isWakeAvailable()) return
        if (!BotOnboarding.hasPending(inbox)) return
        if (!onboardingWakeScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                wakeHeldMessages()
            } finally {
                onboardingWakeScheduled.set(false)
            }
        }
    }

    /**
     * A staged request keeps its rpcId on retries. Only a positive journal
     * read-back or a correlated engine reply removes it from the durable inbox.
     */
    internal suspend fun wakeHeldMessages() = heldWakeLane.withLock {
        val inbox = heldInbox ?: return@withLock
        withContext(Dispatchers.IO) {
            if (closed.get() || runtime.isMainTurnBusy()) return@withContext
            val items = runCatching { inbox.items() }.getOrDefault(emptyList())
            if (items.isEmpty()) return@withContext
            val old = items.firstOrNull {
                it.state == WakeInboxState.STAGED && it.stagedKey?.startsWith("held:") == true
            }
            val key = old?.stagedKey ?: "held:${UUID.randomUUID()}"
            val session = try {
                runInterruptible { runtime.startMainSession() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Worker not ready yet; keep the durable item pending for the next wake.
                return@withContext
            }
            if (old != null && runCatching { runInterruptible { hasUserMessageReceipt(session, key) } }.getOrDefault(false)) {
                runCatching { inbox.commit(key) }
                return@withContext
            }
            val pendingItems = if (old != null) items.filter { it.stagedKey == key }
                else items.filter { it.state == WakeInboxState.PENDING }
            if (pendingItems.isEmpty()) return@withContext
            if (pendingItems.all { it.kind == BotOnboarding.KIND } && hasPriorConversation(session)) {
                val dropBatch = if (old != null) pendingItems else inbox.stage(now = clock(), key = key).items
                if (dropBatch.isNotEmpty()) runCatching { inbox.commit(key) }
                return@withContext
            }
            val batch = if (old != null) pendingItems
                else inbox.stage(now = clock(), key = key).items
            if (batch.isEmpty()) return@withContext
            prepareBotWorkspace?.let { prep ->
                runCatching { prep(botId, runtime::startMainSession) }
            }
            val result = try {
                runInterruptible { runtime.sendHeldInteraction(HeldMessages.block(batch), key) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the staged key so the next wake checks receipt or retries idempotently.
                return@withContext
            }
            val pureOnboarding = batch.all { it.kind == BotOnboarding.KIND }
            if (result.status == "completed") {
                runCatching { inbox.commit(key) }
            } else if (pureOnboarding) {
                // Keep first-run onboarding pending when its turn fails (e.g. missing
                // credentials or transient offline error) so it retries once ready.
                runCatching { inbox.revert(key) }
            } else if (runCatching { runInterruptible { hasUserMessageReceipt(session, key) } }.getOrDefault(false)) {
                runCatching { inbox.commit(key) }
            }
        }
    }

    private fun hasPriorConversation(sessionId: String): Boolean {
        val localHasConversation = synchronized(lock) {
            history.history().any { row ->
                row.kind == com.phonedsh.bot.rows.BotRowKind.MESSAGE &&
                    (row.role == "assistant" ||
                        (row.role == "user" && (row.body["text"] as? JsonString)?.value?.isNotBlank() == true))
            }
        }
        if (localHasConversation) return true
        val remote = runCatching { historyReader.load(sessionId) }.getOrDefault(emptyList())
        return remote.any { record ->
            record.type == "assistant/message" ||
                ((record.type == "user/message" || record.type == "message/user") &&
                    ((record.data["source"] as? JsonObject) != null ||
                        ((record.data["message"] as? JsonObject)?.get("source") as? JsonObject) != null))
        }
    }

    /** DSH's own user/message receipt is the authority for dropping an admission. */
    internal suspend fun deliverAdmission(text: String, downstreamId: String): Boolean =
        heldWakeLane.withLock {
            runInterruptible(Dispatchers.IO) {
                if (runtime.isMainTurnBusy()) return@runInterruptible false
                val requestId = "user-action:$downstreamId"
                val sessionId = runtime.startMainSession()
                if (hasUserMessageReceipt(sessionId, requestId)) return@runInterruptible true
                val result = runtime.sendUserMessage(text, requestId)
                result.status == "completed" || hasUserMessageReceipt(sessionId, requestId)
            }
        }

    private fun hasUserMessageReceipt(sessionId: String, requestId: String): Boolean =
        historyReader.load(sessionId).any { record ->
            val source = (record.data["source"] as? JsonObject)
                ?: ((record.data["message"] as? JsonObject)?.get("source") as? JsonObject)
            (source?.get("rpcId") as? JsonString)?.value == requestId &&
                (record.type == "user/message" || record.type == "message/user")
        }

    /** Test/diagnostic hook: waits until the first session exists. */
    suspend fun startMainSession(): String = withContext(Dispatchers.IO) {
        (transport as? DshBotSessionTransport)?.awaitImportChannel()
        runtime.startMainSession()
    }

    /** The durable main-session id, or null before the first turn. */
    fun mainSessionId(): String? = runtime.mainSessionIdentifier()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runtime.unsubscribeLiveFrames(liveToken)
        scope.cancel()
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * The one durable sink for `runtime.started` / `runtime.exited`
     * (`session-lifecycle.md` §4). The store append happens before the runtime
     * treats the event as committed; a failure propagates to the turn caller.
     */
    private fun onDurableLifecycle(event: BotSessionLifecycleEvent) {
        val stored = BotEvent(
            schemaVersion = BotEventCodec.CURRENT_SCHEMA_VERSION,
            type = event.type,
            eventId = event.eventId,
            commitSeq = null,
            time = event.time,
            origin = BotEventOrigin.Local("runtime"),
            traceId = "trace:${event.eventId}",
            principal = BotPrincipal(
                botId = event.principal.botId,
                sessionId = event.principal.sessionId,
                kind = event.principal.kind.wire,
                capabilities = event.principal.capabilities,
            ),
            causationId = null,
            correlationId = null,
            data = JsonObject(event.data),
        )
        synchronized(storeLock) { store.append(stored) }
        val sessionId = lifecycleSessionId(event.data, event.principal.sessionId)
        synchronized(lock) {
            if (sessionId != null) {
                ensureSessionLocked(sessionId)
                if (event.type == RUNTIME_STARTED) adoptPendingRecordsLocked(sessionId)
            }
            bumpLocked()
        }
        requestHistoryLoad()
    }

    private fun lifecycleSessionId(data: Map<String, JsonValue>, principalSessionId: String): String? {
        val dataSession = (data["sessionId"] as? JsonString)?.value
        if (!dataSession.isNullOrEmpty()) return dataSession
        return principalSessionId.takeIf { it.isNotEmpty() }
    }

    private fun ensureSessionLocked(sessionId: String) {
        if (sessionId.isEmpty()) return
        if (!epochOrder.contains(sessionId)) epochOrder.add(sessionId)
        recordsBySession.getOrPut(sessionId) { mutableListOf() }
    }

    private fun adoptPendingRecordsLocked(sessionId: String) {
        if (pendingRecords.isEmpty()) return
        ensureSessionLocked(sessionId)
        val target = recordsBySession.getOrPut(sessionId) { mutableListOf() }
        for (pending in pendingRecords) {
            upsertRecordLocked(target, pending)
        }
        pendingRecords.clear()
    }

    // ------------------------------------------------------------- history IO

    /**
     * Starts one background chain load if none is running. The page's watch
     * loop gets a revision bump when the journals land; [history] returns the
     * current snapshot immediately rather than blocking on a cold Worker.
     */
    private fun requestHistoryLoad() {
        if (closed.get()) return
        if (!historyLoadRunning.compareAndSet(false, true)) {
            // A new epoch may have landed while the previous pass was ending;
            // run another pass after it instead of dropping the request.
            historyLoadRequested.set(true)
            return
        }
        scope.launch {
            try {
                var attempt = 0
                while (!closed.get()) {
                    if (loadHistoryOnce()) break
                    if (attempt >= HISTORY_RETRY_DELAYS_MS.size) break
                    delay(HISTORY_RETRY_DELAYS_MS[attempt])
                    attempt += 1
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // History is best effort; the page keeps whatever it has.
            } finally {
                markInitialLocalHistoryLoaded()
                historyLoadRunning.set(false)
                if (!closed.get() && historyLoadRequested.compareAndSet(true, false)) {
                    requestHistoryLoad()
                }
            }
        }
    }

    private fun markInitialLocalHistoryLoaded() {
        if (initialLocalHistoryLoaded.compareAndSet(false, true)) {
            synchronized(lock) { bumpLocked() }
        }
    }

    /** One pass over every known epoch; false means a retry may help. */
    private fun loadHistoryOnce(): Boolean {
        // Load the durable epoch chain before the optional legacy lookup: a
        // persisted `runtime.started` is already enough to read its journal.
        var completed = loadTargets(knownTargets())
        if (completed) {
            markInitialLocalHistoryLoaded()
        }
        if (!legacyDiscoveryDone) {
            val discovered = try {
                discoverLegacySessions()
            } catch (_: Exception) {
                return false
            }
            synchronized(lock) {
                for (sessionId in discovered.asReversed()) {
                    if (!epochOrder.contains(sessionId)) {
                        epochOrder.add(0, sessionId)
                        recordsBySession.getOrPut(sessionId) { mutableListOf() }
                    }
                }
                legacyDiscoveryDone = true
                if (discovered.isNotEmpty()) bumpLocked()
            }
        }
        completed = loadTargets(knownTargets()) && completed
        return completed && synchronized(lock) {
            epochOrder.all { it in loadedSessions }
        }
    }

    private fun knownTargets(): List<String> = synchronized(lock) {
        epochOrder.filter { it !in loadedSessions }
    }

    private fun loadTargets(targets: List<String>): Boolean {
        var completed = true
        for (sessionId in targets) {
            if (closed.get()) return true
            val generation = synchronized(lock) { historyGeneration }
            val remote = try {
                historyReader.load(sessionId)
            } catch (_: Exception) {
                completed = false
                continue
            }
            synchronized(lock) {
                if (generation != historyGeneration) return false
                mergeRemoteRecordsLocked(sessionId, remote)
                loadedSessions.add(sessionId)
                bumpLocked()
            }
            val latestRemoteMessageAt = remote
                .asSequence()
                .filter { it.type == "user/message" || it.type == "message/user" || it.type == "assistant/message" }
                .maxOfOrNull { it.time }
            if (latestRemoteMessageAt != null) {
                reportMessageActivity(latestRemoteMessageAt)
            }
        }
        return completed
    }

    /**
     * Pre-fix installs have no durable `runtime.started`; their Worker session
     * is still the minted `gb-<safe botId>` (or a rebuilt `gb-<safe>-<uuid>`)
     * under the Bot root. `session/list` is the authoritative source named by
     * `session-lifecycle.md` §5 case 5 and §7. The ids are projected but not
     * written as a new lifecycle epoch: the runtime decides adoption/rebuild
     * on the next turn.
     */
    private fun discoverLegacySessions(): List<String> {
        val response = transport.call(
            "session/list",
            JsonObject(linkedMapOf("_request" to JsonObject(emptyMap()))),
        )
        val items = (response["items"] as? JsonArray)?.values ?: return emptyList()
        val minted = "gb-${BotSessionWorkspace.safePathComponent(botId)}"
        val root = BotSessionWorkspace.botRoot(botId)
        val candidates = ArrayList<Pair<String, Long>>()
        for ((index, value) in items.withIndex()) {
            val members = (value as? JsonObject)?.members ?: continue
            val sessionId = (members["sessionId"] as? JsonString)?.value ?: continue
            if (!isChatEpochId(sessionId, minted)) continue
            val cwd = (members["cwd"] as? JsonString)?.value
            if (cwd != null && cwd != root) continue
            if (cwd == null && sessionId != minted) continue
            val updatedAt = (members["updatedAt"] as? JsonNumber)?.asLongOrNull()
                ?: (members["lastActivityAt"] as? JsonNumber)?.asLongOrNull()
                ?: (members["modifiedAt"] as? JsonNumber)?.asLongOrNull()
                ?: index.toLong()
            candidates += sessionId to updatedAt
        }
        return candidates.sortedBy { it.second }.map { it.first }
    }

    private fun isChatEpochId(sessionId: String, minted: String): Boolean {
        if (sessionId == minted) return true
        val prefix = "$minted-"
        if (!sessionId.startsWith(prefix)) return false
        return runCatching { UUID.fromString(sessionId.removePrefix(prefix)) }.isSuccess
    }

    /**
     * The journal is authoritative; a concurrent live record with the same
     * event id, DSH seq or user-action nonce is the same message and is
     * dropped. Records the journal cannot contain yet (a prompt whose page was
     * read before the commit) survive until the next rebuild.
     */
    private fun mergeRemoteRecordsLocked(
        sessionId: String,
        remote: List<BotSessionLogRecord>,
    ) {
        val existing = recordsBySession.getOrPut(sessionId) { mutableListOf() }
        if (remote.isNotEmpty()) {
            val localUserEventIds = existing.filter { it.type == "user/message" }
                .mapNotNull { row -> userMessageNonce(row)?.let { it to row.eventId } }
                .toMap()
            val reconciled = remote.map { row ->
                val localId = if (row.type == "user/message") localUserEventIds[userMessageNonce(row)] else null
                if (localId != null) row.copy(eventId = localId) else row
            }
            val remoteEventIds = reconciled.mapNotNull { it.eventId }.toHashSet()
            val remoteSeqs = remote.map { it.seq }.toHashSet()
            val remoteNonces = remote
                .filter { it.type == "user/message" }
                .mapNotNull(::userMessageNonce)
                .toHashSet()
            val kept = existing.filterNot { record ->
                (record.eventId != null && record.eventId in remoteEventIds) ||
                    (record.type == "user/message" &&
                        userMessageNonce(record)?.let { it in remoteNonces } == true) ||
                    record.seq in remoteSeqs
            }
            val merged = ArrayList<BotSessionLogRecord>(remote.size + kept.size)
            merged += reconciled
            merged += kept
            merged.sortWith(compareBy({ it.seq }, { it.eventId ?: "" }))
            existing.clear()
            existing.addAll(merged)
        }
        if (existing.isNotEmpty()) {
            localSeq = maxOf(localSeq, (existing.maxOfOrNull { it.seq } ?: 0L) + 1L)
        }
    }

    private fun userMessageNonce(record: BotSessionLogRecord): String? {
        (record.data["nonce"] as? JsonString)?.value?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        val source = (record.data["source"] as? JsonObject)
            ?: ((record.data["message"] as? JsonObject)?.get("source") as? JsonObject)
            ?: return null
        return com.phonedsh.bot.session.BotTurnOrigin.chatActionNonce(source.members)
    }

    // ------------------------------------------------------------------ turns

    private fun startChatTurn(action: BotUserAction) {
        if (!started.compareAndSet(false, true)) {
            // A later message while a turn is live is still sent; the runtime
            // itself queues/steers it, so no second start gate is invented.
        }
        scope.launch {
            try {
                val text = action.text.orEmpty()
                prepareBotWorkspace?.let { prep ->
                    runCatching { prep(botId, runtime::startMainSession) }
                }
                runtime.sendUserMessage(
                    text = text,
                    requestId = "user-action:${action.nonce}",
                    attachments = action.attachments ?: emptyList(),
                )
            } catch (error: Exception) {
                appendNotice(
                    text = "Bot 运行时未连接：${error.message ?: error.javaClass.simpleName}",
                    code = "runtime_unavailable",
                )
            }
        }
    }

    private fun onRuntimeFrame(frame: BotSessionLiveFrame) {
        if (closed.get()) return
        when (frame) {
            BotSessionLiveFrame.StreamStart -> {
                synchronized(lock) {
                    liveIsReasoning = false
                    liveIsTextStreaming = false
                    liveStreamingToolName = null
                    liveStreamingToolBytes = 0
                    liveStreamPhaseStartedAt = null
                    presentationState.value = currentPresentationLocked()
                }
                liveFrames.tryEmit(BotLiveFrame.StreamStart)
            }
            is BotSessionLiveFrame.TextDelta -> {
                synchronized(lock) {
                    if (!liveIsTextStreaming || liveIsReasoning || liveStreamingToolName != null) {
                        liveIsTextStreaming = true
                        liveIsReasoning = false
                        liveStreamingToolName = null
                        liveStreamingToolBytes = 0
                        if (liveStreamPhaseStartedAt == null) liveStreamPhaseStartedAt = clock()
                        presentationState.value = currentPresentationLocked()
                    }
                }
                liveFrames.tryEmit(BotLiveFrame.TextDelta(frame.text))
            }
            BotSessionLiveFrame.ReasoningStarted -> {
                synchronized(lock) {
                    liveIsReasoning = true
                    liveIsTextStreaming = false
                    if (liveStreamPhaseStartedAt == null) liveStreamPhaseStartedAt = clock()
                    presentationState.value = currentPresentationLocked()
                }
                liveFrames.tryEmit(BotLiveFrame.ReasoningStarted)
            }
            is BotSessionLiveFrame.ToolCallProgress -> {
                val trimmed = frame.name.trim()
                if (trimmed.isNotEmpty()) {
                    synchronized(lock) {
                        liveIsReasoning = false
                        liveIsTextStreaming = false
                        if (liveStreamingToolName != trimmed) {
                            liveStreamingToolName = trimmed
                            liveStreamPhaseStartedAt = clock()
                        }
                        liveStreamingToolBytes = frame.bytes.coerceAtLeast(0)
                        presentationState.value = currentPresentationLocked()
                    }
                    liveFrames.tryEmit(BotLiveFrame.ToolCallProgress(trimmed, frame.bytes.coerceAtLeast(0)))
                }
            }
            is BotSessionLiveFrame.Event -> {
                val event = (frame.event as? JsonObject) ?: return
                val type = (event["type"] as? JsonString)?.value ?: frame.type
                val data = (event["data"] as? JsonObject)?.members ?: emptyMap()
                val time = (event["time"] as? JsonNumber)?.asLongOrNull() ?: clock()
                val eventId = (event["eventId"] as? JsonString)?.value
                var readyTurnReply: BotTurnReply? = null
                synchronized(lock) {
                    val seq = (event["seq"] as? JsonNumber)?.asLongOrNull()
                        ?: nextSeqLocked()
                    var turnReply: BotTurnReply? = null
                    var turnReplySeqs: List<Long> = emptyList()
                    val record = BotSessionLogRecord(
                        type = type,
                        seq = seq,
                        time = time,
                        data = data,
                        surfaceOp = BotSurfaceOp.decode(data["surfaceOp"]) ?: BotSurfaceOp.Append,
                        eventId = eventId,
                    )
                    addRecordLocked(record)
                    when (type) {
                        "turn/start" -> {
                            runtime.mainSessionIdentifier()?.let { onTurnBoundary(it, true) }
                            val turn = (data["turn"] as? JsonNumber)?.asLongOrNull()?.toInt()
                            activeTurnId = turn?.let { "turn-$it" } ?: "turn"
                            liveIsReasoning = false
                            liveIsTextStreaming = false
                            liveStreamingToolName = null
                            liveStreamingToolBytes = 0
                            liveStreamPhaseStartedAt = null
                            openTurnRecords.clear()
                            openTurnRecords += record
                            activity = BotActivityReducer.activity(openTurnRecords)
                        }
                        "step/start", "assistant/stream", "assistant/message", "tool/call", "tool/result" -> {
                            if (type == "step/start" || type == "assistant/message" ||
                                type == "tool/call" || type == "tool/result"
                            ) {
                                liveIsReasoning = false
                                liveIsTextStreaming = false
                                liveStreamingToolName = null
                                liveStreamingToolBytes = 0
                                liveStreamPhaseStartedAt = null
                            }
                            if (activeTurnId != null) {
                                openTurnRecords += record
                                activity = BotActivityReducer.activity(openTurnRecords)
                            }
                        }
                        "turn/end" -> {
                            runtime.mainSessionIdentifier()?.let { onTurnBoundary(it, false) }
                            if (((data["reason"] as? JsonObject)?.get("kind") as? JsonString)?.value == "completed") {
                                turnReply = BotTurnReply(
                                    botId = botId,
                                    sessionId = runtime.mainSessionIdentifier().orEmpty(),
                                    turn = (data["turn"] as? JsonNumber)?.asLongOrNull() ?: seq,
                                    text = "",
                                    rowSeq = -1,
                                    at = time,
                                )
                                turnReplySeqs = openTurnRecords
                                    .filter { it.type == "assistant/message" }.map { it.seq }
                            }
                            activeTurnId = null
                            liveIsReasoning = false
                            liveIsTextStreaming = false
                            liveStreamingToolName = null
                            liveStreamingToolBytes = 0
                            liveStreamPhaseStartedAt = null
                            openTurnRecords.clear()
                            activity = null
                        }
                    }
                    bumpLocked()
                    presentationState.value = currentPresentationLocked()
                    turnReply?.let { pending ->
                        // After bumpLocked the row history holds the projection, so
                        // "last visible text" uses the row rules (cards/suppression).
                        fun rowId(replySeq: Long) =
                            com.phonedsh.bot.projection.BotSessionLogProjector.rowID(pending.sessionId, replySeq)
                        val rows = history.history().associateBy { it.id }
                        val replySeq = turnReplySeqs.lastOrNull { candidateSeq ->
                            val row = rows[rowId(candidateSeq)]
                            row != null && row.role == "assistant" &&
                                row.body["suppressedByCardType"] == null &&
                                ((row.body["text"] as? JsonString)?.value?.isNotBlank() == true)
                        }
                        if (pending.sessionId.isNotEmpty() && replySeq != null) {
                            readyTurnReply = pending.copy(
                                text = (rows.getValue(rowId(replySeq)).body["text"] as JsonString).value,
                                rowSeq = replySeq,
                            )
                        }
                    }
                }
                readyTurnReply?.let { reply -> runCatching { onTurnReply(reply) } }
                readyTurnReply = null
                if (type == "user/message" || type == "message/user" ||
                    type == "assistant/message" || type == "turn/end"
                ) {
                    reportMessageActivity(time)
                }
                liveFrames.tryEmit(BotLiveFrame.Event(event))
            }
        }
    }

    private fun appendNotice(text: String, code: String) {
        val eventId = "evt-notice-${UUID.randomUUID().toString().lowercase()}"
        val event = BotEvent(
            schemaVersion = BotEventCodec.CURRENT_SCHEMA_VERSION,
            type = "ui.notice",
            eventId = eventId,
            commitSeq = null,
            time = clock(),
            origin = BotEventOrigin.Local("runtime"),
            traceId = "trace:$eventId",
            principal = BotPrincipal(
                botId = botId,
                sessionId = runtime.mainSessionIdentifier(),
                kind = "chat",
                capabilities = emptyList(),
            ),
            causationId = null,
            correlationId = null,
            data = BotJson.objectOf(
                "text" to JsonString(text),
                "tone" to JsonString("error"),
                "code" to JsonString(code),
            ),
        )
        runCatching {
            synchronized(storeLock) { store.append(event) }
            synchronized(lock) { bumpLocked() }
        }
    }

    // -------------------------------------------------------------- projection

    private fun newPlanEvent(action: BotUserAction): BotEvent {
        val eventId = "evt-action-${UUID.randomUUID().toString().lowercase()}"
        val type = when (action.kind) {
            BotUserActionKind.CHAT -> "conversation.user_message"
            BotUserActionKind.CARD_ANSWER -> "card.answered"
            BotUserActionKind.CARD_DISMISS -> "card.dismissed"
            BotUserActionKind.APPROVAL -> "approval.decided"
            BotUserActionKind.STOP_TASK -> "task.stop_requested"
        }
        val base = LinkedHashMap<String, JsonValue>()
        base["action"] = JsonString(action.kind.wire)
        base["nonce"] = JsonString(action.nonce)
        action.text?.let { base["text"] = JsonString(it) }
        action.cardID?.let { base["cardID"] = JsonString(it) }
        action.optionID?.let { base["optionID"] = JsonString(it) }
        action.approvalID?.let { base["approvalID"] = JsonString(it) }
        action.decision?.let { base["decision"] = JsonString(it.wire) }
        action.digest?.let { base["digest"] = JsonString(it) }
        action.threadID?.let { base["threadID"] = JsonString(it) }
        action.attachments?.let { list -> base["attachments"] = JsonArray(list.map { it.toJson() }) }
        return BotEvent(
            schemaVersion = BotEventCodec.CURRENT_SCHEMA_VERSION,
            type = type,
            eventId = eventId,
            commitSeq = null,
            time = clock(),
            origin = BotEventOrigin.Local("user"),
            traceId = "trace:$eventId",
            principal = BotPrincipal(
                botId = action.botID.ifEmpty { botId },
                sessionId = runtime.mainSessionIdentifier(),
                kind = "chat",
                capabilities = emptyList(),
            ),
            causationId = null,
            correlationId = action.nonce,
            data = JsonObject(base),
        )
    }

    private fun userRecord(action: BotUserAction, eventId: String, seq: Long): BotSessionLogRecord {
        val attachments = action.attachments ?: emptyList()
        val body = withAttachments(action.text.orEmpty(), attachments)
        val data = LinkedHashMap<String, JsonValue>()
        data["role"] = JsonString("user")
        data["content"] = JsonArray(
            listOf(
                BotJson.objectOf(
                    "type" to JsonString("text"),
                    "text" to JsonString(body),
                ),
            ),
        )
        data["source"] = BotJson.objectOf(
            "kind" to JsonString("user"),
            "rpcId" to JsonString("$USER_ACTION_PREFIX${action.nonce}"),
        )
        data["surfaceOp"] = JsonString("append")
        data["nonce"] = JsonString(action.nonce)
        if (attachments.isNotEmpty()) {
            data["attachments"] = JsonArray(attachments.map { it.toJson() })
        }
        return BotSessionLogRecord(
            type = "user/message",
            seq = seq,
            time = clock(),
            data = data,
            surfaceOp = BotSurfaceOp.Append,
            eventId = eventId,
        )
    }

    private fun withAttachments(text: String, attachments: List<BotAttachment>): String {
        if (attachments.isEmpty()) return text
        val block = BotAttachmentPrompt.block(attachments)
        return if (text.isEmpty()) block.dropWhile { it == '\n' } else text + block
    }

    private fun addRecordLocked(record: BotSessionLogRecord) {
        val sessionId = runtime.mainSessionIdentifier()
        if (sessionId == null) {
            upsertRecordLocked(pendingRecords, record)
        } else {
            ensureSessionLocked(sessionId)
            val target = recordsBySession.getOrPut(sessionId) { mutableListOf() }
            upsertRecordLocked(target, record)
        }
    }

    /**
     * Reconciles a live or optimistic record into [target] without creating duplicate rows
     * (BUG-AND-722).
     *
     * Matches by user-action nonce (for `user/message` / `message/user`), `eventId`, or DSH `seq`.
     * When a Worker live `user/message` matches an optimistic local row (`seq >= LOCAL_SEQ_BASE`),
     * keeps the local durable `evt-action-*` [BotSessionLogRecord.eventId] while adopting the
     * Worker's authoritative `seq`/payload and maintaining chronological `(seq, eventId)` order.
     */
    private fun upsertRecordLocked(
        target: MutableList<BotSessionLogRecord>,
        record: BotSessionLogRecord,
    ) {
        val incomingIsUser = record.type == "user/message" || record.type == "message/user"
        val incomingNonce = if (incomingIsUser) userMessageNonce(record) else null

        fun matches(existing: BotSessionLogRecord): Boolean {
            if (incomingNonce != null &&
                (existing.type == "user/message" || existing.type == "message/user") &&
                userMessageNonce(existing) == incomingNonce
            ) {
                return true
            }
            if (record.eventId != null && existing.eventId == record.eventId) return true
            if (existing.seq == record.seq) return true
            return false
        }

        val matchIndex = target.indexOfFirst(::matches)
        if (matchIndex < 0) {
            target += record
        } else {
            val previous = target[matchIndex]
            val reconciled = if (previous.seq < LOCAL_SEQ_BASE && record.seq >= LOCAL_SEQ_BASE) {
                previous.copy(eventId = record.eventId ?: previous.eventId)
            } else {
                val preservedEventId = when {
                    previous.seq >= LOCAL_SEQ_BASE && previous.eventId != null -> previous.eventId
                    record.eventId != null -> record.eventId
                    else -> previous.eventId
                }
                record.copy(eventId = preservedEventId)
            }
            target[matchIndex] = reconciled
            // Drop any additional stale duplicates matching the same identity.
            var idx = target.lastIndex
            while (idx > matchIndex) {
                if (matches(target[idx])) target.removeAt(idx)
                idx--
            }
        }
    }

    private fun currentRecordsLocked(): List<BotSessionLogRecord> {
        val sessionId = runtime.mainSessionIdentifier()
            ?: return pendingRecords.toList()
        return recordsBySession[sessionId]?.toList() ?: emptyList()
    }

    private fun rebuildLocked() {
        val current = runtime.mainSessionIdentifier()
        if (current != null) {
            ensureSessionLocked(current)
            adoptPendingRecordsLocked(current)
        }
        val order = ArrayList(epochOrder)
        if (current != null && !order.contains(current)) order.add(current)
        val liveId = current ?: order.lastOrNull()
        val epochs = ArrayList<BotSessionEpochProjection>()
        for (sessionId in order) {
            val records = recordsBySession[sessionId]?.toList() ?: emptyList()
            // `session-lifecycle.md` §7: keep an older epoch only when its log
            // is non-empty; the live epoch is always represented.
            if (sessionId != liveId && records.isEmpty()) continue
            epochs += BotSessionEpochProjection(sessionId, records)
        }
        if (pendingRecords.isNotEmpty() && current == null &&
            epochs.none { it.sessionID == DEFAULT_SESSION_ID }
        ) {
            epochs += BotSessionEpochProjection(DEFAULT_SESSION_ID, pendingRecords.toList())
        }
        if (epochs.isEmpty()) {
            epochs += BotSessionEpochProjection(liveId ?: DEFAULT_SESSION_ID, emptyList())
        }
        val uiEvents = readUiEvents()
        history.rebuild(
            botID = botId,
            epochs = epochs,
            uiEvents = uiEvents,
        )
        presentationState.value = currentPresentationLocked()
    }

    private fun currentPresentationLocked(): BotRuntimePresentation = BotRuntimePresentation(
        fishState = if (activeTurnId != null) BotFishLifecycle.THINKING else BotFishLifecycle.IDLE,
        runningTurnID = activeTurnId,
        activity = resolveEffectiveActivityLocked(),
    )

    /**
     * The durable activity is only recomputed on committed events, so the
     * between-event phases (reasoning, text streaming, streaming tool
     * arguments) are layered on top here. A concrete running tool always wins.
     */
    private fun resolveEffectiveActivityLocked(): BotActivity? {
        val base = activity
        if (base?.status == BotActivityStatus.TOOL_RUNNING) return base
        val now = clock()
        val toolName = liveStreamingToolName
        if (!toolName.isNullOrEmpty()) {
            val bare = toolName.substringAfterLast("__").lowercase()
            val kb = liveStreamingToolBytes / 1024
            val (detail, category) = when {
                bare == "xiaozhifirmwarebuild" ->
                    (if (kb > 0) "正在编写固件代码 · $kb KB" else "正在编写固件代码") to
                        BotActivityCategory.WRITING
                bare == "xiaozhifirmwareflash" ->
                    "正在准备写入固件" to BotActivityCategory.RUNNING
                bare == "write" || bare == "edit" || bare == "str_replace_editor" ->
                    (if (kb > 0) "正在编写代码 · $kb KB" else "正在编写代码") to
                        BotActivityCategory.WRITING
                bare == "bash" ->
                    "正在准备命令" to BotActivityCategory.RUNNING
                bare.startsWith("browser_") ->
                    "正在准备操作浏览器" to BotActivityCategory.BROWSING
                bare == "web_search" || bare == "web_fetch" ->
                    "正在准备联网查询" to BotActivityCategory.SEARCHING
                else ->
                    "正在准备操作" to BotActivityCategory.WRITING
            }
            return BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = detail,
                category = category,
                startedAt = liveStreamPhaseStartedAt ?: base?.startedAt ?: now,
            )
        }
        if (liveIsTextStreaming) {
            return BotActivity(
                status = BotActivityStatus.STREAMING,
                detail = "正在回复",
                category = BotActivityCategory.REPLYING,
                startedAt = base?.startedAt ?: now,
            )
        }
        if (liveIsReasoning &&
            (base == null || base.category == BotActivityCategory.THINKING ||
                base.category == BotActivityCategory.REVIEWING)
        ) {
            return BotActivity(
                status = BotActivityStatus.THINKING,
                detail = "正在思考…",
                category = BotActivityCategory.THINKING,
                startedAt = liveStreamPhaseStartedAt ?: base?.startedAt ?: now,
            )
        }
        if (base != null && base.detail.isBlank() && activeTurnId != null) {
            return base.copy(detail = "正在思考…")
        }
        return base
    }

    private fun readUiEvents(): List<BotProjectionEvent> {
        synchronized(storeLock) {
            val head = store.headCommitSeq().toInt()
            if (head == cachedUiEventsCursor) {
                return cachedUiEvents.toList()
            }
            if (head < cachedUiEventsCursor) {
                cachedUiEvents.clear()
                cachedUiEventsCursor = 0
            }
            var after = cachedUiEventsCursor
            var sawErasure = false
            while (true) {
                val page = store.events(after, PAGE_SIZE)
                if (page.isEmpty()) break
                for (event in page) {
                    val seq = event.commitSeq ?: continue
                    if (event.type == "erasure") {
                        sawErasure = true
                    }
                    if (!sawErasure) {
                        runCatching { BotProjectionEvent.fromJson(event.toJson()) }
                            .getOrNull()
                            ?.let { cachedUiEvents += it }
                    }
                    after = seq.toInt()
                }
                if (page.size < PAGE_SIZE) break
            }
            if (sawErasure) {
                cachedUiEvents.clear()
                after = 0
                while (true) {
                    val page = store.events(after, PAGE_SIZE)
                    if (page.isEmpty()) break
                    for (event in page) {
                        val seq = event.commitSeq ?: continue
                        runCatching { BotProjectionEvent.fromJson(event.toJson()) }
                            .getOrNull()
                            ?.let { cachedUiEvents += it }
                        after = seq.toInt()
                    }
                    if (page.size < PAGE_SIZE) break
                }
            }
            cachedUiEventsCursor = after
            return cachedUiEvents.toList()
        }
    }

    private fun buildProcesses(source: List<BotSessionLogRecord>): Map<Int, BotTurnProcess> {
        val result = LinkedHashMap<Int, MutableList<String>>()
        var turn = 0
        for (record in source) {
            when (record.type) {
                "turn/start" -> turn = (record.data["turn"] as? JsonNumber)
                    ?.asLongOrNull()?.toInt() ?: turn
                "tool/call" -> {
                    val name = (record.data["name"] as? JsonString)?.value ?: continue
                    val eventTurn = (record.data["turn"] as? JsonNumber)
                        ?.asLongOrNull()?.toInt() ?: turn
                    if (eventTurn <= 0) continue
                    val names = result.getOrPut(eventTurn) { mutableListOf() }
                    if (name !in names) names += name
                }
            }
        }
        return result.mapValues { (value, names) -> BotTurnProcess(value, names) }
    }

    private fun bumpLocked() {
        revision.value = revision.value + 1
    }

    private fun nextSeqLocked(): Long {
        var maximum = pendingRecords.maxOfOrNull { it.seq } ?: 0L
        for (values in recordsBySession.values) {
            maximum = maxOf(maximum, values.maxOfOrNull { it.seq } ?: 0L)
        }
        localSeq = maxOf(localSeq, maximum + 1L, LOCAL_SEQ_BASE)
        return localSeq++
    }

    private companion object {
        const val DEFAULT_SESSION_ID: String = "main"
        const val RUNTIME_STARTED: String = "runtime.started"
        const val PAGE_SIZE: Int = 500
        const val USER_ACTION_PREFIX: String = "user-action:"

        /** Above any realistic DSH `seq`, below `Long.MAX_VALUE`. */
        const val LOCAL_SEQ_BASE: Long = 1_000_000_000_000L

        /** Cold Worker boot retries; the page keeps the last snapshot meanwhile. */
        val HISTORY_RETRY_DELAYS_MS: LongArray = longArrayOf(250, 500, 1_000, 2_000, 4_000, 8_000, 8_000)

        fun seedLifecycleEvents(
            store: BotDomainStore,
            botId: String,
            storeLock: Any,
        ): List<BotSessionStoredEvent> = synchronized(storeLock) {
            val result = ArrayList<BotSessionStoredEvent>()
            var after = 0
            while (true) {
                val page = store.events(after, PAGE_SIZE)
                if (page.isEmpty()) break
                for (event in page) {
                    val commitSeq = event.commitSeq ?: continue
                    after = commitSeq.toInt()
                    if (event.type != RUNTIME_STARTED) continue
                    if (event.principal.botId != botId) continue
                    val kind = runCatching {
                        BotSessionKind.fromWire(event.principal.kind)
                    }.getOrNull() ?: continue
                    if (kind != BotSessionKind.CHAT) continue
                    val eventData = (event.data as? JsonObject)?.members ?: emptyMap()
                    val sessionId = (eventData["sessionId"] as? JsonString)?.value
                        ?: event.principal.sessionId
                        ?: continue
                    if (sessionId.isEmpty()) continue
                    result += BotSessionStoredEvent(
                        type = event.type,
                        principal = BotSessionPrincipal(
                            botId = event.principal.botId ?: botId,
                            sessionId = sessionId,
                            kind = kind,
                            capabilities = event.principal.capabilities,
                            expiresAt = 0,
                            incarnation = "",
                        ),
                        data = eventData,
                        eventId = event.eventId,
                        time = event.time,
                        commitSeq = commitSeq,
                    )
                }
                if (page.size < PAGE_SIZE) break
            }
            result
        }
    }
}

/** One completed Bot turn with visible reply text, for the turn-reply notification source. */
data class BotTurnReply(
    val botId: String,
    val sessionId: String,
    val turn: Long,
    val text: String,
    /** Seq of the chosen `assistant/message`; the row id is `e-<sessionId>-<rowSeq>`. */
    val rowSeq: Long,
    val at: Long,
)
