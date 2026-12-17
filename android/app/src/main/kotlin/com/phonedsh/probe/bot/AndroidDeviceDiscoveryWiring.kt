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
import com.phonedsh.ui.page.AndroidAdbDraft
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
import kotlinx.coroutines.isActive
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
    /** The live Metalio session's host, if any (iOS `MetalioTransferModel.activeHost`). */
    private val metalioActiveHostProvider: () -> String? = { null },
    /** The Metalio transfer controller, for reconnecting an already-paired e-ink candidate in place. */
    private val metalioControllerProvider: () -> com.phonedsh.probe.metalio.MetalioTransferController? = { null },
    private val pollIntervalMs: Long = 250L,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectPhases = MutableStateFlow<Map<String, BotDeviceConnectPhase>>(emptyMap())
    val connectPhases: StateFlow<Map<String, BotDeviceConnectPhase>> = _connectPhases.asStateFlow()

    private val _nearbyCandidates = MutableStateFlow<List<DiscoverNearbyCandidate>>(emptyList())
    val nearbyCandidates: StateFlow<List<DiscoverNearbyCandidate>> = _nearbyCandidates.asStateFlow()

    private val _nearbyScanning = MutableStateFlow(false)
    val nearbyScanning: StateFlow<Boolean> = _nearbyScanning.asStateFlow()

    /** Bound-unit reconnects in flight and their last failure, keyed by Bot id (iOS `reconnectingUnitID` / `unitErrors`). */
    data class BoundUnitState(
        val reconnecting: Set<String> = emptySet(),
        val errors: Map<String, String> = emptyMap(),
    )

    private val _boundUnitState = MutableStateFlow(BoundUnitState())
    val boundUnitState: StateFlow<BoundUnitState> = _boundUnitState.asStateFlow()

    private var nearbyScanJob: Job? = null
    private val connectJobs = ConcurrentHashMap<String, Job>()

    // ------------------------------------------------------------------
    // 附近设备 live scan
    // ------------------------------------------------------------------

    fun startDiscoverNearbyScan() {
        nearbyScanJob?.cancel()
        _nearbyScanning.value = true
        nearbyScanJob = scope.launch {
            // Each scan ends after its timeout; scan again while 发现 is open so a
            // device switched on later still shows up (iOS auto re-scan, 18 s).
            var first = true
            while (isActive) {
                if (!first) {
                    delay(NEARBY_RESCAN_MS)
                    val busy = _connectPhases.value.values.any {
                        it is BotDeviceConnectPhase.Connecting || it is BotDeviceConnectPhase.WaitingAuth
                    }
                    if (busy) continue
                }
                val keep = !first
                first = false
                scanNearbyOnce(keepOnFailure = keep)
            }
        }
    }

    private suspend fun scanNearbyOnce(keepOnFailure: Boolean) {
        _nearbyScanning.value = true
        run {
            try {
                val request = BotDeviceDiscoveryRequest(
                    categories = BotDeviceDiscoveryRequest.DEFAULT_CATEGORIES,
                    timeoutMs = BotDeviceDiscoveryRequest.DEFAULT_TIMEOUT_MS,
                )
                val snapshot = discoveryHost.discover(request)
                val mapped = snapshot.candidates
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
                            connectedBotId = (_connectPhases.value[item.id] as? BotDeviceConnectPhase.Connected)?.botId,
                        )
                    }
                val adbFacts = androidAdbHostProvider()?.facts?.value
                val activeAdbHost = adbFacts?.takeIf { it.enabled && it.host.isNotBlank() }?.host
                val bleDevices = bleDevicesProvider()?.facts?.value?.devices.orEmpty()
                    .filter { it.phase == BluetoothDevicePhase.CONNECTED || it.state == "已连接" }
                val connectedBleIds = bleDevices.mapTo(HashSet()) { it.id.trim().lowercase(Locale.ROOT) }
                val connectedBleNames = (
                    bleDevices.map { it.name } +
                        deviceBotRegistryProvider()?.connectedBoardNames.orEmpty()
                    ).map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                val connectedIds = snapshot.connected.map { it.id.trim().lowercase(Locale.ROOT) }.toSet()
                val connectedAddresses = snapshot.connected.mapNotNull {
                    it.endpoint?.trim()?.substringBefore(':')?.lowercase(Locale.ROOT)?.takeIf { a -> a.isNotEmpty() }
                }.toSet()
                _nearbyCandidates.value = filterOutConnectedNearby(
                    candidates = mapped,
                    connectedIds = connectedIds,
                    connectedAddresses = connectedAddresses,
                    activeMetalioHost = metalioActiveHostProvider(),
                    activeAdbHost = activeAdbHost,
                    connectedBleIds = connectedBleIds,
                    connectedBleNames = connectedBleNames,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                if (!keepOnFailure) _nearbyCandidates.value = emptyList()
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
    ) {
        // iOS: a connected row's 去对话 opens its Bot; it never reconnects.
        candidate.connectedBotId?.takeIf { it.isNotBlank() }?.let {
            onConnectedBot(it)
            return
        }
        connectNearbyCandidate(candidate, onConnectedBot, onHandoff)
    }

    private fun connectNearbyCandidate(
        candidate: DiscoverNearbyCandidate,
        onConnectedBot: (String) -> Unit,
        onHandoff: (DeviceConnectHandoff) -> Unit,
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
            // iOS `DeviceDiscoveryCoordinator.connect`: an e-ink unit this phone already
            // paired reconnects in place (row shows 正在重连… → 去对话); only an unpaired
            // one, or one that rejects the saved pairing, opens the pairing page.
            val bound = enrolledMetalioDevice(candidate)
            val controller = metalioControllerProvider()
            if (bound == null || controller == null) {
                clearPhase(candidate.id)
                onHandoff(DeviceConnectHandoff.OpenMetalioLanConnect(candidate))
                return
            }
            setPhase(candidate.id, BotDeviceConnectPhase.Connecting)
            connectJobs[candidate.id] = scope.launch {
                try {
                    reconnectEnrolledMetalio(candidate, bound, controller, onConnectedBot, onHandoff)
                } finally {
                    connectJobs.remove(candidate.id)
                }
            }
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

    /** The saved open-device pairing for [candidate]'s host, if this phone has one. */
    private fun enrolledMetalioDevice(candidate: BotUICandidateDevice): com.phonedsh.probe.metalio.BoundMetalioDevice? {
        val host = candidate.address?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val devices = metalioControllerProvider()?.state?.value?.boundDevices.orEmpty()
        return devices.firstOrNull { device ->
            !device.isStock && !device.url.isNullOrBlank() && (
                device.host.trim().lowercase(Locale.ROOT) == host ||
                    device.url.lowercase(Locale.ROOT).contains("//$host")
                )
        }
    }

    private suspend fun reconnectEnrolledMetalio(
        candidate: BotUICandidateDevice,
        bound: com.phonedsh.probe.metalio.BoundMetalioDevice,
        controller: com.phonedsh.probe.metalio.MetalioTransferController,
        onConnectedBot: (String) -> Unit,
        onHandoff: (DeviceConnectHandoff) -> Unit,
    ) {
        val result = controller.connect(bound.url ?: bound.host)
        val snapshot = result.getOrNull()
        if (snapshot == null) {
            val error = result.exceptionOrNull()
            if (metalioNeedsPairing(error)) {
                // The unit was reset or rejects the saved pin/token: pair again.
                clearPhase(candidate.id)
                withContext(Dispatchers.Main.immediate) {
                    onHandoff(DeviceConnectHandoff.OpenMetalioLanConnect(candidate))
                }
            } else {
                setPhase(candidate.id, BotDeviceConnectPhase.Failed(error?.message?.take(80) ?: "连接墨水屏失败"))
            }
            return
        }
        val label = controller.state.value.deviceTitle.ifBlank { candidate.name }
        val botId = deviceBotRegistryProvider()?.ensureMetalioBot(host = snapshot.host, label = label)
        if (botId.isNullOrBlank()) {
            setPhase(candidate.id, BotDeviceConnectPhase.Failed("已连接墨水屏，但创建设备 Bot 失败"))
            return
        }
        setPhase(candidate.id, BotDeviceConnectPhase.Connected(botId))
        removeFromNearby(candidate.id)
        withContext(Dispatchers.Main.immediate) { onConnectedBot(botId) }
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
                        withContext(Dispatchers.Main.immediate) { onConnectedBot(botId) }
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
            withContext(Dispatchers.Main.immediate) { onConnectedBot(botId) }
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
            withContext(Dispatchers.Main.immediate) { onConnectedBot(botId) }
        } else {
            clearPhase(candidate.id)
            withContext(Dispatchers.Main.immediate) {
                onHandoff(DeviceConnectHandoff.OpenConnectionPage(candidate))
            }
        }
    }

    /**
     * A device that just connected leaves 附近设备: it now lives under 我的设备
     * (iOS `nearbyCandidates.removeAll { $0.id == candidate.id }` after `.connected`).
     */
    private fun removeFromNearby(candidateId: String) {
        _nearbyCandidates.update { list -> list.filterNot { it.id == candidateId } }
    }

    private fun setPhase(candidateId: String, phase: BotDeviceConnectPhase) {
        _connectPhases.update { it + (candidateId to phase) }
        _nearbyCandidates.update { list ->
            if (phase is BotDeviceConnectPhase.Connected) {
                // Connected devices leave 附近设备 immediately; in-chat device_connect cards
                // still read `_connectPhases` to show 去对话.
                list.filterNot { it.id == candidateId }
            } else {
                list.map { item ->
                    if (item.id != candidateId) return@map item
                    when (phase) {
                        is BotDeviceConnectPhase.Connecting,
                        is BotDeviceConnectPhase.WaitingAuth,
                        -> item.copy(connecting = true, error = null)
                        is BotDeviceConnectPhase.Failed -> item.copy(connecting = false, error = phase.message)
                        is BotDeviceConnectPhase.Connected -> item
                    }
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

    // ------------------------------------------------------------------
    // Bound unit actions (iOS `reconnectBoundUnit` / `deleteSingleBoundUnit`)
    // ------------------------------------------------------------------

    /**
     * Reconnects only [unit]'s own hardware: a TV checks and re-activates its saved
     * endpoint, a XiaoZhi board reconnects its own BLE peripheral, a Metalio unit
     * runs [metalioReconnect] (which returns an error message, or null on success).
     */
    fun reconnectBoundUnit(
        unit: BoundHardwareInstance,
        metalioReconnect: suspend (BoundHardwareInstance) -> String? = { "Metalio 不可用" },
    ): Job? {
        if (unit.botId in _boundUnitState.value.reconnecting) return null
        _boundUnitState.update {
            it.copy(reconnecting = it.reconnecting + unit.botId, errors = it.errors - unit.botId)
        }
        return scope.launch {
            val error = try {
                when (unit.device) {
                    DiscoverDevice.ANDROID_TV -> reconnectTv(unit)
                    DiscoverDevice.XIAOZHI_LINK -> reconnectBoard(unit)
                    DiscoverDevice.METALIO_EINK -> metalioReconnect(unit)
                    else -> null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                err.message?.take(80) ?: "重新连接失败"
            }
            // The row shows what to check in plain words; the raw reason goes to the log.
            val shown = error?.takeIf { it.isNotBlank() }?.let { raw ->
                android.util.Log.w("pdsh.discover", "reconnect ${unit.device} failed: $raw")
                plainReconnectError(unit.device, raw)
            }
            _boundUnitState.update {
                it.copy(
                    reconnecting = it.reconnecting - unit.botId,
                    errors = if (shown == null) it.errors - unit.botId else it.errors + (unit.botId to shown),
                )
            }
        }
    }

    private fun plainReconnectError(device: DiscoverDevice, raw: String): String = when (device) {
        DiscoverDevice.ANDROID_TV -> "没连上电视，请确认电视已开机、和手机在同一 Wi‑Fi，并开着无线调试。"
        DiscoverDevice.XIAOZHI_LINK -> "没连上小智，请确认它已开机并靠近手机。"
        DiscoverDevice.METALIO_EINK -> {
            val r = raw.lowercase()
            if ("配对" in raw || "授权" in raw || "unauthor" in r || "401" in r || "pin" in r) {
                "需要重新配对，请在墨水屏上点允许。"
            } else if ("忙" in raw || "busy" in r) {
                "墨水屏正忙，稍后再试。"
            } else {
                "没连上墨水屏，请确认它已开机，并和手机在同一 Wi‑Fi。"
            }
        }
        else -> "没连上设备，请确认它已开机并靠近手机。"
    }

    private suspend fun reconnectTv(unit: BoundHardwareInstance): String? {
        val adbHost = androidAdbHostProvider() ?: return "Android ADB 不可用"
        val deviceId = deviceBotRegistryProvider()?.androidTvDeviceId(unit.botId)
        val endpoint = deviceId?.let { adbHost.endpointForDevice(it) }
            ?: return "找不到这台电视保存的地址，请手动输入 IP / 端口"
        withContext(Dispatchers.Main.immediate) {
            adbHost.handle(
                PdshHostAction.AndroidAdbCheck(
                    AndroidAdbDraft(enabled = true, host = endpoint.host, port = endpoint.port.toString()),
                ),
            )
        }
        val deadline = System.currentTimeMillis() + 35_000L
        while (System.currentTimeMillis() < deadline) {
            val facts = adbHost.facts.value
            if (!facts.busy) {
                if (facts.failed) return facts.status.ifBlank { "连接电视失败" }
                if (facts.enabled && facts.host == endpoint.host && facts.port == endpoint.port) return null
            }
            delay(pollIntervalMs)
        }
        return "连接电视超时，请确认电视已允许调试授权"
    }

    private suspend fun reconnectBoard(unit: BoundHardwareInstance): String? {
        val boardName = deviceBotRegistryProvider()?.tonoLinkBoardName(unit.botId)
            ?: unit.hardwareLabel.takeIf { it.isNotBlank() }
        val failure = "未能连接到小智 Link，请确认设备已通电并靠近手机后重试。"
        val bleDevices = bleDevicesProvider() ?: return failure
        val target = bleDevices.facts.value.devices.firstOrNull {
            boardName != null && it.name.equals(boardName, ignoreCase = true)
        } ?: return failure
        withContext(Dispatchers.Main.immediate) {
            bleDevices.handle(PdshHostAction.BluetoothConnect(target.id))
        }
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            val dev = bleDevices.facts.value.devices.firstOrNull { it.id == target.id }
            if (dev?.phase == BluetoothDevicePhase.CONNECTED) {
                deviceBotRegistryProvider()?.markBoardConnected(dev.name)
                return null
            }
            if (dev?.phase == BluetoothDevicePhase.UNAVAILABLE) return dev.state.ifBlank { failure }
            delay(pollIntervalMs)
        }
        return failure
    }

    /**
     * Deletes only [unit]'s hardware binding and its dedicated Bot, never a sibling's.
     * [deleteBot] removes the Bot from the roster; [onLastMetalioRemoved] clears the
     * saved Metalio host once no Metalio Bot is left (iOS `disconnect(clearingSavedHost: true)`).
     */
    fun deleteBoundUnit(
        unit: BoundHardwareInstance,
        deleteBot: (String) -> Unit,
        onLastMetalioRemoved: () -> Unit = {},
    ) {
        val registry = deviceBotRegistryProvider()
        when (unit.device) {
            DiscoverDevice.ANDROID_TV -> {
                val deviceId = registry?.androidTvDeviceId(unit.botId)
                androidAdbHostProvider()?.forgetDeviceEndpoint(deviceId)
            }
            DiscoverDevice.XIAOZHI_LINK -> {
                val boardName = registry?.tonoLinkBoardName(unit.botId)
                if (boardName != null) {
                    registry.markBoardDisconnected(boardName)
                    val ble = bleDevicesProvider()
                    ble?.facts?.value?.devices
                        ?.filter { it.name.equals(boardName, ignoreCase = true) }
                        ?.forEach { ble.handle(PdshHostAction.BluetoothDisconnect(it.id)) }
                }
            }
            else -> Unit
        }
        registry?.unbindBot(unit.botId)
        deleteBot(unit.botId)
        _boundUnitState.update { it.copy(errors = it.errors - unit.botId) }
        if (unit.device == DiscoverDevice.METALIO_EINK && registry?.allMetalioBotIds().isNullOrEmpty()) {
            onLastMetalioRemoved()
        }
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

        val metalioActive = metalioActiveHostProvider()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val metalioBotCount = registry.allMetalioBotIds().size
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
                    val deviceId = registry.metalioDeviceId(entry.id).orEmpty()
                    // iOS `isDeviceOnline`: the live session is this unit when it is the
                    // only Metalio Bot, or when the live host names this unit's device.
                    val online = metalioActive.isNotEmpty() && (
                        metalioBotCount == 1 ||
                            (deviceId.isNotBlank() && metalioActive.contains(deviceId.lowercase(Locale.ROOT)))
                        )
                    out += BoundHardwareInstance(
                        device = DiscoverDevice.METALIO_EINK,
                        deviceKey = key,
                        botId = entry.id,
                        displayName = entry.name,
                        hardwareLabel = deviceId,
                        online = online,
                        detailSummary = registry.metalioDeviceId(entry.id).orEmpty(),
                    )
                }
            }
        }
        val unitState = _boundUnitState.value
        return out.map { unit ->
            unit.copy(
                reconnecting = unit.botId in unitState.reconnecting,
                reconnectError = unitState.errors[unit.botId],
            )
        }
    }

    private fun adbHostProvider(): AndroidAdbHost? = androidAdbHostProvider()

    companion object {
        /** iOS `ConnectorsPage.startAutoRescan`: 18 s between scans while 发现 is open. */
        private const val NEARBY_RESCAN_MS: Long = 18_000

        /**
         * Removes candidates that are already actively connected so 附近设备 only shows
         * devices that still need to be connected.
         */
        internal fun filterOutConnectedNearby(
            candidates: List<DiscoverNearbyCandidate>,
            connectedIds: Set<String> = emptySet(),
            connectedAddresses: Set<String> = emptySet(),
            activeMetalioHost: String? = null,
            activeAdbHost: String? = null,
            connectedBleIds: Set<String> = emptySet(),
            connectedBleNames: Set<String> = emptySet(),
            onlineBoundUnits: List<BoundHardwareInstance> = emptyList(),
        ): List<DiscoverNearbyCandidate> {
            val metalioHost = activeMetalioHost?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val adbHost = activeAdbHost?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val onlineLabels = onlineBoundUnits
                .filter { it.online }
                .map { it.hardwareLabel.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toSet()
            val onlineMetalio = onlineBoundUnits.any { it.online && it.device == DiscoverDevice.METALIO_EINK }
            return candidates.filterNot { candidate ->
                if (!candidate.connectedBotId.isNullOrBlank()) return@filterNot true
                val id = candidate.id.trim().lowercase(Locale.ROOT)
                val addr = candidate.address?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val name = candidate.name.trim().lowercase(Locale.ROOT)
                val peripheral = candidate.peripheralId?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (id in connectedIds) return@filterNot true
                if (addr.isNotEmpty() && addr in connectedAddresses) return@filterNot true
                val category = candidate.category.lowercase(Locale.ROOT)
                when {
                    category == "metalio" || isMetalioLanCandidate(candidate.name, candidate.address, candidate.id) -> {
                        (metalioHost.isNotEmpty() && (
                            addr == metalioHost ||
                                id.contains(metalioHost) ||
                                (addr.isNotEmpty() && metalioHost.contains(addr))
                            )) ||
                            (onlineMetalio && addr.isNotEmpty() && onlineLabels.any { it == addr || it.contains(addr) || addr.contains(it) })
                    }
                    category == "tv" -> {
                        (adbHost.isNotEmpty() && addr == adbHost) ||
                            (addr.isNotEmpty() && onlineLabels.any { it == addr || it.startsWith("$addr:") })
                    }
                    category == "ble" || category == "board" -> {
                        (peripheral.isNotEmpty() && peripheral in connectedBleIds) ||
                            (name.isNotEmpty() && name in connectedBleNames) ||
                            (name.isNotEmpty() && name in onlineLabels)
                    }
                    else -> false
                }
            }
        }

        /** 401/403 or a pin/token problem: the saved pairing is no longer valid. */
        internal fun metalioNeedsPairing(error: Throwable?): Boolean {
            var current = error
            while (current != null) {
                if (current is com.phonedsh.probe.opendevice.OpenDeviceLanException) {
                    if (current.errorCode == "unauthorized" || current.errorCode == "forbidden") return true
                    val tls = current.tlsDiagnosticCode?.lowercase(Locale.ROOT).orEmpty()
                    if ("pin" in tls || "spki" in tls) return true
                }
                val message = current.message.orEmpty()
                if ("注册包" in message || "SPKI" in message) return true
                current = current.cause
            }
            return false
        }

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
