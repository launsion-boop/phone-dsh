// phone-dsh — :app: the process-owned Android ADB host (native android_* tools).
// SPDX-License-Identifier: MIT
//
// Composition root for `com.phonedsh.adb` (spec/v1/native-mcp.md, P05; persisted
// target and receipts, P18). One instance per process, like iOS
// `ADBMCPServer.shared`:
//   * the saved target is the iOS JSON under the iOS key, in app-private
//     SharedPreferences (`commit()`, so a save is durable when it returns);
//   * the RSA identity is PKCS#8 inside `AndroidSecureStore` (AndroidKeyStore
//     AES-GCM, `noBackupFilesDir`), never plaintext, never in the Worker;
//   * receipts live in `noBackupFilesDir/android-adb-receipts`, so a restored
//     backup cannot replay or forge a device action's outcome;
//   * the same [server] is the engine's `/mcp/native` and this page's 测试连接,
//     so the page and the tools share one serialized operation slot.

package com.phonedsh.probe

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.phonedsh.adb.AdbClient
import com.phonedsh.adb.AdbConfiguration
import com.phonedsh.adb.AdbFailure
import com.phonedsh.adb.AdbFailureKind
import com.phonedsh.adb.AdbFileTransferResult
import com.phonedsh.adb.AdbIdentity
import com.phonedsh.adb.AdbMcpServer
import com.phonedsh.adb.AdbNativeFileTransfer
import com.phonedsh.adb.AdbReceiptStore
import com.phonedsh.adb.AdbSettings
import com.phonedsh.adb.AdbSettingsStorage
import com.phonedsh.adb.AdbTelemetry
import com.phonedsh.adb.TvDeviceDirectory
import com.phonedsh.adb.TvDeviceRecord
import com.phonedsh.bot.devicebot.AndroidTvGuide
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.AndroidAdbCandidate
import com.phonedsh.ui.page.AndroidAdbConnectPhase
import com.phonedsh.ui.page.AndroidAdbDraft
import com.phonedsh.ui.page.AndroidAdbFacts
import com.phonedsh.ui.page.inProgress
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class AndroidTvConnectedEvent(
    val deviceId: String,
    val host: String,
    val port: Int,
    val model: String,
) {
    val label: String
        get() = model.ifBlank { if (port == 5555) host else "$host:$port" }
}

internal data class SavedTvEndpoint(
    val deviceId: String,
    val host: String,
    val port: Int,
    val label: String = "",
)

internal class AndroidAdbHost private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val preferences by lazy { appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE) }
    private val storage = object : AdbSettingsStorage {
        override fun read(key: String): String? = preferences.getString(key, null)
        override fun write(key: String, value: String) {
            if (!preferences.edit().putString(key, value).commit()) throw IOException("Cannot save the Android ADB target")
        }
    }
    private val secureStore = AndroidSecureStore(appContext)
    private val settings = AdbSettings(storage)
    val directory: TvDeviceDirectory = TvDeviceDirectory(storage)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val discovery = AndroidTvDiscovery(
        appContext,
        rememberedProvider = { directory.records() },
    )
    private var scanJob: Job? = null
    private var connectJob: Job? = null

    init {
        if (BuildConfig.DEBUG) {
            AdbTelemetry.enable(
                collectorOrigin = AdbTelemetry.DEFAULT_COLLECTOR_ORIGIN,
                deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            )
        }
    }

    val adbClient: AdbClient = AdbClient(identity = { AdbIdentity.loadOrCreate(secureStore) })

    val fileTransfer: AdbNativeFileTransfer by lazy {
        AdbNativeFileTransfer(
            transferRoot = File(appContext.filesDir, TRANSFERS_DIR).toPath(),
            identity = { AdbIdentity.loadOrCreate(secureStore) },
        )
    }

    val server: AdbMcpServer by lazy {
        AdbMcpServer(
            settings = settings,
            executor = adbClient,
            receiptStore = AdbReceiptStore(File(appContext.noBackupFilesDir, RECEIPTS).toPath()),
        )
    }

    private val state = MutableStateFlow(AndroidAdbFacts(available = true))
    val facts: StateFlow<AndroidAdbFacts> = state.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            runCatching { state.value = snapshot(state.value) }
        }
    }

    private val _connectedEvents = MutableSharedFlow<AndroidTvConnectedEvent>(extraBufferCapacity = 4)
    val connectedEvents: SharedFlow<AndroidTvConnectedEvent> = _connectedEvents.asSharedFlow()

    /** Streams `/dsh/transfers/...` to the currently configured Android target over ADB SYNC. */
    suspend fun pushTransfer(localPath: String, remotePath: String): AdbFileTransferResult =
        fileTransfer.push(settings.load().endpoint(), localPath, remotePath)

    /** Streams a remote file from the currently configured Android target into `/dsh/transfers/...`. */
    suspend fun pullTransfer(remotePath: String, localPath: String): AdbFileTransferResult =
        fileTransfer.pull(settings.load().endpoint(), remotePath, localPath)

    /** Stable device id derived from host + port (`host` for default 5555, else `host:port`). */
    private fun stableDeviceId(host: String, port: Int): String =
        if (port == 5555) host.trim() else "${host.trim()}:$port"

    fun savedEndpoints(): Map<String, SavedTvEndpoint> {
        val raw = preferences.getString(TV_ENDPOINTS_KEY, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, SavedTvEndpoint>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = obj.optJSONObject(id) ?: continue
            val host = entry.optString("host", "").trim()
            val port = entry.optInt("port", 5555)
            val label = entry.optString("label", "").trim()
            if (host.isNotEmpty() && port in 1..65535) {
                out[id] = SavedTvEndpoint(deviceId = id, host = host, port = port, label = label)
            }
        }
        return out
    }

    fun endpointForDevice(deviceId: String): SavedTvEndpoint? {
        val normalized = AndroidTvGuide.normalizeDeviceId(deviceId) ?: return null
        return savedEndpoints()[normalized]
    }

    private fun saveEndpoint(deviceId: String, config: AdbConfiguration, label: String) {
        val normalized = AndroidTvGuide.normalizeDeviceId(deviceId) ?: return
        val next = LinkedHashMap(savedEndpoints())
        val effectiveLabel = label.ifBlank { next[normalized]?.label.orEmpty() }
        next[normalized] = SavedTvEndpoint(
            deviceId = normalized,
            host = config.host,
            port = config.port,
            label = effectiveLabel,
        )
        writeSavedEndpoints(next)
        runCatching {
            directory.remember(
                TvDeviceRecord(
                    serial = normalized,
                    model = effectiveLabel.ifBlank { config.host },
                    host = config.host,
                    port = config.port,
                    lastSeenEpochSeconds = System.currentTimeMillis() / 1_000L,
                ),
            )
        }
    }

    private fun writeSavedEndpoints(map: Map<String, SavedTvEndpoint>) {
        val root = JSONObject()
        for ((id, ep) in map) {
            root.put(
                id,
                JSONObject()
                    .put("host", ep.host)
                    .put("port", ep.port)
                    .put("label", ep.label),
            )
        }
        preferences.edit().putString(TV_ENDPOINTS_KEY, root.toString()).commit()
    }

    /** Routes active ADB commands & TV remote to [deviceId]'s saved endpoint when available. */
    fun activateDeviceEndpoint(deviceId: String) {
        val ep = endpointForDevice(deviceId) ?: return
        val current = settings.load()
        if (current.host == ep.host && current.port == ep.port && current.enabled) return
        scope.launch {
            runCatching {
                server.configure(AdbConfiguration(enabled = true, host = ep.host, port = ep.port))
                refresh()
            }
        }
    }

    /** Removes only [deviceId]'s saved endpoint; clears active target only if it belonged to [deviceId]. */
    fun forgetDeviceEndpoint(deviceId: String?) {
        val normalized = deviceId?.let(AndroidTvGuide::normalizeDeviceId)
        if (normalized != null) {
            runCatching { directory.forget(normalized) }
        }
        val currentMap = LinkedHashMap(savedEndpoints())
        val removed = if (normalized != null) currentMap.remove(normalized) else null
        writeSavedEndpoints(currentMap)
        val active = settings.load()
        val activeMatchesRemoved = removed != null && active.host == removed.host && active.port == removed.port
        if (activeMatchesRemoved || normalized == null) {
            val fallback = currentMap.values.firstOrNull()
            scope.launch {
                runCatching {
                    if (fallback != null) {
                        server.configure(AdbConfiguration(enabled = true, host = fallback.host, port = fallback.port))
                    } else {
                        server.configure(AdbConfiguration(enabled = false, host = "", port = 5555))
                    }
                    refresh()
                }
            }
        }
    }

    /** The materialized `/dsh/workspace` the workspace APK source reads from. */
    fun bindWorkspace(directory: Path) {
        scope.launch {
            try {
                server.setWorkspaceDirectory(directory)
            } catch (failure: AdbFailure) {
                state.update { it.copy(status = failure.message.orEmpty(), failed = true) }
            }
        }
    }

    /** Re-read the saved target (the model may have changed it with android_connect). */
    fun refresh() {
        state.update { snapshot(it) }
    }

    fun handle(action: PdshHostAction) {
        when (action) {
            is PdshHostAction.AndroidAdbSave -> perform("") {
                server.configure(configuration(action.draft))
                "已保存。"
            }
            is PdshHostAction.AndroidAdbCheck -> {
                if (action.draft.host.trim().isEmpty()) {
                    state.update { it.copy(status = "请输入 Android IP 地址或主机名。", failed = true) }
                    return
                }
                cancelScan()
                val startedNs = System.nanoTime()
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "adb.host.manual_check",
                        mapOf(
                            "phase" to "start",
                            "host" to action.draft.host.trim(),
                            "port" to action.draft.port.trim(),
                        ),
                    )
                }
                perform("正在连接…请查看电视/Android 上的调试授权提示。") {
                    try {
                        val config = configuration(action.draft, forceEnabled = true)
                        val output = server.checkConnection(config)
                        server.configure(config)
                        val summary = output.trim()
                        val model = summary.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.manual_check",
                                mapOf(
                                    "phase" to "done",
                                    "ok" to true,
                                    "host" to config.host,
                                    "port" to config.port,
                                    "model" to model,
                                    "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                                ),
                            )
                        }
                        val tvDeviceId = stableDeviceId(config.host, config.port)
                        saveEndpoint(tvDeviceId, config, model)
                        _connectedEvents.tryEmit(
                            AndroidTvConnectedEvent(
                                deviceId = tvDeviceId,
                                host = config.host,
                                port = config.port,
                                model = model,
                            ),
                        )
                        if (summary.isEmpty()) "已连接并保存。" else "已连接并保存：\n$summary"
                    } catch (cancelled: CancellationException) {
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.manual_check",
                                mapOf(
                                    "phase" to "cancelled",
                                    "ok" to false,
                                    "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                                ),
                            )
                        }
                        throw cancelled
                    } catch (failure: Exception) {
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.manual_check",
                                mapOf(
                                    "phase" to "done",
                                    "ok" to false,
                                    "error_kind" to (failure as? AdbFailure)?.kind?.name,
                                    "error" to AdbTelemetry.preview(failure.message ?: "Android ADB 操作失败", 200),
                                    "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                                ),
                            )
                        }
                        throw failure
                    }
                }
            }
            is PdshHostAction.AndroidAdbScan -> scan()
            is PdshHostAction.AndroidAdbConnect -> connect(action.candidate)
            PdshHostAction.AndroidAdbCancel -> {
                cancelScan()
                server.cancel()
                cancelConnection()
            }
            PdshHostAction.AndroidAdbCancelConnect -> cancelConnection()
            else -> return
        }
    }

    /** 扫描局域网: one foreground pass; the page reads [AndroidAdbFacts.scanning] and [AndroidAdbFacts.candidates]. */
    private fun scan() {
        if (state.value.scanning || state.value.busy ||
            state.value.connectionPhases.values.any { it.inProgress }
        ) {
            return
        }
        val startedNs = System.nanoTime()
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record("adb.host.scan", mapOf("phase" to "start"))
        }
        state.update { it.copy(scanning = true) }
        scanJob?.cancel()
        scanJob = scope.launch {
            val found = try {
                discovery.scan(
                    onProgress = { partial ->
                        state.update { current ->
                            if (current.scanning) current.copy(candidates = partial) else current
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "adb.host.scan",
                        mapOf(
                            "phase" to "cancelled",
                            "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                        ),
                    )
                }
                state.update { it.copy(scanning = false) }
                throw cancelled
            } catch (failure: Exception) {
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "adb.host.scan",
                        mapOf(
                            "phase" to "error",
                            "error" to AdbTelemetry.preview(failure.message ?: "scan failed", 200),
                            "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                        ),
                    )
                }
                emptyList()
            }
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.host.scan",
                    mapOf(
                        "phase" to "done",
                        "candidates" to found.size,
                        "controllable" to found.count { it.controllable },
                        "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                    ),
                )
            }
            state.update { it.copy(scanning = false, candidates = found) }
        }
    }

    private fun connect(candidate: AndroidAdbCandidate) {
        val current = state.value
        if (!current.available || current.busy ||
            current.connectionPhases.values.any { it.inProgress }
        ) {
            return
        }
        if (current.scanning) {
            cancelScan()
        }
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "adb.host.connect_start",
                mapOf(
                    "candidate_id" to candidate.id,
                    "host" to candidate.host,
                    "port" to candidate.port,
                    "display_name" to AdbTelemetry.preview(candidate.displayName, 120),
                    "kind" to candidate.kind.name,
                    "controllable" to candidate.controllable,
                ),
            )
        }
        val configuration = try {
            AdbConfiguration(enabled = true, host = candidate.host.trim(), port = candidate.port).also { it.endpoint() }
        } catch (failure: AdbFailure) {
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.host.connect_phase",
                    mapOf(
                        "candidate_id" to candidate.id,
                        "host" to candidate.host,
                        "port" to candidate.port,
                        "phase" to "failed",
                        "error" to AdbTelemetry.preview(failure.message ?: "Android ADB 连接失败", 200),
                    ),
                )
            }
            state.update {
                it.copy(
                    status = failure.message ?: "Android ADB 连接失败",
                    failed = true,
                    connectionPhases = it.connectionPhases + (candidate.id to AndroidAdbConnectPhase.Failed(
                        failure.message ?: "Android ADB 连接失败",
                    )),
                )
            }
            return
        }
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "adb.host.connect_phase",
                mapOf(
                    "candidate_id" to candidate.id,
                    "host" to configuration.host,
                    "port" to configuration.port,
                    "phase" to "probing",
                ),
            )
        }
        state.update {
            it.copy(
                busy = true,
                failed = false,
                connectionPhases = it.connectionPhases + (candidate.id to AndroidAdbConnectPhase.Probing),
            )
        }
        connectJob?.cancel()
        connectJob = scope.launch { runConnection(candidate.id, configuration) }
    }

    private suspend fun runConnection(id: String, configuration: AdbConfiguration) {
        val started = SystemClock.elapsedRealtime()
        try {
            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= AUTHORIZE_TIMEOUT_MS) {
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "adb.host.connect_phase",
                            mapOf(
                                "candidate_id" to id,
                                "host" to configuration.host,
                                "port" to configuration.port,
                                "phase" to "failed",
                                "reason" to "authorization_timeout",
                                "elapsed_ms" to elapsed,
                            ),
                        )
                    }
                    publishConnectionFailure(id, authorizationTimeoutMessage())
                    return
                }
                val attemptTimeoutMs = (AUTHORIZE_TIMEOUT_MS - elapsed).coerceAtLeast(1_000L)
                val ticker = scope.launch {
                    delay(AUTHORIZE_PROMPT_HINT_DELAY_MS)
                    while (true) {
                        val waited = SystemClock.elapsedRealtime() - started
                        if (waited >= AUTHORIZE_TIMEOUT_MS) break
                        val waitedSeconds = ((waited + 999) / 1_000).toInt()
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.connect_phase",
                                mapOf(
                                    "candidate_id" to id,
                                    "host" to configuration.host,
                                    "port" to configuration.port,
                                    "phase" to "awaiting_authorization",
                                    "waited_s" to waitedSeconds,
                                    "elapsed_ms" to waited,
                                ),
                            )
                        }
                        state.update { current ->
                            if (current.connectionPhases[id]?.inProgress == true) {
                                current.copy(
                                    connectionPhases = current.connectionPhases + (
                                        id to AndroidAdbConnectPhase.AwaitingAuthorization(waitedSeconds)
                                        ),
                                )
                            } else {
                                current
                            }
                        }
                        delay(1_000L)
                    }
                }
                try {
                    val status = server.checkConnection(configuration, attemptTimeoutMs)
                    ticker.cancel()
                    val model = status.lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() }
                        .orEmpty()
                        .ifEmpty { configuration.host }
                    server.configure(configuration)
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "adb.host.connect_phase",
                            mapOf(
                                "candidate_id" to id,
                                "host" to configuration.host,
                                "port" to configuration.port,
                                "phase" to "connected",
                                "model" to model,
                                "elapsed_ms" to (SystemClock.elapsedRealtime() - started),
                            ),
                        )
                    }
                    state.update { current ->
                        snapshot(current).copy(
                            status = "已连接：$model",
                            failed = false,
                            busy = false,
                            connectionPhases = current.connectionPhases + (
                                id to AndroidAdbConnectPhase.Connected(model)
                                ),
                        )
                    }
                    val tvDeviceId = stableDeviceId(configuration.host, configuration.port)
                    saveEndpoint(tvDeviceId, configuration, model)
                    _connectedEvents.tryEmit(
                        AndroidTvConnectedEvent(
                            deviceId = tvDeviceId,
                            host = configuration.host,
                            port = configuration.port,
                            model = model,
                        ),
                    )
                    connectJob = null
                    return
                } catch (cancelled: CancellationException) {
                    ticker.cancel()
                    throw cancelled
                } catch (failure: Exception) {
                    ticker.cancel()
                    val message = failure.message ?: "Android ADB 连接失败"
                    if ((failure as? AdbFailure)?.kind != AdbFailureKind.UNAUTHORIZED) {
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.connect_phase",
                                mapOf(
                                    "candidate_id" to id,
                                    "host" to configuration.host,
                                    "port" to configuration.port,
                                    "phase" to "failed",
                                    "error_kind" to (failure as? AdbFailure)?.kind?.name,
                                    "error" to AdbTelemetry.preview(message, 200),
                                    "elapsed_ms" to (SystemClock.elapsedRealtime() - started),
                                ),
                            )
                        }
                        publishConnectionFailure(id, message)
                        return
                    }
                    val waited = SystemClock.elapsedRealtime() - started
                    if (waited >= AUTHORIZE_TIMEOUT_MS) {
                        if (AdbTelemetry.isEnabled()) {
                            AdbTelemetry.record(
                                "adb.host.connect_phase",
                                mapOf(
                                    "candidate_id" to id,
                                    "host" to configuration.host,
                                    "port" to configuration.port,
                                    "phase" to "failed",
                                    "reason" to "authorization_timeout",
                                    "elapsed_ms" to waited,
                                ),
                            )
                        }
                        publishConnectionFailure(id, authorizationTimeoutMessage())
                        return
                    }
                    val waitedSeconds = ((waited + 999) / 1_000).toInt()
                    if (AdbTelemetry.isEnabled()) {
                        AdbTelemetry.record(
                            "adb.host.connect_phase",
                            mapOf(
                                "candidate_id" to id,
                                "host" to configuration.host,
                                "port" to configuration.port,
                                "phase" to "awaiting_authorization",
                                "waited_s" to waitedSeconds,
                                "elapsed_ms" to waited,
                            ),
                        )
                    }
                    state.update {
                        it.copy(
                            connectionPhases = it.connectionPhases + (
                                id to AndroidAdbConnectPhase.AwaitingAuthorization(waitedSeconds)
                                ),
                        )
                    }
                    delay(minOf(AUTHORIZE_RETRY_MS, AUTHORIZE_TIMEOUT_MS - waited))
                }
            }
        } catch (cancelled: CancellationException) {
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.host.connect_phase",
                    mapOf(
                        "candidate_id" to id,
                        "host" to configuration.host,
                        "port" to configuration.port,
                        "phase" to "cancelled",
                        "elapsed_ms" to (SystemClock.elapsedRealtime() - started),
                    ),
                )
            }
            state.update {
                it.copy(busy = false, connectionPhases = it.connectionPhases - id)
            }
            throw cancelled
        }
    }

    /** Stop the foreground scan; a cancelled pass never publishes its partial list. */
    private fun cancelScan() {
        if (!state.value.scanning) return
        scanJob?.cancel()
        scanJob = null
        state.update { it.copy(scanning = false) }
    }

    /** 取消 the row's attempt; a canceled attempt is not a failure and not a success. */
    private fun cancelConnection() {
        val activeID = state.value.connectionPhases.entries
            .firstOrNull { it.value.inProgress }
            ?.key
        connectJob?.cancel()
        connectJob = null
        if (activeID == null) return
        server.cancel()
        state.update {
            it.copy(busy = false, connectionPhases = it.connectionPhases - activeID)
        }
    }

    private fun publishConnectionFailure(id: String, message: String) {
        state.update {
            it.copy(
                status = message,
                failed = true,
                busy = false,
                connectionPhases = it.connectionPhases + (id to AndroidAdbConnectPhase.Failed(message)),
            )
        }
    }

    private fun authorizationTimeoutMessage(): String =
        "等待调试授权超时（已等待 90 秒）。请在电视上确认显示“允许调试”的提示；若没有提示，" +
            "请在电视的开发者选项里撤销 USB 调试授权后重试。"

    private fun perform(pending: String, block: suspend () -> String) {
        if (state.value.busy) return
        state.update { it.copy(busy = true, failed = false, status = pending.ifEmpty { it.status }) }
        scope.launch {
            val (text, failed) = try {
                block() to false
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                (failure.message ?: "Android ADB 操作失败") to true
            }
            state.update { snapshot(it).copy(status = text, failed = failed, busy = false) }
        }
    }

    private fun snapshot(current: AndroidAdbFacts): AndroidAdbFacts {
        val saved = settings.load()
        val changed = saved.enabled != current.enabled || saved.host != current.host || saved.port != current.port
        return current.copy(
            available = true,
            enabled = saved.enabled,
            host = saved.host,
            port = saved.port,
            revision = if (changed) current.revision + 1 else current.revision,
        )
    }

    private fun configuration(draft: AndroidAdbDraft, forceEnabled: Boolean = false): AdbConfiguration {
        var rawHost = draft.host.trim().replace('：', ':')
        var rawPort = draft.port.trim()
        val colon = rawHost.lastIndexOf(':')
        if (colon > 0 && !rawHost.contains(']') && rawHost.indexOf(':') == colon) {
            val suffix = rawHost.substring(colon + 1).trim()
            val parsed = suffix.toIntOrNull()?.takeIf { it in 1..65535 }
            if (parsed != null) {
                rawHost = rawHost.substring(0, colon).trim()
                rawPort = parsed.toString()
            }
        }
        val port = rawPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw AdbFailure("端口必须是 1–65535")
        return AdbConfiguration(forceEnabled || draft.enabled, rawHost, port)
    }

    companion object {
        private const val PREFERENCES = "phone-dsh.android-adb"
        private const val TV_ENDPOINTS_KEY = "tv_endpoints_v1"
        private const val RECEIPTS = "android-adb-receipts"
        private const val TRANSFERS_DIR = "adb-transfers"

        /** iOS `TVConnector` waits 90 s for the TV's debugging authorization. */
        private const val AUTHORIZE_TIMEOUT_MS: Long = 90_000
        private const val AUTHORIZE_RETRY_MS: Long = 2_000

        /** Show the authorization hint once the handshake pauses waiting on the TV. */
        private const val AUTHORIZE_PROMPT_HINT_DELAY_MS: Long = 1_500

        @Volatile
        private var instance: AndroidAdbHost? = null

        fun get(context: Context): AndroidAdbHost =
            instance ?: synchronized(this) {
                instance ?: AndroidAdbHost(context.applicationContext).also { instance = it }
            }
    }
}
