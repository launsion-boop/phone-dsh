// phone-dsh — :app: the process-owned tono-account session (Tono 账号).
// SPDX-License-Identifier: MIT
//
// Composition root for `com.phonedsh.account` (spec/v1/tono-account.md, P05 and
// P18). One instance per process, like iOS `TonoAccountSession.shared`:
//   * the session record (refresh token, sign-in time, phone hint) is one item
//     `tono-account.session` inside `AndroidSecureStore` (AndroidKeyStore
//     AES-GCM, `noBackupFilesDir`); `put` replaces it in one write;
//   * the access token stays in this process's memory;
//   * the same [session] backs the page and the model / search key sources
//     (`TonoAccountKeySource.overlay`), so a sign-in applies to the next request.
// Nothing here logs: the phone number, code and tokens never leave the session.

package com.phonedsh.probe

import android.content.Context
import android.os.Build
import com.phonedsh.account.HttpUrlConnectionTonoAccountTransport
import com.phonedsh.account.TonoAccountChallenge
import com.phonedsh.account.TonoAccountClient
import com.phonedsh.account.TonoAccountException
import com.phonedsh.account.TonoAccountFailure
import com.phonedsh.account.TonoAccountNotice
import com.phonedsh.account.TonoAccountSession
import com.phonedsh.account.TonoAccountState
import com.phonedsh.account.TonoAccountStore
import com.phonedsh.account.TonoCloudCreditsSignal
import com.phonedsh.account.TonoCloudWalletClient
import com.phonedsh.account.TonoCloudWalletProtocol
import com.phonedsh.account.TonoWalletClaimOutcome
import com.phonedsh.account.TonoWalletReadOutcome
import com.phonedsh.account.TonoDeviceInfo
import com.phonedsh.account.TonoEnvironment
import com.phonedsh.account.TonoLedgerOutcome
import com.phonedsh.account.TonoUsageOutcome
import com.phonedsh.account.TonoUsageProtocol
import com.phonedsh.account.TonoUsageWindowOutcome
import com.phonedsh.ui.page.TonoActivityFacts
import com.phonedsh.ui.page.TonoActivityItem
import com.phonedsh.ui.page.TonoActivityRoute
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.probe.cloudtasks.CloudTaskCenter
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.TonoAccountFacts
import com.phonedsh.ui.page.TonoAccountMessage
import com.phonedsh.ui.page.TonoAccountStatusLine
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** The one `SecureStore` item holding one deployment's session record (§3, §12.2). */
internal class SecureStoreTonoAccountStore(
    private val store: SecureStore,
    private val key: String = KEY,
) : TonoAccountStore {
    override fun load(): ByteArray? = when (val lookup = runBlocking { store.get(key) }) {
        is SecureLookup.Found -> lookup.value
        SecureLookup.Absent -> null
        // Unreadable is not "absent": the session stays unloaded and reads again later.
        is SecureLookup.Unreadable -> throw IOException("the tono account record cannot be read")
    }

    override fun save(bytes: ByteArray) = runBlocking { store.put(key, bytes) }

    override fun delete() = runBlocking { store.delete(key) }

    companion object {
        const val KEY: String = "tono-account.session"
    }
}

internal class TonoAccountHost private constructor(context: Context) {
    private val appContext: Context = context.applicationContext
    private val envPrefs = appContext.getSharedPreferences(ENV_PREFS, Context.MODE_PRIVATE)
    private val envSwitchAllowed: Boolean = BuildConfig.DEBUG
    private val transport = HttpUrlConnectionTonoAccountTransport()

    /** The app's Keystore-backed store; the cloud task keys are items of the same store. */
    val secureStore: SecureStore = AndroidSecureStore(context)

    private val initialEnvironment: TonoEnvironment = if (envSwitchAllowed) {
        TonoEnvironment.stored(envPrefs.getString(TonoEnvironment.PREFERENCE_KEY, null))
    } else {
        TonoEnvironment.PRODUCTION
    }

    val session: TonoAccountSession = TonoAccountSession(
        client = TonoAccountClient(transport, initialEnvironment.accountOrigin),
        store = SecureStoreTonoAccountStore(secureStore, initialEnvironment.sessionStoreKey),
        device = TonoDeviceInfo(
            platform = "android",
            deviceName = "Android",
            appVersion = appVersion(context),
            osVersion = Build.VERSION.RELEASE ?: "",
        ),
        environment = initialEnvironment,
        clientFactory = { env -> TonoAccountClient(transport, env.accountOrigin) },
        storeFactory = { env -> SecureStoreTonoAccountStore(secureStore, env.sessionStoreKey) },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var challenge: TonoAccountChallenge? = null
    private val state = MutableStateFlow(
        TonoAccountFacts(
            available = true,
            isDevEnvironment = initialEnvironment.isDevelopment,
            environmentSwitchAvailable = envSwitchAllowed,
        ),
    )
    val facts: StateFlow<TonoAccountFacts> = state.asStateFlow()

    /** spec/v1/tono-account.md §10 & §12: wallet read/claim against the active environment's cloud origin. */
    private val wallet = TonoCloudWalletClient(
        transport = transport,
        tokens = session,
        originProvider = { session.environment.cloudOrigin },
    )
    private var claiming = false

    init {
        scope.launch {
            val flow = withContext(Dispatchers.IO) { session.stateFlow }
            flow.collect { value ->
                state.update { project(value, it) }
                if (value is TonoAccountState.SignedIn) refreshCredits()
                else state.update { it.copy(activity = TonoActivityFacts()) }
            }
        }
        // §11: a cloud 402 (gateway or search) becomes one notice and a wallet re-read.
        scope.launch {
            TonoCloudCreditsSignal.conditions.collect { condition ->
                state.update { it.copy(creditsNotice = TonoCloudWalletProtocol.guidance(condition, null).wire) }
                val claimable = refreshCredits()
                state.update { it.copy(creditsNotice = TonoCloudWalletProtocol.guidance(condition, claimable).wire) }
            }
        }
    }

    // 明细 paging (iOS `TonoActivityTimeline`): ledger cursor, then 30-day usage
    // windows going back, until one has no spending or six have been read.
    private var ledgerCursor: String? = null
    private var ledgerDone = false
    private var usageUntil: String? = null
    private var usageWindows = 0
    private var usageDone = false
    private var activityJob: kotlinx.coroutines.Job? = null

    private fun loadActivity(more: Boolean) {
        if (session.state !is TonoAccountState.SignedIn) return
        if (activityJob?.isActive == true) return
        if (!more) {
            ledgerCursor = null; ledgerDone = false; usageUntil = null; usageWindows = 0; usageDone = false
        }
        state.update { it.copy(activity = it.activity.copy(loading = true, failed = false)) }
        activityJob = scope.launch {
            val previous = if (more) state.value.activity.items else emptyList()
            val added = mutableListOf<TonoActivityItem>()
            var tried = 0
            var ok = 0
            withContext(Dispatchers.IO) {
                if (!ledgerDone) {
                    tried++
                    when (val page = wallet.ledger(ledgerCursor)) {
                        is TonoLedgerOutcome.Page -> {
                            ok++
                            page.page.entries.forEach { entry ->
                                val day = entry.day() ?: return@forEach
                                added += TonoActivityItem(
                                    id = "ledger:" + entry.id,
                                    day = day,
                                    usage = false,
                                    title = entry.kind.label,
                                    microCredits = entry.deltaMicroCredits,
                                )
                            }
                            ledgerCursor = page.page.nextCursor
                            ledgerDone = ledgerCursor == null
                        }
                        else -> if (more) ledgerDone = true
                    }
                }
                val today = TonoUsageProtocol.today()
                if (!usageDone && usageWindows < MAX_USAGE_WINDOWS && today != null) {
                    val until = usageUntil ?: today
                    val window = TonoUsageProtocol.window(
                        since = TonoUsageProtocol.sinceDate(USAGE_WINDOW_DAYS, until),
                        until = until,
                        today = today,
                    )
                    if (window is TonoUsageWindowOutcome.Window) {
                        tried++
                        val outcome = wallet.usage(window)
                        if (outcome is TonoUsageOutcome.Summary) {
                            ok++
                            val spent = outcome.summary.days.filter { it.chargedMicroCredits.trimStart('0').isNotEmpty() }
                            spent.forEach { day ->
                                added += TonoActivityItem(
                                    id = "usage:" + day.date,
                                    day = day.date,
                                    usage = true,
                                    microCredits = day.chargedMicroCredits,
                                    routes = day.routes.map { TonoActivityRoute(it.route, it.chargedMicroCredits) },
                                )
                            }
                            usageDone = spent.isEmpty()
                        }
                        usageUntil = TonoUsageProtocol.sinceDate(2, window.since)
                        usageWindows++
                    }
                }
            }
            val items = (previous + added).distinctBy { it.id }
            state.update {
                it.copy(activity = TonoActivityFacts(
                    items = items,
                    loading = false,
                    failed = tried > 0 && ok == 0,
                    loaded = true,
                    canLoadMore = !ledgerDone || (!usageDone && usageWindows < MAX_USAGE_WINDOWS),
                ))
            }
        }
    }

    /** Re-reads the balance while signed in; 我的 calls it each time it shows. */
    fun refreshBalance() {
        if (session.state !is TonoAccountState.SignedIn) return
        scope.launch { refreshCredits() }
    }

    /** §10.1; returns the wallet's `claimable` when a wallet was read. */
    private suspend fun refreshCredits(): Boolean? {
        val outcome = withContext(Dispatchers.IO) { runCatching { wallet.read() }.getOrNull() }
        return when (outcome) {
            null -> {
                state.update { it.copy(creditsAvailable = "—", creditsClaimable = false, creditsError = null) }
                null
            }
            is TonoWalletReadOutcome.Wallet -> {
                state.update {
                    it.copy(
                        creditsShown = true,
                        creditsAvailable = outcome.wallet.displayCredits,
                        creditsClaimable = outcome.wallet.claimable,
                        creditsError = null,
                    )
                }
                outcome.wallet.claimable
            }
            TonoWalletReadOutcome.Unavailable -> {
                state.update { it.copy(creditsShown = false, creditsClaimable = false, creditsError = null) }
                null
            }
            TonoWalletReadOutcome.Unauthorized, TonoWalletReadOutcome.Rejected -> {
                state.update { it.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CREDITS_REJECTED)) }
                null
            }
            TonoWalletReadOutcome.ProtocolError, TonoWalletReadOutcome.Transient -> {
                state.update { it.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CREDITS_READ_FAILED)) }
                null
            }
        }
    }

    /** §10.2: one claim in flight; `granted_now: false` is a success. */
    private fun claimCredits() {
        if (claiming) return
        claiming = true
        state.update { it.copy(creditsClaiming = true) }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { runCatching { wallet.claim() }.getOrNull() }
            claiming = false
            state.update { current ->
                val done = current.copy(creditsClaiming = false)
                when (outcome) {
                    null -> done.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CLAIM_FAILED))
                    is TonoWalletClaimOutcome.Claimed -> done.copy(
                        creditsShown = true,
                        creditsAvailable = outcome.wallet.displayCredits,
                        creditsClaimable = outcome.wallet.claimable,
                        creditsError = null,
                        creditsNotice = current.creditsNotice.takeUnless { it == "claim" },
                    )
                    TonoWalletClaimOutcome.Unavailable -> done.copy(creditsShown = false, creditsError = TonoAccountStatusLine(TonoAccountMessage.CLAIM_UNAVAILABLE))
                    TonoWalletClaimOutcome.Rejected -> done.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CLAIM_NEEDS_TONO_LOGIN))
                    TonoWalletClaimOutcome.Unauthorized -> done.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CLAIM_SESSION_EXPIRED))
                    TonoWalletClaimOutcome.ProtocolError, TonoWalletClaimOutcome.Transient ->
                        done.copy(creditsError = TonoAccountStatusLine(TonoAccountMessage.CLAIM_FAILED))
                }
            }
        }
    }

    fun handle(action: PdshHostAction) {
        when (action) {
            is PdshHostAction.TonoAccountRequestCode -> perform {
                challenge = session.requestCode(action.phone)
                session.clearNotice()
            }
            is PdshHostAction.TonoAccountSignIn -> perform {
                val pending = challenge ?: return@perform
                session.signIn(pending, action.code)
                // The number and the code are only needed for this step.
                challenge = null
            }
            PdshHostAction.TonoAccountSignOut -> perform {
                // cloud-tasks.md §2: the cloud forgets this phone while the token still
                // works; only then is the session cleared, and the account's admitted
                // records become cancelled (external-admission.md §3).
                val cloudTasks = CloudTaskCenter.get(appContext)
                cloudTasks.accountWillSignOut()
                try {
                    session.signOut()
                } finally {
                    cloudTasks.accountDidSignOut()
                }
            }
            // The 云端任务 switch: its own busy flag and status line, on its own lane.
            is PdshHostAction.TonoAccountSetCloudTasks -> CloudTaskCenter.get(appContext).setEnabled(action.enabled)
            PdshHostAction.TonoAccountClaimCredits -> claimCredits()
            PdshHostAction.TonoAccountDismissCreditsNotice -> state.update { it.copy(creditsNotice = null) }
            is PdshHostAction.TonoAccountLoadActivity -> loadActivity(action.more)
            is PdshHostAction.TonoAccountSwitchEnvironment -> switchEnvironment(action.dev)
            else -> return
        }
    }

    /** §12 DEBUG-only deployment switch: persist first, drop cached state, reload target env session. */
    private fun switchEnvironment(dev: Boolean) {
        if (!envSwitchAllowed) return
        val target = if (dev) TonoEnvironment.DEV else TonoEnvironment.PRODUCTION
        if (target == session.environment) return
        // §12.3: persist selection before publishing in-memory state.
        envPrefs.edit().putString(TonoEnvironment.PREFERENCE_KEY, target.wire).commit()
        challenge = null
        activityJob?.cancel()
        activityJob = null
        ledgerCursor = null
        ledgerDone = false
        usageUntil = null
        usageWindows = 0
        usageDone = false
        state.update { current ->
            current.copy(
                busy = true,
                failed = false,
                codeSent = false,
                isDevEnvironment = target.isDevelopment,
                creditsAvailable = "—",
                creditsClaimable = false,
                creditsError = null,
                creditsNotice = null,
                activity = TonoActivityFacts(),
                revision = current.revision + 1,
            )
        }
        scope.launch {
            withContext(Dispatchers.IO) { session.switchEnvironment(target) }
            val currentSessionState = session.state
            state.update { current ->
                project(currentSessionState, current).copy(
                    busy = false,
                    isDevEnvironment = target.isDevelopment,
                    environmentSwitchAvailable = envSwitchAllowed,
                )
            }
            if (currentSessionState is TonoAccountState.SignedIn) {
                refreshCredits()
                loadActivity(more = false)
            }
        }
    }

    private fun perform(block: () -> Unit) {
        if (state.value.busy) return
        state.update { it.copy(busy = true, failed = false) }
        scope.launch {
            val failure = try {
                withContext(Dispatchers.IO) { block() }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: TonoAccountException) {
                failure.toStatusLine()
            } catch (_: Exception) {
                TonoAccountStatusLine(TonoAccountMessage.ACTION_FAILED)
            }
            state.update { current ->
                val projected = project(session.state, current)
                projected.copy(
                    busy = false,
                    failed = failure != null,
                    status = failure ?: projected.status,
                    revision = if (failure == null && projected.signedIn != current.signedIn) current.revision + 1 else current.revision,
                )
            }
        }
    }

    private fun project(value: TonoAccountState, current: TonoAccountFacts): TonoAccountFacts = when (value) {
        is TonoAccountState.SignedIn -> current.copy(
            available = true,
            signedIn = true,
            phoneHint = value.phoneHint,
            reverifyAt = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(value.reverifyAtMs)),
            codeSent = false,
            status = null,
            failed = false,
            isDevEnvironment = session.environment.isDevelopment,
            environmentSwitchAvailable = envSwitchAllowed,
        )
        is TonoAccountState.SignedOut -> {
            val hint = challenge?.phoneHint
            current.copy(
                available = true,
                signedIn = false,
                phoneHint = null,
                creditsAvailable = "—",
                creditsClaimable = false,
                creditsError = null,
                creditsNotice = null,
                reverifyAt = "",
                codeSent = challenge != null,
                status = when {
                    value.notice == TonoAccountNotice.REVERIFY_REQUIRED -> TonoAccountStatusLine(TonoAccountMessage.REVERIFY_REQUIRED)
                    value.notice == TonoAccountNotice.SESSION_ENDED -> TonoAccountStatusLine(TonoAccountMessage.SESSION_ENDED)
                    hint != null -> TonoAccountStatusLine(TonoAccountMessage.CODE_SENT, hint)
                    else -> TonoAccountStatusLine(TonoAccountMessage.SIGNED_OUT_HINT)
                },
                failed = false,
                isDevEnvironment = session.environment.isDevelopment,
                environmentSwitchAvailable = envSwitchAllowed,
            )
        }
    }

    /** The typed failure of the account service, reported as a message kind (no sentence leaves the host). */
    private fun TonoAccountException.toStatusLine(): TonoAccountStatusLine = when (failure) {
        TonoAccountFailure.INVALID_PHONE -> TonoAccountStatusLine(TonoAccountMessage.INVALID_PHONE)
        TonoAccountFailure.INVALID_CODE -> TonoAccountStatusLine(TonoAccountMessage.INVALID_CODE)
        TonoAccountFailure.WRONG_CODE -> TonoAccountStatusLine(TonoAccountMessage.WRONG_CODE)
        TonoAccountFailure.REJECTED -> TonoAccountStatusLine(TonoAccountMessage.REJECTED)
        TonoAccountFailure.RATE_LIMITED ->
            if (retryAfterSeconds != null) {
                TonoAccountStatusLine(TonoAccountMessage.RATE_LIMITED_AFTER, retryAfterSeconds.toString())
            } else {
                TonoAccountStatusLine(TonoAccountMessage.RATE_LIMITED)
            }
        TonoAccountFailure.PROTOCOL_ERROR -> TonoAccountStatusLine(TonoAccountMessage.PROTOCOL_ERROR)
        TonoAccountFailure.TEMPORARILY_UNAVAILABLE -> TonoAccountStatusLine(TonoAccountMessage.TEMPORARILY_UNAVAILABLE)
        TonoAccountFailure.SESSION_ENDED -> TonoAccountStatusLine(TonoAccountMessage.SESSION_ENDED)
        TonoAccountFailure.REVERIFY_REQUIRED -> TonoAccountStatusLine(TonoAccountMessage.REVERIFY_REQUIRED)
    }

    companion object {
        private const val ENV_PREFS = "pdsh_tono_account"
        private const val USAGE_WINDOW_DAYS = 30
        private const val MAX_USAGE_WINDOWS = 6
        @Volatile
        private var instance: TonoAccountHost? = null

        fun get(context: Context): TonoAccountHost =
            instance ?: synchronized(this) {
                instance ?: TonoAccountHost(context.applicationContext).also { instance = it }
            }

        /** The installed session, or `null` before the composition root ran. */
        fun activeSession(): TonoAccountSession? = instance?.session

        private fun appVersion(context: Context): String = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        } catch (_: Exception) {
            "0"
        }
    }
}
