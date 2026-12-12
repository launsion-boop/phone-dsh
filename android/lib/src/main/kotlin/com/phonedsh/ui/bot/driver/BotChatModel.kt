// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.driver

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.attachments.BotAttachment
import com.phonedsh.bot.fish.BotFishLifecycle
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.rows.BotActionResult
import com.phonedsh.bot.rows.BotApprovalDecision
import com.phonedsh.bot.rows.BotRow
import com.phonedsh.bot.rows.BotRowBatch
import com.phonedsh.bot.rows.BotRowBody
import com.phonedsh.bot.rows.BotRowBodyType
import com.phonedsh.bot.rows.BotRowKind
import com.phonedsh.bot.rows.BotRowProvenance
import com.phonedsh.bot.rows.BotUserAction
import com.phonedsh.bot.rows.BotUserActionKind
import com.phonedsh.bot.rows.eventIDOrNull
import com.phonedsh.bot.rows.reasonOrNull
import com.phonedsh.ui.bot.state.BotActionKeys
import com.phonedsh.ui.bot.state.BotActionState
import com.phonedsh.ui.bot.state.BotActionStateMachine
import com.phonedsh.ui.bot.state.BotActivity
import com.phonedsh.ui.bot.state.BotActivityCategory
import com.phonedsh.ui.bot.state.BotActivityLine
import com.phonedsh.ui.bot.state.BotActivityLineState
import com.phonedsh.ui.bot.state.BotActivityPhrases
import com.phonedsh.ui.bot.state.BotActivityStatus
import com.phonedsh.ui.bot.state.BotCardSettlement
import com.phonedsh.ui.bot.state.BotChecklistProgress
import com.phonedsh.ui.bot.state.BotHeaderPresence
import com.phonedsh.ui.bot.state.BotLiveTurn
import com.phonedsh.ui.bot.state.BotRuntimePresentation
import com.phonedsh.ui.bot.state.BotStreamingState
import com.phonedsh.ui.bot.state.BotTimers
import com.phonedsh.ui.bot.state.BotTranscriptState
import com.phonedsh.ui.bot.state.BotUiContext
import com.phonedsh.ui.bot.state.BotUiState
import com.phonedsh.ui.bot.state.BotRowDerivation
import com.phonedsh.ui.bot.state.BotUiStateDerivation
import com.phonedsh.ui.bot.state.BotUiStateInput
import com.phonedsh.ui.bot.state.BotUICardContent
import com.phonedsh.ui.bot.state.BotUIRendering
import com.phonedsh.ui.bot.state.BotUIRowCodec
import com.phonedsh.ui.bot.state.BotUiStrings
import com.phonedsh.ui.bot.state.BotUIHistoryPage
import com.phonedsh.ui.bot.state.JsonSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/** One file picked in the composer, before the `chat` action is performed. */
public data class BotDraftAttachment(
    public val id: String,
    public val attachment: BotAttachment,
    public val sourceUri: String? = null,
) {
    public companion object {
        /** A draft chip built from a fixture attachment (previews/tests). */
        public fun fixture(attachment: BotAttachment): BotDraftAttachment =
            BotDraftAttachment(id = attachment.path.ifEmpty { attachment.name }, attachment = attachment)
    }
}

/** Android picker URIs stay in the local draft until the Worker confirms its import. */
public interface BotDraftImporter {
    public suspend fun importDraft(messageID: String, files: List<BotDraftAttachment>): BotDraftImportResult
}

public data class BotDraftImportResult(val files: List<BotAttachment>, val errors: List<String>)

/** One segment of the running turn (`BotLiveTurn.Segment`). */
public sealed interface BotLiveSegment {
    /** Committed assistant text of this turn. */
    public data class Text(public val text: String) : BotLiveSegment

    /** Tool call ids, in arrival order; never rendered in the transcript. */
    public data class Tools(public val callIDs: List<String>) : BotLiveSegment
}

/**
 * The running main-chat turn, rebuilt from live frames in arrival order
 * (`BotLiveTurn.swift:97-159`). Tool rows are kept only so the durable
 * projection can catch up; the transcript draws text and the activity line.
 */
public data class BotLiveChatTurn(
    public val turn: Int? = null,
    public val startedAt: Long? = null,
    public val segments: List<BotLiveSegment> = emptyList(),
    public val buffer: String = "",
    public val toolNames: List<String> = emptyList(),
    public val ended: Boolean = false,
    public val pollsSinceEnd: Int = 0,
    /**
     * When this turn's first answer text appeared in the durable event clock
     * (`BotRow.createdAt`). Durable rows the turn created after the answer — a
     * closing `show_next_steps`/`ask_user` card — render below the live text;
     * rows created before it (the approval that prompted the explanation)
     * stay above. Filled from the first committed `assistant/message` event.
     */
    public val textStartedAt: Long? = null,
) {
    /** Applies one DSH event to the display-order projection. */
    public fun apply(event: JsonObject): BotLiveChatTurn {
        val type = JsonSupport.string(event["type"]) ?: return this
        val data = (event["data"] as? JsonObject)?.members ?: emptyMap()
        val eventTurn = JsonSupport.long(data["turn"])?.toInt() ?: turn
        var next = copy(turn = eventTurn, toolNames = toolNames)
        when (type) {
            "turn/start" -> next = next.copy(
                startedAt = JsonSupport.long(event["time"])?.times(1000),
            )
            "step/start" -> next = next.copy(buffer = "")
            "assistant/message" -> {
                val content = ((data["message"] as? JsonObject)?.members?.get("content")
                    as? JsonArray)?.values ?: emptyList()
                val text = content.mapNotNull { block ->
                    val members = (block as? JsonObject)?.members ?: return@mapNotNull null
                    if (JsonSupport.string(members["type"]) == "text") {
                        JsonSupport.string(members["text"])
                    } else {
                        null
                    }
                }.joinToString("")
                if (text.trim().isNotEmpty()) {
                    // The durable event clock is authoritative and is the same
                    // clock as `BotRow.createdAt`; a later message must not
                    // move a card that is already placed.
                    val firstText = next.segments.none { it is BotLiveSegment.Text }
                    if (firstText) {
                        JsonSupport.long(event["time"])?.let { time ->
                            next = next.copy(textStartedAt = time)
                        }
                    }
                    next = next.copy(segments = next.segments + BotLiveSegment.Text(text))
                }
                next = next.copy(buffer = "")
            }
            "tool/call" -> {
                next = next.copy(buffer = "")
                val callID = JsonSupport.string(data["callId"])
                val name = JsonSupport.string(data["name"])
                if (!name.isNullOrEmpty()) {
                    val names = if (name in toolNames) toolNames else toolNames + name
                    next = next.copy(toolNames = names)
                }
                if (!callID.isNullOrEmpty()) {
                    val last = next.segments.lastOrNull()
                    next = if (last is BotLiveSegment.Tools) {
                        next.copy(
                            segments = next.segments.dropLast(1) +
                                BotLiveSegment.Tools(last.callIDs + callID),
                        )
                    } else {
                        next.copy(segments = next.segments + BotLiveSegment.Tools(listOf(callID)))
                    }
                }
            }
            "tool/result" -> {
                next = next.copy(buffer = "")
            }
            "turn/end" -> {
                next = if (next.buffer.trim().isNotEmpty()) {
                    next.copy(segments = next.segments + BotLiveSegment.Text(next.buffer))
                } else {
                    next
                }
                next = next.copy(buffer = "", ended = true)
            }
        }
        return next
    }
}

/**
 * Everything the stateless [com.phonedsh.ui.bot.page.chat.BotChatPage] draws.
 * The model is the only owner of the view-local state described by
 * `spec/ui/v1/bot/ui-state.md` §4; this value is derived, never mutated by the
 * page.
 */
public data class BotChatSnapshot(
    public val context: BotUiContext,
    public val botName: String,
    public val isMainBot: Boolean,
    public val appearance: BotFishAppearance,
    /** The transcript rows after `visibleRows`/`displayRows`, in order. */
    public val rows: List<BotRow>,
    /**
     * How many [rows] precede the live turn's text. `rows.size` keeps the live
     * text after every row (no answer yet). A closing question/steps card has
     * a later `createdAt`, so it renders below the answer instead of jumping
     * above it while the turn is live.
     */
    public val liveInsertIndex: Int = rows.size,
    public val settlements: Map<String, BotCardSettlement>,
    public val mutedCardIDs: Set<String>,
    public val checklistProgress: Map<String, BotChecklistProgress>,
    public val actionStates: Map<String, BotActionState>,
    public val pendingApprovalCount: Int,
    public val needsAttentionCount: Int,
    public val followingCount: Int,
    public val presence: BotHeaderPresence,
    public val fishState: BotFishLifecycle,
    public val reaction: com.phonedsh.ui.bot.state.BotFishReaction?,
    public val activityLine: BotActivityLine,
    public val live: BotLiveChatTurn?,
    public val streamingText: String?,
    public val loadingHistory: Boolean,
    public val hasMoreHistory: Boolean,
    public val runtimeNotice: String?,
    public val deepLinkError: String?,
    public val draft: String,
    public val draftAttachments: List<BotDraftAttachment>,
    public val attachmentNotice: String?,
    public val runningTurnID: String?,
    public val awaitingTurn: Boolean,
    public val scrollRequestID: String?,
    public val importingAttachments: Boolean = false,
    /** True while a cold Bot driver is still loading its initial local history (suppresses empty-state flash). */
    public val awaitingInitialHistory: Boolean = false,
    /** Shown when an interactive send is blocked because no usable model provider is configured. */
    public val modelProviderPrompt: BotModelProviderPrompt? = null,
) {
    /** True when the message area has no visible messages yet (`bot.chat.empty`). */
    public val isEmpty: Boolean
        get() {
            if (awaitingInitialHistory) return false
            if (rows.isNotEmpty()) return false
            if (streamingText?.isNotBlank() == true) return false
            val currentLive = live ?: return true
            if (currentLive.buffer.isNotBlank()) return false
            return currentLive.segments.none { segment ->
                segment is BotLiveSegment.Text && segment.text.isNotBlank()
            }
        }
}

/** What a checklist card sends back as one normal `chat` message. */
private data class ChecklistSend(
    val rowID: String,
    val done: Int,
    val total: Int,
)

/**
 * The page-side state holder of the Bot chat (`BotChatModel.swift`).
 *
 * The durable projection is reached only through [BotChatDriver]. Every derived
 * value comes from `com.phonedsh.ui.bot.state` (P09): `BotTranscriptState` for
 * batch application, `BotActionStateMachine` for the UI-2 action rules,
 * `BotUiStateDerivation` for rows/cards/settlement/counts/header, and
 * `BotActivityLineState`/`BotFishProjection` for the line and the fish.
 *
 * @param clock the event clock in epoch milliseconds; tests pass a pinned
 *   clock and call [tick] instead of waiting on wall time.
 * @param scope the page's coroutine scope; the page closes it in `DisposableEffect`.
 */
public class BotChatModel(
    public val context: BotUiContext,
    private val driver: BotChatDriver? = null,
    initialRows: List<BotRow> = emptyList(),
    private val fixtureHistory: List<BotRow> = emptyList(),
    private val fixtureActions: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    botName: String = context.botName,
    appearance: BotFishAppearance = BotFishAppearance.CLASSIC,
    isMainBot: Boolean = false,
    private val modelProviderPromptProvider: (() -> BotModelProviderPrompt?)? = null,
) {
    private val seededRows: List<BotRow> = if (initialRows.isNotEmpty()) {
        initialRows
    } else {
        driver?.cachedRowsSnapshot().orEmpty()
    }
    private var transcript: BotTranscriptState = BotTranscriptState(
        rows = seededRows.sortedBy { it.seq },
        hasMoreHistory = driver != null || fixtureHistory.isNotEmpty(),
    )
    private var receivedInitialBatch: Boolean =
        driver == null || driver.initialHistoryLoaded || seededRows.isNotEmpty()
    private var loadingHistory: Boolean = false
    private var actionMachine: BotActionStateMachine = BotActionStateMachine()
    private val checklistProgress: MutableMap<String, BotChecklistProgress> = LinkedHashMap()
    private var runtimePresentation: BotRuntimePresentation = BotRuntimePresentation()
    private var livePresentation: BotRuntimePresentation? = null
    /**
     * The last failed watch/presentation poll message. Diagnostics only — the
     * header line is the static [BotUiStrings.REALTIME_DEGRADED] banner, never
     * the raw error (`ui-state.md` §3.6).
     */
    private var lastFeedError: String? = null
    private var live: BotLiveChatTurn? = null
    private var pendingDelta: String = ""
    private var streamingText: String? = null
    private var runningTurnID: String? = null
    private var sawDurableRunningTurn: Boolean = false
    private var awaitingTurn: Boolean = false
    private var lineSuppressed: Boolean = false
    private var idleSleeping: Boolean = false
    private var reaction: com.phonedsh.ui.bot.state.BotFishReaction? = null
    private var deepLinkError: String? = null
    private var modelProviderPrompt: BotModelProviderPrompt? = null
    private var draft: String = ""
    private val draftAttachments: MutableList<BotDraftAttachment> = mutableListOf()
    private var attachmentNotice: String? = null
    private var importJob: Job? = null
    private var importingAttachments = false
    private var scrollRequestID: String? = null
    private var botName: String = botName
    private var appearance: BotFishAppearance = appearance
    private var isMainBot: Boolean = isMainBot
    private var pageActive: Boolean = true
    private var nowMs: Long = clock()
    private var sequence: Long = initialRows.maxOfOrNull { it.seq } ?: 0L
    private val lineState: BotActivityLineState = BotActivityLineState()
    private var lastLoggedActivityKey: String = ""
    private var activeLiveSetStatus: String? = null
    private var rowDerivationCache: BotRowDerivation? = null
    private var derivedCacheKey: DerivedCacheKey? = null
    private val cancelledTurnIDs: MutableSet<String> = mutableSetOf()
    private val endedTurnIDs: MutableSet<String> = mutableSetOf()

    /**
     * Cache key for one [BotRowDerivation]. Every member is either an
     * identity-stable reference (replaced only when the underlying list/map is
     * rebuilt) or a value that changes exactly when the derived rows can.
     */
    private data class DerivedCacheKey(
        val rows: List<BotRow>,
        val liveTurn: BotLiveTurn?,
        val actionStates: Map<String, BotActionState>,
        val dismissedCardIDs: Set<String>,
        val autoDeclinedApprovalIDs: Set<String>,
        val answeredOptionIDs: Map<String, String>,
        val checklistProgress: Map<String, BotChecklistProgress>,
        val inputFollowingCount: Int?,
    )
    private val fixtureResults: MutableMap<String, String> = LinkedHashMap()
    private var fixtureAccepted: Int = 0
    private var pendingChecklist: ChecklistSend? = null
    private var watchJob: Job? = null
    private var presentationJob: Job? = null
    private var liveJob: Job? = null
    private var deltaFlush: Job? = null
    private var noticeExpiry: Job? = null
    private var awaitingTimeout: Job? = null
    private var sleepJob: Job? = null

    private val mutableState: MutableStateFlow<BotChatSnapshot> =
        MutableStateFlow(buildSnapshot(nowMs))
    private val _state: StateFlow<BotChatSnapshot> = mutableState.asStateFlow()

    /** The one value the page reads; a new value after every change. */
    public val state: StateFlow<BotChatSnapshot> get() = _state

    /** The batch cursor the next `watch` starts from. */
    public val watchCursor: Long get() = transcript.watchCursor

    /** The row-id anchor the next history page ends before. */
    public val historyCursor: String? get() = transcript.historyCursor

    /** Starts the three driver flows if a driver exists and the page is active. */
    public fun start() {
        val source = driver ?: return
        if (!pageActive) return
        if (watchJob?.isActive != true) launchWatchLoop(source)
        if (presentationJob?.isActive != true) {
            presentationJob = scope.launch {
                try {
                    source.presentation().collect { presentation ->
                        applyDurablePresentation(presentation)
                        tick()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // The user line is the static degraded banner (§3.6); the
                    // reason stays diagnostic-only, like the reference's
                    // `lastFeedError`.
                    lastFeedError = error.message ?: error.toString()
                    setRuntimeNotice(BotUiStrings.REALTIME_DEGRADED)
                    tick()
                }
            }
        }
        if (liveJob?.isActive != true) {
            liveJob = scope.launch {
                source.liveFrames().collect { frame ->
                    if (pageActive) receive(frame)
                }
            }
        }
    }

    /**
     * The watch loop: apply one batch, then read the finished-turn processes.
     * A failed subscription reports the header problem and retries at the
     * frozen poll interval while the page stays active (`BotChatModel.swift:914-936`).
     */
    private fun launchWatchLoop(source: BotChatDriver) {
        watchJob = scope.launch {
            while (pageActive) {
                var failed = false
                try {
                    source.watch(transcript.watchCursor).collect { batch ->
                        applyBatch(batch)
                        if (source.initialHistoryLoaded || transcript.rows.isNotEmpty()) {
                            receivedInitialBatch = true
                        }
                        settleLive()
                        tick()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failed = true
                    lastFeedError = error.message ?: error.toString()
                    setRuntimeNotice(BotUiStrings.REALTIME_DEGRADED)
                    tick()
                }
                if (!failed || !pageActive) return@launch
                delay(BotTimers.WATCH_POLL)
            }
        }
    }

    /** Pauses/resumes the page (`ui-state.md` §4.11). */
    public fun setPageActive(active: Boolean) {
        if (pageActive == active) return
        pageActive = active
        if (active) {
            start()
            refreshModelProviderPrompt()
            if (transcript.runtimeNotice != null) armNoticeExpiry()
            if (awaitingTurn) markAwaitingTurn()
            scheduleIdleSleep()
            tick()
            return
        }
        watchJob?.cancel()
        watchJob = null
        presentationJob?.cancel()
        presentationJob = null
        liveJob?.cancel()
        liveJob = null
        deltaFlush?.cancel()
        deltaFlush = null
        noticeExpiry?.cancel()
        noticeExpiry = null
        awaitingTimeout?.cancel()
        awaitingTimeout = null
        sleepJob?.cancel()
        sleepJob = null
        pendingDelta = ""
        streamingText = null
        live = null
        livePresentation = null
        sawDurableRunningTurn = false
        reaction = null
        tick()
    }

    /** Mirrors the profile center's name/appearance into the page. */
    public fun updateProfile(name: String, appearance: BotFishAppearance) {
        botName = name
        this.appearance = appearance
        tick()
    }

    public fun setMainBot(isMain: Boolean) {
        if (isMainBot == isMain) return
        isMainBot = isMain
        tick()
    }

    /** The composer's draft text. */
    public fun setDraft(text: String) {
        if (draft == text) return
        draft = text
        noteInteraction()
        tick()
    }

    /** Adds one already-readable attachment chip to the draft. */
    public fun addDraftAttachment(attachment: BotAttachment): Boolean {
        if (draftAttachments.size >= com.phonedsh.bot.attachments.BotAttachmentPolicy.MAX_COUNT) {
            return false
        }
        draftAttachments.add(BotDraftAttachment.fixture(attachment))
        attachmentNotice = null
        noteInteraction()
        tick()
        return true
    }

    public fun acceptPickedAttachments(files: List<BotDraftAttachment>, errors: List<String>) {
        val room = (com.phonedsh.bot.attachments.BotAttachmentPolicy.MAX_COUNT - draftAttachments.size).coerceAtLeast(0)
        draftAttachments.addAll(files.take(room))
        attachmentNotice = (errors + if (files.size > room) listOf("每条消息最多 10 个附件。") else emptyList())
            .joinToString("\n").ifEmpty { null }
        noteInteraction()
        tick()
    }

    public fun removeDraftAttachment(index: Int) {
        if (index !in draftAttachments.indices) return
        draftAttachments.removeAt(index)
        noteInteraction()
        tick()
    }

    public fun dismissAttachmentNotice() {
        attachmentNotice = null
        tick()
    }

    /**
     * Any touch, keystroke or send wakes an idle fish and restarts the
     * 60-second sleep clock (`BotChatModel.swift:772-783`).
     */
    public fun noteInteraction() {
        if (idleSleeping) idleSleeping = false
        if (runningTurnID == null && live == null) {
            scheduleIdleSleep(reset = true)
        } else {
            sleepJob?.cancel()
            sleepJob = null
        }
        tick()
    }

    /**
     * Checks model provider readiness before sending an interactive user message.
     * Returns `false` and publishes [modelProviderPrompt] when no usable provider
     * is configured (preserving draft and attachments); clears any stale prompt
     * and returns `true` when ready.
     */
    public fun ensureModelProviderReadyForSend(): Boolean {
        val prompt = modelProviderPromptProvider?.invoke()
        if (prompt != null) {
            modelProviderPrompt = prompt
            tick()
            return false
        }
        if (modelProviderPrompt != null) {
            modelProviderPrompt = null
            tick()
        }
        return true
    }

    /** Dismisses an active provider-setup prompt without clearing the draft. */
    public fun dismissModelProviderPrompt() {
        if (modelProviderPrompt == null) return
        modelProviderPrompt = null
        tick()
    }

    /**
     * Re-evaluates an already visible provider prompt after settings or account
     * changes. Never flashes a prompt passively before a send attempt.
     */
    public fun refreshModelProviderPrompt() {
        if (modelProviderPrompt == null) return
        val next = modelProviderPromptProvider?.invoke()
        if (next != modelProviderPrompt) {
            modelProviderPrompt = next
            tick()
        }
    }

    /** Sends the current draft and attachments as one `chat` action. */
    public fun send() {
        if (importingAttachments) return
        val picked = draftAttachments.toList()
        if (picked.none { it.sourceUri != null }) {
            send(draft, picked.map { it.attachment })
            return
        }
        if (draft.trim().isEmpty() && picked.isEmpty()) return
        if (!ensureModelProviderReadyForSend()) return
        val importer = driver as? BotDraftImporter ?: return
        noteInteraction()
        clearRuntimeNotice()
        val text = draft
        val nonce = UUID.randomUUID().toString()
        draft = ""
        draftAttachments.clear()
        attachmentNotice = null
        importingAttachments = true
        tick()
        importJob = scope.launch {
            try {
                val result = try {
                    importer.importDraft(nonce, picked)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    BotDraftImportResult(emptyList(), picked.map { "附件「${it.attachment.name}」未附加：工作区未确认导入。" })
                }
                if (text.isNotBlank() || result.files.isNotEmpty()) dispatchMessage(text.trim(), result.files, nonce)
                attachmentNotice = result.errors.joinToString("\n").ifEmpty { null }
            } finally {
                importingAttachments = false
                tick()
            }
        }
    }

    /**
     * Appends the local optimistic row, auto-denies every still-pending
     * approval, then performs the single `chat` action.
     */
    public fun send(text: String, attachments: List<BotAttachment> = emptyList()) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        if (!ensureModelProviderReadyForSend()) return
        noteInteraction()
        clearRuntimeNotice()
        draft = ""
        draftAttachments.clear()
        attachmentNotice = null
        dispatchMessage(trimmed, attachments, UUID.randomUUID().toString())
    }

    private fun dispatchMessage(trimmed: String, attachments: List<BotAttachment>, nonce: String) {
        val localID = "${BotTranscriptState.LOCAL_PREFIX}$nonce"
        val rows = LinkedHashMap<String, JsonValue>()
        rows["text"] = JsonString(trimmed)
        if (attachments.isNotEmpty()) {
            rows["attachments"] = JsonArray(attachments.map { it.toJson() })
        }
        sequence += 1
        val local = BotRow(
            id = localID,
            botID = context.botID,
            seq = sequence,
            updatedSeq = sequence,
            kind = BotRowKind.SEND_MESSAGE,
            role = "user",
            body = BotRowBody(
                type = BotRowBodyType.TEXT,
                additionalProperties = rows,
            ),
            provenance = BotRowProvenance(
                eventIDs = listOf("local:$nonce"),
                trust = BotRowProvenance.OWNER_DIRECT,
                tainted = false,
            ),
            streaming = false,
            createdAt = clock(),
            chatActionNonce = nonce,
        )
        upsertRow(local)

        val awaiting = actionMachine.awaitingApprovals(rowsOf(transcript))
        val autoDeclines = awaiting.filter { approvalAction(it, BotApprovalDecision.DENY) != null }
        actionMachine = actionMachine.markAwaitingApprovalsPending(rowsOf(transcript))

        if (runningTurnID == null) markAwaitingTurn()
        if (driver == null && fixtureActions && runningTurnID == null) beginTurn("fixture-turn")
        val checklist = pendingChecklist

        scope.launch {
            for (row in autoDeclines) autoDecline(row)
            performChat(
                nonce = nonce,
                text = trimmed,
                attachments = attachments,
                localID = localID,
                checklist = checklist,
            )
        }
        tick()
    }

    /** Sends a checklist's checked result as a normal chat message. */
    public fun sendChecklist(rowID: String, done: Int, total: Int, message: String) {
        if (message.trim().isEmpty()) return
        val progress = checklistProgress[rowID]
        if (progress?.sent == true || progress?.sending == true) return
        if (!ensureModelProviderReadyForSend()) return
        checklistProgress[rowID] = BotChecklistProgress(done, total, sending = true, sent = false)
        pendingChecklist = ChecklistSend(rowID, done, total)
        send(text = message)
        tick()
    }

    /** Records a checklist's local toggles so a skipped card shows its count. */
    public fun noteChecklistProgress(rowID: String, done: Int, total: Int) {
        val progress = checklistProgress[rowID]
        if (progress?.sent == true || progress?.sending == true) return
        checklistProgress[rowID] = BotChecklistProgress(done, total, sending = false, sent = false)
        tick()
    }

    /** `cardAnswer`: a second tap while pending/accepted is ignored. */
    public fun answer(rowID: String, optionID: String) {
        val row = rowsOf(transcript).firstOrNull { it.id == rowID } ?: return
        val next = actionMachine.beginAnswer(row, optionID, mutedCardIDs()) ?: return
        actionMachine = next
        val action = BotUserAction(
            nonce = UUID.randomUUID().toString(),
            botID = row.botID,
            kind = BotUserActionKind.CARD_ANSWER,
            cardID = row.id,
            optionID = optionID,
        )
        scope.launch { perform(action, BotActionKeys.card(row.id), localRowID = null) }
    }

    /** `cardDismiss`; UI-2 makes a failed dismiss retryable. */
    public fun dismiss(rowID: String) {
        val row = rowsOf(transcript).firstOrNull { it.id == rowID } ?: return
        val next = actionMachine.beginDismiss(row, mutedCardIDs()) ?: return
        actionMachine = next
        val action = BotUserAction(
            nonce = UUID.randomUUID().toString(),
            botID = row.botID,
            kind = BotUserActionKind.CARD_DISMISS,
            cardID = row.id,
        )
        scope.launch { perform(action, BotActionKeys.dismiss(row.id), localRowID = null) }
    }

    /** `approval`: allow once / always / deny. */
    public fun decide(rowID: String, decision: BotApprovalDecision) {
        val row = rowsOf(transcript).firstOrNull { it.id == rowID } ?: return
        val next = actionMachine.beginApproval(row) ?: return
        val action = approvalAction(row, decision) ?: return
        actionMachine = next
        scope.launch { perform(action, BotActionKeys.approval(row.id), localRowID = null) }
    }

    /**
     * Stops the running turn and hides the line while the live text stays.
     *
     * `runningTurnID` can be null while a live turn is still settling (the
     * durable presentation already flipped to idle). Derive the id from `live`
     * so a stop in that window still cancels the Worker turn instead of
     * leaving the UI wedged in `TOOL_RUNNING`.
     */
    public fun stop() {
        val wasAwaiting = awaitingTurn
        clearAwaitingTurn()
        lineSuppressed = true
        val liveTurnID = live?.turn?.let { "turn-$it" }
        val turnID = runningTurnID ?: liveTurnID
        if (turnID != null) {
            cancelledTurnIDs.add(turnID)
        }
        if (live != null && live?.ended == false) {
            live = live?.copy(ended = true)
        }
        runningTurnID = null
        livePresentation = null
        pendingDelta = ""
        streamingText = null
        deltaFlush?.cancel()
        deltaFlush = null
        scheduleIdleSleep(reset = true)
        if (turnID != null || wasAwaiting || live != null) {
            scope.launch { driver?.stopCurrentTurn(turnID) }
        }
        tick()
    }

    /** Marks a turn started (the host's `turn/start`). */
    public fun beginTurn(turnID: String) {
        clearAwaitingTurn()
        lineSuppressed = false
        cancelledTurnIDs.remove(turnID)
        endedTurnIDs.remove(turnID)
        runningTurnID = turnID
        streamingText = null
        sleepJob?.cancel()
        sleepJob = null
        idleSleeping = false
        tick()
    }

    /** Loads one older history page before the current anchor. */
    public fun loadHistory() {
        if (!transcript.hasMoreHistory || loadingHistory) return
        loadingHistory = true
        tick()
        scope.launch {
            try {
                val page: BotUIHistoryPage = when {
                    driver != null -> {
                        val anchor = transcript.historyCursor
                            ?: rowsOf(transcript).firstOrNull {
                                !it.id.startsWith(BotTranscriptState.LOCAL_PREFIX)
                            }?.id
                        driver.history(anchor, BotTranscriptState.HISTORY_PAGE_SIZE)
                    }
                    fixtureActions || fixtureHistory.isNotEmpty() -> {
                        val page = fixtureHistory.take(BotTranscriptState.HISTORY_PAGE_SIZE)
                        BotUIHistoryPage(page, page.firstOrNull()?.id, false)
                    }
                    else -> throw IllegalStateException(BotUiStrings.ERROR_RUNTIMEUNAVAILABLE)
                }
                val noticeBefore = transcript.runtimeNotice
                transcript = transcript.apply(
                    BotRowBatch(
                        rows = page.rows,
                        deletes = emptyList(),
                        cursor = transcript.watchCursor,
                        reset = false,
                    ),
                )
                transcript = transcript.copy(
                    rows = transcript.rows.sortedBy { it.seq },
                    runtimeNotice = noticeBefore,
                    historyCursor = page.nextCursor,
                    hasMoreHistory = page.hasMore,
                )
            } catch (error: Exception) {
                setRuntimeNotice(
                    BotUiStrings.format("error.historyFailed", "error" to
                        (error.message ?: error.toString())),
                )
            } finally {
                loadingHistory = false
                tick()
            }
        }
    }

    /** Resolves a row deep link; a routine link is the host hub's destination. */
    public fun openDeepLink(botID: String, rowID: String): Boolean {
        if (botID != context.botID || rowsOf(transcript).none { it.id == rowID }) {
            deepLinkError = BotUiStrings.CHAT_DEEPLINK_UNAVAILABLE
            tick()
            return false
        }
        deepLinkError = null
        scrollRequestID = rowID
        tick()
        return true
    }

    public fun consumeScrollRequest() {
        if (scrollRequestID == null) return
        scrollRequestID = null
        tick()
    }

    public fun dismissDeepLinkError() {
        deepLinkError = null
        tick()
    }

    /** Reports a host/live/history/action failure on the header problem line. */
    public fun showProblem(text: String) {
        setRuntimeNotice(text)
        tick()
    }

    /** Clears the view-local problem text (the next send does this too). */
    public fun dismissProblem() {
        clearRuntimeNotice()
        tick()
    }

    /** Applies the durable presentation (page open and every watch poll). */
    public fun applyPresentation(presentation: BotRuntimePresentation) {
        applyDurablePresentation(presentation)
        tick()
    }

    /** Advances the activity-line clock (rotation, pending switch, minute suffix). */
    public fun tick(now: Long = clock()) {
        nowMs = now
        lineState.tick(now)
        mutableState.value = buildSnapshot(now)
    }

    /** Cancels every model job. The page calls this in `DisposableEffect`. */
    public fun close() {
        importJob?.cancel()
        watchJob?.cancel()
        presentationJob?.cancel()
        liveJob?.cancel()
        deltaFlush?.cancel()
        noticeExpiry?.cancel()
        awaitingTimeout?.cancel()
        sleepJob?.cancel()
    }

    // --------------------------------------------------------------- projection

    private fun buildSnapshot(now: Long): BotChatSnapshot {
        val currentRows = rowsOf(transcript)
        val checklist = checklistProgress.toMap()
        val liveTurn = live?.let { BotLiveTurn(it.turn, it.ended) }
        val currentActionStates = actionMachine.states
        val currentDismissed = actionMachine.dismissedCardIDs
        val currentAutoDeclined = actionMachine.autoDeclinedApprovalIDs
        val currentAnswered = actionMachine.answeredOptionIDs
        val input = BotUiStateInput(
            context = BotUiContext(context.botID, botName, context.followingCount),
            rows = currentRows,
            actionStates = currentActionStates,
            dismissedCardIDs = currentDismissed,
            autoDeclinedApprovalIDs = currentAutoDeclined,
            answeredOptionIDs = currentAnswered,
            checklistProgress = checklist,
            runtimePresentation = runtimePresentation,
            livePresentation = livePresentation,
            live = liveTurn,
            runningTurnID = runningTurnID,
            awaitingTurn = awaitingTurn,
            lineSuppressed = lineSuppressed,
            idleSleeping = idleSleeping,
            streaming = BotStreamingState(
                pendingDelta = pendingDelta,
                streamingText = streamingText,
                liveBuffer = live?.buffer ?: "",
            ),
            running = runningTurnID != null || live != null,
            problem = transcript.runtimeNotice,
            now = now,
        )
        // Row/settlement/count derivation is the expensive part of a snapshot and it
        // cannot change unless one of these members changes; a token delta or the
        // activity-line clock must not recompute it.
        val cacheKey = DerivedCacheKey(
            rows = currentRows,
            liveTurn = liveTurn,
            actionStates = currentActionStates,
            dismissedCardIDs = currentDismissed,
            autoDeclinedApprovalIDs = currentAutoDeclined,
            answeredOptionIDs = currentAnswered,
            checklistProgress = checklist,
            inputFollowingCount = context.followingCount,
        )
        // Only the row half is cached: the header, activity line, fish state and
        // drawer status read the problem text, presentations and clock, so they
        // are derived fresh for every snapshot.
        val cachedRows = rowDerivationCache?.takeIf { derivedCacheKey == cacheKey }
        val rowDerivation = cachedRows ?: BotUiStateDerivation.deriveRows(input).also {
            rowDerivationCache = it
            derivedCacheKey = cacheKey
        }
        val derived = BotUiStateDerivation.derive(input, rowDerivation)
        lineState.receive(derived.header.line, now)
        val hasLiveText = live?.buffer?.isNotEmpty() == true || pendingDelta.isNotEmpty()
        val activityKey = "${derived.header.line?.status}|${derived.header.line?.category}|" +
            "${lineState.text}|running=${runningTurnID != null}|live=${live != null}|streaming=$hasLiveText"
        if (activityKey != lastLoggedActivityKey) {
            lastLoggedActivityKey = activityKey
            runCatching {
                android.util.Log.i("PdshActivity", "bot=${context.botID} $activityKey")
            }
        }
        val visible = BotUiStateDerivation.visibleRows(currentRows).associateBy { it.id }
        val displayRows = derived.displayRowIDs.mapNotNull { visible[it] }
        return BotChatSnapshot(
            context = context.copy(botName = botName),
            botName = botName,
            isMainBot = isMainBot,
            appearance = appearance,
            rows = displayRows,
            liveInsertIndex = BotUiStateDerivation.liveInsertIndex(displayRows, live?.textStartedAt),
            settlements = derived.settlements.associate { it.rowID to it.settlement },
            mutedCardIDs = derived.mutedCardIDs.toSet(),
            checklistProgress = checklist,
            actionStates = currentActionStates,
            pendingApprovalCount = derived.pendingApprovalCount,
            needsAttentionCount = derived.needsAttentionCount,
            followingCount = derived.followingCount,
            presence = derived.header,
            fishState = derived.fishState,
            reaction = reaction,
            activityLine = BotActivityLine(lineState.text, lineState.nextDeadline),
            live = live,
            streamingText = streamingText,
            loadingHistory = loadingHistory,
            hasMoreHistory = transcript.hasMoreHistory,
            runtimeNotice = transcript.runtimeNotice,
            deepLinkError = deepLinkError,
            draft = draft,
            draftAttachments = draftAttachments.toList(),
            importingAttachments = importingAttachments,
            awaitingInitialHistory = !receivedInitialBatch && displayRows.isEmpty() &&
                !(driver?.initialHistoryLoaded ?: true),
            attachmentNotice = attachmentNotice,
            runningTurnID = runningTurnID,
            awaitingTurn = awaitingTurn,
            scrollRequestID = scrollRequestID,
            modelProviderPrompt = modelProviderPrompt,
        )
    }

    private fun rowsOf(state: BotTranscriptState): List<BotRow> = state.rows

    private fun mutedCardIDs(): Set<String> = com.phonedsh.ui.bot.state.BotMutedCards.ids(
        BotUiStateDerivation.visibleRows(rowsOf(transcript)),
        actionMachine.states,
        checklistProgress,
    ).toSet()

    private fun upsertRow(row: BotRow) {
        transcript = transcript.copy(rows = transcript.rows + row)
    }

    private fun replaceRow(rowID: String, transform: (BotRow) -> BotRow) {
        transcript = transcript.copy(
            rows = transcript.rows.map { if (it.id == rowID) transform(it) else it },
        )
    }

    // -------------------------------------------------------------- driver apply

    /** Applies one watch batch in the frozen `BotTranscriptState` order. */
    private fun applyBatch(batch: BotRowBatch) {
        // A reset batch renumbers history from scratch; ids from the discarded
        // window must not suppress the rows that replace them.
        if (batch.reset) {
            endedTurnIDs.clear()
        }
        val noticeBefore = transcript.runtimeNotice
        transcript = transcript.apply(batch)
        sequence = maxOf(sequence, transcript.rows.maxOfOrNull { it.seq } ?: 0L)
        if (transcript.runtimeNotice != null && transcript.runtimeNotice != noticeBefore) {
            armNoticeExpiry()
        }
    }

    /**
     * Folds the durable presentation into the page state.
     *
     * The durable projection is the authority for "is a turn running", so a
     * live turn that the durable side no longer reports must be dropped instead
     * of lingering as a stale live row; conversely a brand-new durable turn
     * whose `turn/start` frame was lost must be adopted so the composer does
     * not show a dead Stop button.
     */
    private fun applyDurablePresentation(presentation: BotRuntimePresentation) {
        runtimePresentation = presentation
        if (live == null) reaction = presentation.reaction
        val durableTurn = presentation.runningTurnID
        if (durableTurn != null) {
            sawDurableRunningTurn = true
        }
        if (live != null) {
            val currentLive = live
            val liveTurnID = currentLive?.turn?.let { "turn-$it" }
            if (durableTurn == null && sawDurableRunningTurn && currentLive?.ended != true) {
                // Worker parked, crashed, or restarted mid-turn without delivering
                // `turn/end`: the durable presentation transitioned non-null -> null,
                // so tear down the orphaned live turn instead of wedging in
                // `TOOL_RUNNING` forever.
                live = null
                livePresentation = null
                activeLiveSetStatus = null
                runningTurnID = null
                streamingText = null
                pendingDelta = ""
                deltaFlush?.cancel()
                deltaFlush = null
                sawDurableRunningTurn = false
                clearAwaitingTurn()
                scheduleIdleSleep(reset = true)
                tick()
                return
            } else if (currentLive?.ended == true &&
                durableTurn != null &&
                durableTurn != liveTurnID &&
                durableTurn !in cancelledTurnIDs &&
                durableTurn !in endedTurnIDs
            ) {
                // A new durable turn started while `live` still holds the previous
                // ended one: adopt the durable turn instead of showing the old row.
                live = null
                livePresentation = null
                runningTurnID = durableTurn
                clearAwaitingTurn()
            } else {
                tick()
                return
            }
        }
        if (durableTurn != null) {
            if (runningTurnID == null && durableTurn !in cancelledTurnIDs && durableTurn !in endedTurnIDs) {
                runningTurnID = durableTurn
                clearAwaitingTurn()
            }
        } else if (runningTurnID != null && runningTurnID !in cancelledTurnIDs) {
            runningTurnID = null
            streamingText = null
            deltaFlush?.cancel()
            deltaFlush = null
            sawDurableRunningTurn = false
        }
        scheduleIdleSleep()
    }

    /**
     * An untagged live frame (no `turn` in its payload) belongs to whichever turn
     * is running. After `stop()` or a `turn/end` there is none, so such a frame is
     * a late fragment of the previous turn and must not resurrect it.
     */
    private fun shouldIgnoreUntaggedStreamFrame(): Boolean =
        runningTurnID == null && (lineSuppressed || cancelledTurnIDs.isNotEmpty() || live?.ended == true)

    /** One live frame (`BotChatModel.receive(_:)`, `:971-1021`). */
    private fun receive(frame: BotLiveFrame) {
        when (frame) {
            BotLiveFrame.StreamStart -> {
                if (shouldIgnoreUntaggedStreamFrame()) return
                pendingDelta = ""
                deltaFlush?.cancel()
                deltaFlush = null
                if (live == null) lineSuppressed = false
                live = (live ?: BotLiveChatTurn()).copy(buffer = "")
            }
            is BotLiveFrame.TextDelta -> {
                if (shouldIgnoreUntaggedStreamFrame()) return
                val wasStreamingText = live != null &&
                    (live?.buffer?.isNotEmpty() == true || pendingDelta.isNotEmpty())
                if (live == null) {
                    lineSuppressed = false
                    live = BotLiveChatTurn()
                }
                pendingDelta += frame.text
                if (deltaFlush == null) {
                    deltaFlush = scope.launch {
                        delay(BotTimers.LIVE_TEXT_FLUSH)
                        flushDelta()
                    }
                }
                // Once streaming text is already reflected in `live` and
                // `awaitingTurn` is cleared, coalesce the following tokens into
                // the `LIVE_TEXT_FLUSH` window instead of running a full
                // `buildSnapshot()` for every token.
                if (wasStreamingText && !awaitingTurn) return
            }
            BotLiveFrame.ReasoningStarted -> {
                if (shouldIgnoreUntaggedStreamFrame()) return
                pendingDelta = ""
                deltaFlush?.cancel()
                deltaFlush = null
                if (live == null) {
                    lineSuppressed = false
                    live = BotLiveChatTurn()
                } else {
                    live = live?.copy(buffer = "")
                }
                if (livePresentation?.activity?.status != BotActivityStatus.TOOL_RUNNING) {
                    livePresentation = BotRuntimePresentation(
                        fishState = runtimePresentation.fishState,
                        runningTurnID = runningTurnID,
                        activity = BotActivity(
                            status = BotActivityStatus.THINKING,
                            detail = "正在思考…",
                            category = BotActivityCategory.THINKING,
                            startedAt = livePresentation?.activity?.startedAt ?: clock(),
                        ),
                    )
                }
            }
            is BotLiveFrame.ToolCallProgress -> {
                if (shouldIgnoreUntaggedStreamFrame()) return
                pendingDelta = ""
                deltaFlush?.cancel()
                deltaFlush = null
                if (live == null) {
                    lineSuppressed = false
                    live = BotLiveChatTurn()
                } else {
                    live = live?.copy(buffer = "")
                }
                val (detail, category) = streamingToolCallProgressActivity(frame.name, frame.bytes)
                val startedAt = livePresentation?.activity
                    ?.takeIf { it.status == BotActivityStatus.TOOL_RUNNING }
                    ?.startedAt ?: clock()
                livePresentation = BotRuntimePresentation(
                    fishState = runtimePresentation.fishState,
                    runningTurnID = runningTurnID,
                    activity = BotActivity(
                        status = BotActivityStatus.TOOL_RUNNING,
                        detail = detail,
                        category = category,
                        startedAt = startedAt,
                    ),
                )
            }
            is BotLiveFrame.Event -> {
                val event = frame.event
                val type = JsonSupport.string(event["type"]) ?: ""
                val eventData = (event["data"] as? JsonObject)?.members ?: emptyMap()
                val eventTurnNumber = JsonSupport.long(eventData["turn"])?.toInt()
                val eventTurnID = eventTurnNumber?.let { "turn-$it" }
                if (type != "turn/start") {
                    if (eventTurnID != null &&
                        (eventTurnID in cancelledTurnIDs || eventTurnID in endedTurnIDs)
                    ) {
                        // A stopped/finished turn keeps streaming for a moment; its
                        // frames must not reopen the row or the activity line.
                        if (type == "turn/end") {
                            endedTurnIDs.add(eventTurnID)
                        }
                        return
                    }
                    if (type == "turn/end") {
                        if (eventTurnID != null) endedTurnIDs.add(eventTurnID)
                        val activeTurnID = runningTurnID ?: live?.turn?.let { "turn-$it" }
                        if (live == null && runningTurnID == null) {
                            return
                        }
                        if (eventTurnID != null && activeTurnID != null && eventTurnID != activeTurnID) {
                            return
                        }
                    } else if (eventTurnID == null && shouldIgnoreUntaggedStreamFrame()) {
                        return
                    }
                }
                if (type == "turn/start") {
                    if (eventTurnID != null) {
                        cancelledTurnIDs.remove(eventTurnID)
                        endedTurnIDs.remove(eventTurnID)
                    }
                    pendingDelta = ""
                    deltaFlush?.cancel()
                    deltaFlush = null
                    lineSuppressed = false
                    live = BotLiveChatTurn()
                    sleepJob?.cancel()
                    sleepJob = null
                    idleSleeping = false
                } else if (type == "step/start" || type == "tool/call" || type == "tool/result") {
                    // A new step or tool boundary ends the current live text
                    // segment: flush nothing and start the next segment clean.
                    pendingDelta = ""
                    deltaFlush?.cancel()
                    deltaFlush = null
                    if (live == null) lineSuppressed = false
                } else {
                    flushDelta()
                    if (live == null) lineSuppressed = false
                }
                val next = (live ?: BotLiveChatTurn()).apply(event)
                live = next
                when (type) {
                    "turn/start" -> {
                        activeLiveSetStatus = null
                        runningTurnID = next.turn?.let { "turn-$it" } ?: runningTurnID
                        streamingText = null
                        livePresentation = BotRuntimePresentation(
                            fishState = runtimePresentation.fishState,
                            runningTurnID = runningTurnID,
                            activity = BotActivity(
                                status = BotActivityStatus.THINKING,
                                detail = "正在思考…",
                                category = BotActivityCategory.THINKING,
                                startedAt = clock(),
                            ),
                        )
                    }
                    "step/start" -> {
                        val existing = livePresentation?.activity
                        if (existing == null || existing.category == BotActivityCategory.THINKING) {
                            livePresentation = BotRuntimePresentation(
                                fishState = runtimePresentation.fishState,
                                runningTurnID = runningTurnID,
                                activity = BotActivity(
                                    status = BotActivityStatus.THINKING,
                                    detail = "正在思考…",
                                    category = BotActivityCategory.THINKING,
                                    startedAt = existing?.startedAt ?: clock(),
                                ),
                            )
                        }
                    }
                    "turn/end" -> {
                        val finishedID = eventTurnID ?: runningTurnID ?: next.turn?.let { "turn-$it" }
                        if (finishedID != null) endedTurnIDs.add(finishedID)
                        activeLiveSetStatus = null
                        runningTurnID = null
                        livePresentation = null
                        sawDurableRunningTurn = false
                        scheduleIdleSleep(reset = true)
                    }
                    "tool/call" -> {
                        val name = JsonSupport.string(
                            (event["data"] as? JsonObject)?.members?.get("name")) ?: ""
                        if (name.isNotEmpty()) {
                            val arguments = (event["data"] as? JsonObject)?.get("arguments")
                            val args = when (arguments) {
                                is JsonObject -> arguments.members
                                is JsonString -> runCatching { JsonValue.parse(arguments.value) as? JsonObject }
                                    .getOrNull()?.members.orEmpty()
                                else -> emptyMap()
                            }
                            if (name.substringAfterLast("__").equals("SetStatus", ignoreCase = true)) {
                                // Ephemeral: replaces the activity phrase only.
                                val rawStatus = (args["status"] as? JsonString)?.value
                                    ?: (args["detail"] as? JsonString)?.value
                                com.phonedsh.ui.bot.state.BotActivityReducer.cleanSetStatus(rawStatus)?.let { cleaned ->
                                    activeLiveSetStatus = cleaned
                                    livePresentation = BotRuntimePresentation(
                                        fishState = runtimePresentation.fishState,
                                        runningTurnID = runningTurnID,
                                        activity = BotActivity(
                                            status = BotActivityStatus.TOOL_RUNNING,
                                            detail = cleaned,
                                            category = BotActivityCategory.GENERIC,
                                            startedAt = clock(),
                                        ),
                                    )
                                }
                            } else {
                                val activity = BotActivityPhrases.toolActivity(name, args)
                                livePresentation = BotRuntimePresentation(
                                    fishState = runtimePresentation.fishState,
                                    runningTurnID = runningTurnID,
                                    activity = BotActivity(
                                        status = BotActivityStatus.TOOL_RUNNING,
                                        detail = activity.text,
                                        category = activity.category,
                                        startedAt = clock(),
                                    ),
                                )
                            }
                        }
                    }
                    "tool/result" -> {
                        val data = (event["data"] as? JsonObject)?.members ?: emptyMap()
                        val msg = data["message"] as? JsonObject
                        val failed = (msg?.get("isError") as? com.phonedsh.agentcore.JsonBool)?.value == true ||
                            data["error"] != null
                        if (failed) {
                            livePresentation = BotRuntimePresentation(
                                fishState = runtimePresentation.fishState,
                                runningTurnID = runningTurnID,
                                activity = BotActivity(
                                    status = BotActivityStatus.THINKING,
                                    detail = "上一步遇到问题，正在调整…",
                                    category = BotActivityCategory.REVIEWING,
                                    startedAt = clock(),
                                ),
                            )
                        } else {
                            // Carry the turn's active SetStatus forward instead of
                            // flashing a transient "正在整理结果…".
                            val statusText = activeLiveSetStatus
                            if (statusText != null) {
                                val existing = livePresentation?.activity
                                if (existing?.detail != statusText) {
                                    livePresentation = BotRuntimePresentation(
                                        fishState = runtimePresentation.fishState,
                                        runningTurnID = runningTurnID,
                                        activity = BotActivity(
                                            status = BotActivityStatus.TOOL_RUNNING,
                                            detail = statusText,
                                            category = BotActivityCategory.GENERIC,
                                            startedAt = existing?.startedAt ?: clock(),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    "assistant/message" -> {
                        // A committed assistant message finishes that step's streaming
                        // text; release `livePresentation` to `runtimePresentation` (or
                        // the next `tool/call` / `turn/end`) instead of locking a
                        // suppressed REPLYING badge.
                        if (livePresentation?.activity?.status != BotActivityStatus.TOOL_RUNNING) {
                            livePresentation = null
                        }
                    }
                }
            }
        }
        if (runningTurnID != null || (live != null && live?.ended == false)) clearAwaitingTurn()
        tick()
    }

    /**
     * The phrase shown while a tool call's arguments are still streaming. Real
     * events decide completion; this only names the step a fraction earlier.
     */
    private fun streamingToolCallProgressActivity(
        toolName: String,
        bytes: Int,
    ): Pair<String, BotActivityCategory> {
        val bare = toolName.substringAfterLast("__").lowercase()
        val kb = bytes.coerceAtLeast(0) / 1024
        return when {
            bare == "xiaozhifirmwarebuild" ->
                (if (kb > 0) "正在编写固件代码 · $kb KB" else "正在编写固件代码") to BotActivityCategory.WRITING
            bare == "xiaozhifirmwareflash" ->
                "正在准备写入固件" to BotActivityCategory.RUNNING
            bare == "write" || bare == "edit" || bare == "str_replace_editor" ->
                (if (kb > 0) "正在编写代码 · $kb KB" else "正在编写代码") to BotActivityCategory.WRITING
            bare == "bash" ->
                "正在准备命令" to BotActivityCategory.RUNNING
            bare.startsWith("browser_") ->
                "正在准备操作浏览器" to BotActivityCategory.BROWSING
            bare == "web_search" || bare == "web_fetch" ->
                "正在准备联网查询" to BotActivityCategory.SEARCHING
            else ->
                "正在准备操作" to BotActivityCategory.WRITING
        }
    }

    private fun flushDelta() {
        deltaFlush?.cancel()
        deltaFlush = null
        val turn = live
        if (pendingDelta.isEmpty() || turn == null || turn.ended) {
            pendingDelta = ""
            return
        }
        live = turn.copy(buffer = turn.buffer + pendingDelta)
        pendingDelta = ""
        tick()
    }

    /** After `turn/end` the live view yields to the durable rows (`:1062-1074`). */
    private fun settleLive() {
        val turn = live ?: return
        if (!turn.ended) return
        val next = turn.copy(pollsSinceEnd = turn.pollsSinceEnd + 1)
        val committed = next.turn?.let { number ->
            rowsOf(transcript).any { row ->
                row.role == "assistant" &&
                    row.body.type == BotRowBodyType.TEXT &&
                    JsonSupport.long(row.body["turn"]) == number.toLong()
            }
        } ?: true
        live = if ((committed && next.pollsSinceEnd >= 2) || next.pollsSinceEnd >= 4) {
            scheduleIdleSleep(reset = true)
            null
        } else {
            next
        }
    }

    // ------------------------------------------------------------------- actions

    private suspend fun performChat(
        nonce: String,
        text: String,
        attachments: List<BotAttachment>,
        localID: String,
        checklist: ChecklistSend?,
    ) {
        val action = BotUserAction(
            nonce = nonce,
            botID = context.botID,
            kind = BotUserActionKind.CHAT,
            text = text,
            attachments = attachments.ifEmpty { null },
        )
        perform(action, BotActionKeys.chat(localID), localRowID = localID)
        if (checklist != null) {
            val accepted = actionMachine.state(BotActionKeys.chat(localID)) is BotActionState.Accepted
            checklistProgress[checklist.rowID] = if (accepted) {
                BotChecklistProgress(checklist.done, checklist.total, sending = false, sent = true)
            } else {
                BotChecklistProgress(checklist.done, checklist.total, sending = false, sent = false)
            }
            pendingChecklist = null
            tick()
        }
    }

    private suspend fun perform(action: BotUserAction, key: String, localRowID: String?) {
            val result: BotActionResult = when {
                driver != null -> driver.perform(action)
                fixtureActions -> fixturePerform(action)
                else -> BotActionResult.Rejected(BotUiStrings.ERROR_RUNTIMEUNAVAILABLE)
            }
            actionMachine = actionMachine.finish(key, result)
            val eventID = result.eventIDOrNull
            if (eventID != null) {
                if (localRowID != null) {
                    val alreadyProjected = transcript.rows.any { candidate ->
                        !candidate.id.startsWith(BotTranscriptState.LOCAL_PREFIX) && (
                            eventID in candidate.provenance.eventIDs ||
                                (action.nonce.isNotEmpty() && candidate.chatActionNonce == action.nonce)
                            )
                    }
                    if (alreadyProjected) {
                        transcript = transcript.copy(
                            rows = transcript.rows.filterNot { it.id == localRowID },
                        )
                    } else {
                        replaceRow(localRowID) { row ->
                            row.copy(provenance = row.provenance.copy(eventIDs = listOf(eventID)))
                        }
                    }
                }
                val decision = action.decision
                val approvalID = action.approvalID
                if (action.kind == BotUserActionKind.APPROVAL &&
                    decision != null && approvalID != null
                ) {
                    applyApprovalDecision(approvalID, decision)
                }
            } else {
                if (localRowID != null) {
                    transcript = transcript.copy(
                        rows = transcript.rows.filterNot { it.id == localRowID },
                    )
                }
                clearAwaitingTurn()
                setRuntimeNotice(result.reasonOrNull ?: ACTION_NOT_COMPLETED)
            }
            tick()
    }

    private suspend fun autoDecline(row: BotRow) {
        val key = BotActionKeys.approval(row.id)
        if (actionMachine.state(key) != BotActionState.Pending) return
        val action = approvalAction(row, BotApprovalDecision.DENY) ?: return
        val result: BotActionResult = when {
            driver != null -> driver.perform(action)
            fixtureActions -> fixturePerform(action)
            else -> BotActionResult.Rejected(BotUiStrings.ERROR_RUNTIMEUNAVAILABLE)
        }
        actionMachine = actionMachine.finishAutoDecline(row.id, result)
        val approvalID = action.approvalID
        if (result.eventIDOrNull != null && approvalID != null) {
            applyApprovalDecision(approvalID, BotApprovalDecision.DENY)
        }
        tick()
    }

    private fun approvalAction(
        row: BotRow,
        decision: BotApprovalDecision,
    ): BotUserAction? {
        val ask = (row.body["ask"] as? JsonObject)?.members ?: emptyMap()
        val approvalID = JsonSupport.firstString(
            row.body.additionalProperties, "approvalID", "requestId", "id",
        ) ?: JsonSupport.string(ask["requestId"]) ?: return null
        val digest = JsonSupport.string(row.body["digest"]) ?: return null
        return BotUserAction(
            nonce = UUID.randomUUID().toString(),
            botID = row.botID,
            kind = BotUserActionKind.APPROVAL,
            approvalID = approvalID,
            decision = decision,
            digest = digest,
        )
    }

    private fun applyApprovalDecision(approvalID: String, decision: BotApprovalDecision) {
        val row = rowsOf(transcript).firstOrNull { candidate ->
            val ask = (candidate.body["ask"] as? JsonObject)?.members ?: emptyMap()
            (JsonSupport.firstString(
                candidate.body.additionalProperties, "approvalID", "requestId", "id",
            ) ?: JsonSupport.string(ask["requestId"])) == approvalID
        } ?: return
        val status = when (decision) {
            BotApprovalDecision.ALLOW_ONCE -> "allowed"
            BotApprovalDecision.ALWAYS -> "always"
            BotApprovalDecision.DENY -> "denied"
        }
        replaceRow(row.id) { current ->
            current.copy(
                body = current.body.with("status", JsonString(status)),
                updatedSeq = current.updatedSeq + 1,
            )
        }
    }

    private fun fixturePerform(action: BotUserAction): BotActionResult {
        fixtureResults[action.nonce]?.let { return BotActionResult.Duplicate(it) }
        fixtureAccepted += 1
        val eventID = "evt-action-$fixtureAccepted"
        fixtureResults[action.nonce] = eventID
        return BotActionResult.Accepted(eventID)
    }

    // -------------------------------------------------------------------- timers

    private fun setRuntimeNotice(text: String?) {
        transcript = transcript.copy(runtimeNotice = text)
        if (text != null) armNoticeExpiry() else {
            noticeExpiry?.cancel()
            noticeExpiry = null
        }
    }

    private fun clearRuntimeNotice() {
        if (transcript.runtimeNotice == null) return
        setRuntimeNotice(null)
    }

    private fun armNoticeExpiry() {
        noticeExpiry?.cancel()
        noticeExpiry = scope.launch {
            delay(BotTimers.RUNTIME_NOTICE)
            transcript = transcript.copy(runtimeNotice = null)
            tick()
        }
    }

    private fun markAwaitingTurn() {
        lineSuppressed = false
        awaitingTurn = true
        awaitingTimeout?.cancel()
        awaitingTimeout = scope.launch {
            delay(BotTimers.AWAITING_TURN)
            awaitingTurn = false
            tick()
        }
    }

    private fun clearAwaitingTurn() {
        awaitingTimeout?.cancel()
        awaitingTimeout = null
        if (!awaitingTurn) return
        awaitingTurn = false
        tick()
    }

    private fun scheduleIdleSleep(reset: Boolean = false) {
        if (reset) {
            sleepJob?.cancel()
            sleepJob = null
        } else if (sleepJob != null) {
            return
        }
        if (runningTurnID != null || live != null ||
            actionMachine.awaitingApprovals(rowsOf(transcript)).isNotEmpty()
        ) {
            sleepJob?.cancel()
            sleepJob = null
            return
        }
        sleepJob = scope.launch {
            delay(BotTimers.IDLE_SLEEP)
            if (runningTurnID == null && live == null &&
                actionMachine.awaitingApprovals(rowsOf(transcript)).isEmpty()
            ) {
                idleSleeping = true
                tick()
            }
        }
    }

    /** Convenience for a driver-less preview: parse fixture rows through the P09 decoder. */
    public companion object {
        /** Decodes fixture rows exactly as the driver does. */
        public fun rowsFromJson(values: List<JsonValue>): List<BotRow> =
            BotUIRowCodec.fromJsonList(values)
    }
}

/** `BotChatModel.swift:1140`; the fallback when a result carries no reason. */
private const val ACTION_NOT_COMPLETED: String = "动作未完成"
