// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import com.phonedsh.bot.devicebot.BotCandidateDeviceItem
import com.phonedsh.bot.devicebot.BotConnectedDeviceItem
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest
import com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot
import com.phonedsh.bot.devicebot.DeviceBotKey
import com.phonedsh.probe.AndroidAdbHost
import com.phonedsh.probe.AndroidBleDevices
import com.phonedsh.probe.AndroidLanDiscovery
import com.phonedsh.probe.blelink.AndroidDeviceBotRegistry
import com.phonedsh.ui.bot.page.chat.BotDeviceConnectPhase
import com.phonedsh.ui.bot.state.BotRosterEntry
import com.phonedsh.ui.bot.state.BotUICandidateDevice
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.AndroidAdbCandidate
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import com.phonedsh.ui.page.AndroidAdbConnectPhase
import com.phonedsh.ui.page.BluetoothDeviceFact
import com.phonedsh.ui.page.BluetoothDevicePhase
import com.phonedsh.ui.page.BoundHardwareInstance
import com.phonedsh.ui.page.DiscoverDevice
import com.phonedsh.ui.page.DiscoverNearbyCandidate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.withContext

/**
 * App-side live-discovery coordinator for `发现 → 设备` (`附近设备`), the in-category
 * inline scans, and the 1 hardware <-> 1 Bot bound-unit section on Android.
 *
 * The Bot tool host itself stays [AndroidDeviceDiscoveryHost]; this class only merges its
 * live snapshot into UI state and runs the native candidate → pairing → Bot creation flow.
 */
internal class AndroidDeviceDiscoveryWiring(
    private val appContext: Context,
    private val discoveryHost: AndroidDeviceDiscoveryHost,
    private val deviceBotRegistryProvider: () -> AndroidDeviceBotRegistry?,
    private val rosterProvider: () -> List<BotRosterEntry>,
    private val androidAdbHostProvider: () -> AndroidAdbHost?,
    private val bleDevicesProvider: () -> AndroidBleDevices?,
    private val lanDiscoveryProvider: () -> AndroidLanDiscovery?,
    private val tvScannerOverride: (suspend () -> List<BotCandidateDeviceItem>)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectPhases = MutableStateFlow<Map<String, BotDeviceConnectPhase>>(emptyMap())
    val connectPhases: StateFlow<Map<String, BotDeviceConnectPhase>> = _connectPhases.asStateFlow()

    private val _nearbyCandidates = MutableStateFlow<List<DiscoverNearbyCandidate>>(emptyList())
    val nearbyCandidates: StateFlow<List<DiscoverNearbyCandidate>> = _nearbyCandidates.asStateFlow()

    private val _nearbyScanning = MutableStateFlow(false)
    val nearbyScanning: StateFlow<Boolean> = _nearbyScanning.asStateFlow()

    private var nearbyScanJob: Job? = null
    private val connectJobs = ConcurrentHashMap<String, Job>()

    // ------------------------------------------------------------------
    // 附近设备 live scan
    // ------------------------------------------------------------------

    fun startDiscoverNearbyScan() {
        nearbyScanJob?.cancel()
        _nearbyScanning.value = true
        nearbyScanJob = scope.launch {
            try {
                val request = BotDeviceDiscoveryRequest(
                    categories = BotDeviceDiscoveryRequest.DEFAULT_CATEGORIES,
                    timeoutMs = BotDeviceDiscoveryRequest.DEFAULT_TIMEOUT_MS,
                )
                val snapshot = discoveryHost.discover(request)
                _nearbyCandidates.value = snapshot.candidates
                    .map { item ->
                        DiscoverNearbyCandidate(
                            id = item.id,
                            name = item.name,
                            category = item.category,
                            transport = item.transport,
                            address = item.address,
                            port = item.port,
                            peripheralId = item.peripheralId,
                            connecting = _connectPhases.value[item.id].let {
                                it is BotDeviceConnectPhase.Connecting || it is BotDeviceConnectPhase.WaitingAuth
                            },
                            error = (_connectPhases.value[item.id] as? BotDeviceConnectPhase.Failed)?.message,
                            verifiedProtocol = true,
                        )
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                _nearbyCandidates.value = emptyList()
            } finally {
                _nearbyScanning.value = false
            }
        }
    }

    fun stopDiscoverNearbyScan() {
        nearbyScanJob?.cancel()
        nearbyScanJob = null
        _nearbyScanning.value = false
    }

    // ------------------------------------------------------------------
    // Native Connect -> pairing -> Device Bot (no Worker round-trip)
    // ------------------------------------------------------------------

    /** Direct UI handoff when a candidate needs a dedicated connection page. */
    sealed interface DeviceConnectHandoff {
        data class OpenMetalioLanConnect(val candidate: BotUICandidateDevice) : DeviceConnectHandoff
        data class OpenConnectionPage(val candidate: BotUICandidateDevice) : DeviceConnectHandoff
    }

    fun connectNearby(
        candidate: DiscoverNearbyCandidate,
        onConnectedBot: (String) -> Unit = {},
        onHandoff: (DeviceConnectHandoff) -> Unit = {},
    ) = connectCandidate(
        candidate = BotUICandidateDevice(
            id = candidate.id,
            name = candidate.name,
            category = candidate.category,
            transport = candidate.transport,
            address = candidate.address,
            port = candidate.port,
            peripheralId = candidate.peripheralId,
        ),
        onConnectedBot = onConnectedBot,
        onHandoff = onHandoff,
    )

    fun connectCandidate(
        candidate: BotUICandidateDevice,
        onConnectedBot: (String) -> Unit = {},
        onHandoff: (DeviceConnectHandoff) -> Unit = {},
    ) {
        connectJobs[candidate.id]?.cancel()
        val category = candidate.category.lowercase(Locale.ROOT)
        if (category == "metalio" || isMetalioLanCandidate(candidate.name, candidate.address, candidate.id)) {
            clearPhase(candidate.id)
            onHandoff(DeviceConnectHandoff.OpenMetalioLanConnect(candidate))
            return
        }
        if (category !in setOf("tv", "board", "ble")) {
            clearPhase(candidate.id)
            onHandoff(DeviceConnectHandoff.OpenConnectionPage(candidate))
            return
        }
        setPhase(candidate.id, BotDeviceConnectPhase.Connecting)
        connectJobs[candidate.id] = scope.launch {
            try {
                when (category) {
                    "tv" -> connectAndroidTv(candidate, onConnectedBot, onHandoff)
                    "board" -> connectBoard(candidate, onConnectedBot)
                    "ble" -> connectBle(candidate, onConnectedBot, onHandoff)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                setPhase(
                    candidate.id,
                    BotDeviceConnectPhase.Failed(err.message?.take(80) ?: "连接失败"),
                )
            } finally {
                connectJobs.remove(candidate.id)
            }
        }
    }

    fun removeMetalioNearbyForHost(host: String) {
        val normalized = host.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return
        _nearbyCandidates.update { list ->
            list.filterNot { item ->
                item.category.equals("metalio", ignoreCase = true) && (
                    item.address?.trim()?.lowercase(Locale.ROOT) == normalized ||
                        item.id.lowercase(Locale.ROOT).contains(normalized)
                    )
            }
        }
    }

    private suspend fun connectAndroidTv(
        candidate: BotUICandidateDevice,
        onConnectedBot: (String) -> Unit,
        onHandoff: (DeviceConnectHandoff) -> Unit,
    ) {
        val host = candidate.address?.trim().orEmpty()
        val port = candidate.port ?: 5555
        val adbHost = androidAdbHostProvider()
        if (host.isEmpty() || adbHost == null) {
            clearPhase(candidate.id)
            withContext(Dispatchers.Main.immediate) {
                onHandoff(DeviceConnectHandoff.OpenConnectionPage(candidate))
            }
            return
        }
        val adbCandidate = AndroidAdbCandidate(
            id = candidate.id,
            host = host,
            port = port,
            displayName = candidate.name,
            kind = AndroidAdbCandidateKind.ANDROID_TV,
            controllable = true,
        )
        withContext(Dispatchers.Main.immediate) {
            adbHost.handle(PdshHostAction.AndroidAdbConnect(adbCandidate))
        }
        val deadline = System.currentTimeMillis() + 35_000L
        while (System.currentTimeMillis() < deadline) {
            when (val phase = adbHost.facts.value.connectionPhases[adbCandidate.id]) {
                is AndroidAdbConnectPhase.AwaitingAuthorization ->
                    setPhase(candidate.id, BotDeviceConnectPhase.WaitingAuth(phase.elapsedSeconds))
                is AndroidAdbConnectPhase.Connected -> {
                    val deviceId = if (port == 5555) host else "$host:$port"
                    val label = phase.model.ifBlank { candidate.name }
                    val botId = deviceBotRegistryProvider()?.ensureAndroidTvBot(deviceId, label)
                    if (!botId.isNullOrBlank()) {
                        setPhase(candidate.id, BotDeviceConnectPhase.Connected(botId))
                        removeFromNearby(candidate.id)
                        onConnectedBot(botId)
                    } else {
                        setPhase(
                            candidate.id,
                            BotDeviceConnectPhase.Failed("已连接电视，但创建设备 Bot 失败"),
                        )
                    }
                    return
                }
                is AndroidAdbConnectPhase.Failed -> {
                    setPhase(candidate.id, BotDeviceConnectPhase.Failed(phase.message))
                    return
                }
                else -> Unit
            }
            delay(250L)
        }
        setPhase(
            candidate.id,
            BotDeviceConnectPhase.Failed("连接超时，请确认电视已允许调试授权"),
        )
    }

    private suspend fun connectBoard(
        candidate: BotUICandidateDevice,
        onConnectedBot: (String) -> Unit,
    ) {
        val bleDevices = bleDevicesProvider()
        val peripheralId = candidate.peripheralId
        if (bleDevices != null && !peripheralId.isNullOrBlank()) {
            withContext(Dispatchers.Main.immediate) {
                bleDevices.handle(PdshHostAction.BluetoothConnect(peripheralId))
            }
            val deadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadline) {
                val dev = bleDevices.facts.value.devices.firstOrNull { it.id == peripheralId }
                if (dev?.phase == BluetoothDevicePhase.CONNECTED) break
                if (dev?.phase == BluetoothDevicePhase.UNAVAILABLE) {
                    setPhase(
                        candidate.id,
                        BotDeviceConnectPhase.Failed(dev.state.ifBlank { "蓝牙连接失败" }),
                    )
                    return
                }
                delay(250L)
            }
        }
        val registry = deviceBotRegistryProvider()
        val botId = registry?.ensureBoard(candidate.name)
        if (!botId.isNullOrBlank()) {
            registry.markBoardConnected(candidate.name)
            setPhase(candidate.id, BotDeviceConnectPhase.Connected(botId))
            removeFromNearby(candidate.id)
            onConnectedBot(botId)
        } else {
            setPhase(candidate.id, BotDeviceConnectPhase.Failed("连接小智Link 失败"))
        }
    }

    private suspend fun connectBle(
        candidate: BotUICandidateDevice,
        onConnectedBot: (String) -> Unit,
        onHandoff: (DeviceConnectHandoff) -> Unit,
    ) {
        val bleDevices = bleDevicesProvider()
        val peripheralId = candidate.peripheralId
        if (bleDevices == null || peripheralId.isNullOrBlank()) {
            clearPhase(candidate.id)
            withContext(Dispatchers.Main.immediate) {
                onHandoff(DeviceConnectHandoff.OpenConnectionPage(candidate))
            }
            return
        }
        withContext(Dispatchers.Main.immediate) {
            bleDevices.handle(PdshHostAction.BluetoothConnect(peripheralId))
        }
        val deadline = System.currentTimeMillis() + 15_000L
        var matched: BluetoothDeviceFact? = null
        while (System.currentTimeMillis() < deadline) {
            val dev = bleDevices.facts.value.devices.firstOrNull { it.id == peripheralId }
            if (dev?.phase == BluetoothDevicePhase.CONNECTED) {
                matched = dev
                break
            }
            if (dev?.phase == BluetoothDevicePhase.UNAVAILABLE) {
                setPhase(candidate.id, BotDeviceConnectPhase.Failed(dev.state.ifBlank { "蓝牙连接失败" }))
                return
            }
            delay(250L)
        }
        if (matched == null) {
            setPhase(candidate.id, BotDeviceConnectPhase.Failed("蓝牙连接超时，请确认设备已开机"))
            return
        }
        val registry = deviceBotRegistryProvider()
        val botId = registry?.let { reg ->
            DeviceBotKey.gatt(peripheralId)?.let { reg.botId(it) }
                ?: DeviceBotKey.link(matched.name)?.let { reg.botId(it) }
        }
        if (!botId.isNullOrBlank()) {
            setPhase(candidate.id, BotDeviceConnectPhase.Connected(botId))
            removeFromNearby(candidate.id)
            onConnectedBot(botId)
        } else {
            clearPhase(candidate.id)
            withContext(Dispatchers.Main.immediate) {
                onHandoff(DeviceConnectHandoff.OpenConnectionPage(candidate))
            }
        }
    }

    private fun setPhase(candidateId: String, phase: BotDeviceConnectPhase) {
        _connectPhases.update { it + (candidateId to phase) }
        _nearbyCandidates.update { list ->
            list.map { item ->
                if (item.id != candidateId) return@map item
                when (phase) {
                    is BotDeviceConnectPhase.Connecting,
                    is BotDeviceConnectPhase.WaitingAuth,
                    -> item.copy(connecting = true, error = null)
                    is BotDeviceConnectPhase.Failed -> item.copy(connecting = false, error = phase.message)
                    is BotDeviceConnectPhase.Connected -> item.copy(connecting = false, error = null)
                }
            }
        }
    }

    private fun clearPhase(candidateId: String) {
        _connectPhases.update { it - candidateId }
        _nearbyCandidates.update { list ->
            list.map { item ->
                if (item.id != candidateId) item else item.copy(connecting = false, error = null)
            }
        }
    }

    private fun removeFromNearby(candidateId: String) {
        _nearbyCandidates.update { list -> list.filterNot { it.id == candidateId } }
    }

    // ------------------------------------------------------------------
    // Bound hardware projection (1 hardware <-> 1 Bot)
    // ------------------------------------------------------------------

    fun boundUnits(): List<BoundHardwareInstance> {
        val registry = deviceBotRegistryProvider() ?: return emptyList()
        val adbFacts = androidAdbHostProvider()?.facts?.value
        val bleFacts = bleDevicesProvider()?.facts?.value
        val connectedBoards = registry.connectedBoardNames.map { it.lowercase(Locale.ROOT) }.toSet()
        val connectedBleNames = bleFacts?.devices.orEmpty()
            .filter { it.phase == BluetoothDevicePhase.CONNECTED || it.state == "已连接" }
            .map { it.name.trim().lowercase(Locale.ROOT) }
            .toSet()

        val out = ArrayList<BoundHardwareInstance>()
        for (entry in rosterProvider()) {
            val keys = registry.keys(entry.id)
            if (keys.isEmpty()) continue
            when {
                registry.isAndroidTvBot(entry.id) -> {
                    val key = keys.firstOrNull { DeviceBotKey.isAndroidTvKey(it) } ?: DeviceBotKey.ANDROID_TV
                    val deviceId = registry.androidTvDeviceId(entry.id)
                    val savedEndpoint = deviceId?.let { adbHostProvider()?.endpointForDevice(it) }
                    val online = adbFacts?.enabled == true && adbFacts.host.isNotBlank() &&
                        (savedEndpoint == null || (adbFacts.host == savedEndpoint.host && adbFacts.port == savedEndpoint.port))
                    out += BoundHardwareInstance(
                        device = DiscoverDevice.ANDROID_TV,
                        deviceKey = key,
                        botId = entry.id,
                        displayName = entry.name,
                        hardwareLabel = savedEndpoint?.let { "${it.host}:${it.port}" } ?: deviceId.orEmpty(),
                        online = online,
                        detailSummary = savedEndpoint?.let { "${it.host}:${it.port}" } ?: deviceId.orEmpty(),
                    )
                }
                registry.isTonoLinkBot(entry.id) -> {
                    val key = keys.firstOrNull {
                        it.startsWith(DeviceBotKey.LEGACY_TONOLINK_PREFIX) || it.startsWith("xiaozhi:")
                    } ?: entry.id
                    val boardName = registry.tonoLinkBoardName(entry.id).orEmpty()
                    val lower = boardName.lowercase(Locale.ROOT)
                    val online = lower.isNotEmpty() && (lower in connectedBleNames || lower in connectedBoards)
                    out += BoundHardwareInstance(
                        device = DiscoverDevice.XIAOZHI_LINK,
                        deviceKey = key,
                        botId = entry.id,
                        displayName = entry.name,
                        hardwareLabel = boardName,
                        online = online,
                        detailSummary = boardName,
                    )
                }
                registry.isMetalioBot(entry.id) -> {
                    val key = keys.firstOrNull { DeviceBotKey.isMetalioKey(it) } ?: DeviceBotKey.METALIO
                    out += BoundHardwareInstance(
                        device = DiscoverDevice.METALIO_EINK,
                        deviceKey = key,
                        botId = entry.id,
                        displayName = entry.name,
                        hardwareLabel = registry.metalioDeviceId(entry.id).orEmpty(),
                        online = false,
                        detailSummary = registry.metalioDeviceId(entry.id).orEmpty(),
                    )
                }
            }
        }
        return out
    }

    private fun adbHostProvider(): AndroidAdbHost? = androidAdbHostProvider()

    companion object {
        internal fun isMetalioLanCandidate(name: String, host: String?, urlOrId: String): Boolean {
            val lowerName = name.trim().lowercase(Locale.ROOT)
            val lowerHost = host?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val lowerUrl = urlOrId.trim().lowercase(Locale.ROOT)
            return lowerName.contains("metalio") ||
                lowerHost.startsWith("metalio") ||
                lowerHost.contains("metalio") ||
                lowerUrl.contains("metalio")
        }

        internal fun nearbyFromSnapshot(snapshot: BotDeviceDiscoverySnapshot): List<DiscoverNearbyCandidate> =
            snapshot.candidates.map { item ->
                DiscoverNearbyCandidate(
                    id = item.id,
                    name = item.name,
                    category = item.category,
                    transport = item.transport,
                    address = item.address,
                    port = item.port,
                    peripheralId = item.peripheralId,
                    verifiedProtocol = true,
                )
            }
    }
}

/** Convenience: bound units for one Discover device category. */
internal fun List<BoundHardwareInstance>.boundUnitsFor(device: DiscoverDevice): List<BoundHardwareInstance> =
    filter { it.device == device }

/** Convenience: nearby candidates for one Discover device category. */
internal fun List<DiscoverNearbyCandidate>.nearbyFor(device: DiscoverDevice): List<DiscoverNearbyCandidate> =
    filter {
        when (device) {
            DiscoverDevice.ANDROID_TV -> it.category.equals("tv", ignoreCase = true)
            DiscoverDevice.XIAOZHI_LINK -> it.category.equals("board", ignoreCase = true)
            DiscoverDevice.METALIO_EINK -> it.category.equals("metalio", ignoreCase = true)
            else -> false
        }
    }

/** True when a connected item still has a live transport (`connected` ≠ `bound`). */
internal fun BotConnectedDeviceItem.isLiveConnected(): Boolean = online
