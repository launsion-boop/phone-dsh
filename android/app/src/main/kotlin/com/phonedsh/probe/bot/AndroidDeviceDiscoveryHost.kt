// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import com.phonedsh.bot.devicebot.BotCandidateDeviceItem
import com.phonedsh.bot.devicebot.BotConnectedDeviceItem
import com.phonedsh.bot.devicebot.BotDeviceConnectCardBuilder
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryHost
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest
import com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot
import com.phonedsh.bot.devicebot.BotDeviceTroubleshootingItem
import com.phonedsh.domain.connector.ble.BleScanPhase
import com.phonedsh.probe.AndroidAdbHost
import com.phonedsh.probe.AndroidBleDevices
import com.phonedsh.probe.AndroidLanDiscovery
import com.phonedsh.probe.AndroidTvDiscovery
import com.phonedsh.probe.BleScanPermissionState
import com.phonedsh.probe.LanScanDriver
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.AndroidAdbCandidate
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import com.phonedsh.ui.page.AndroidAdbConnectPhase
import com.phonedsh.ui.page.AndroidAdbFacts
import com.phonedsh.ui.page.BluetoothDevicePhase
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Live [BotDeviceDiscoveryHost] for Android (`spec/bot/v1/tool-contracts.md` §12).
 *
 * - Always runs live discovery across requested categories (`tv`, `ble`, `lan`) without
 *   auto-pairing or creating a Bot.
 * - Acquires a TTL-backed [AndroidBleDevices.ScanLease] integrated with `reconcile()` so BLE
 *   discovery scans live even when the Bluetooth settings page is not visible, and surfaces
 *   explicit `permission_required` troubleshooting when BLE scan permission or API ≤ 30
 *   location is unavailable.
 * - Reports `connected[]` strictly from live active connections (`BluetoothDevicePhase.CONNECTED`
 *   and active `AndroidAdbConnectPhase.Connected`) — never offline saved/bound profiles.
 * - Cleans up LAN scan via `NonCancellable` in `finally` so `MulticastLock` never leaks on cancel.
 */
internal class AndroidDeviceDiscoveryHost internal constructor(
    private val bleDevicesProvider: () -> AndroidBleDevices?,
    private val adbFactsProvider: () -> AndroidAdbFacts?,
    private val lanDiscoveryProvider: () -> LanScanDriver?,
    private val tvScanner: suspend () -> List<AndroidAdbCandidate>,
    private val boundBotIdLookup: (deviceId: String) -> String? = { null },
    private val bleSettleWindowMs: Long = DEFAULT_BLE_SETTLE_WINDOW_MS,
    private val lanScanDurationMs: Long = DEFAULT_LAN_SCAN_DURATION_MS,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BotDeviceDiscoveryHost {
    constructor(context: Context) : this(
        bleDevicesProvider = { defaultBleDevices(context) },
        adbFactsProvider = { defaultAdbFacts(context) },
        lanDiscoveryProvider = { defaultLanDiscovery(context) },
        tvScanner = { AndroidTvDiscovery(context.applicationContext).scan() },
    )

    private class BleSettledSignal : CancellationException("ble scan settled")

    private data class BleScanOutcome(
        val candidates: List<BotCandidateDeviceItem> = emptyList(),
        val troubleshooting: List<BotDeviceTroubleshootingItem> = emptyList(),
    )

    override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot =
        withContext(ioDispatcher) {
            val categories = request.categories.map { it.lowercase(Locale.ROOT) }.toSet()
            val budgetMs = request.timeoutMs.toLong().coerceIn(
                BotDeviceDiscoveryRequest.MIN_TIMEOUT_MS.toLong(),
                BotDeviceDiscoveryRequest.MAX_TIMEOUT_MS.toLong(),
            )
            coroutineScope {
                val tvDeferred = async {
                    if ("tv" in categories) scanTvs(budgetMs) else emptyList()
                }
                val bleDeferred = async {
                    if ("ble" in categories) scanBle(budgetMs) else BleScanOutcome()
                }
                val lanDeferred = async {
                    if ("lan" in categories) scanLan(minOf(budgetMs, lanScanDurationMs)) else emptyList()
                }
                val bleOutcome = bleDeferred.await()
                val connected = collectLiveConnectedDevices()
                val candidates = tvDeferred.await() + bleOutcome.candidates + lanDeferred.await()
                BotDeviceDiscoverySnapshot(
                    connected = connected,
                    candidates = candidates,
                    troubleshooting = bleOutcome.troubleshooting.takeIf { it.isNotEmpty() },
                )
            }
        }

    /**
     * Collects ONLY devices with an active live transport/session (`bound` ≠ `connected`).
     * Offline saved ADB targets or disconnected BLE devices are deliberately excluded.
     */
    private fun collectLiveConnectedDevices(): List<BotConnectedDeviceItem> {
        val items = ArrayList<BotConnectedDeviceItem>()
        val bleDevices = runCatching { bleDevicesProvider()?.facts?.value?.devices.orEmpty() }
            .getOrDefault(emptyList())
        for (dev in bleDevices) {
            if (dev.phase != BluetoothDevicePhase.CONNECTED) continue
            val id = "ble:${dev.id}"
            val category = BotDeviceConnectCardBuilder.supportedBleCategory(dev.name) ?: "ble"
            val botId = boundBotIdLookup(id)
            items += BotConnectedDeviceItem(
                id = id,
                name = dev.name.ifBlank { dev.id },
                category = category,
                transport = "ble",
                botId = botId,
                bound = botId != null,
                online = true,
            )
        }
        val adbFacts = runCatching { adbFactsProvider() }.getOrNull()
        if (adbFacts != null) {
            val candidatesById = adbFacts.candidates.associateBy { it.id }
            for ((candidateId, phase) in adbFacts.connectionPhases) {
                if (phase !is AndroidAdbConnectPhase.Connected) continue
                val candidate = candidatesById[candidateId]
                val host = candidate?.host?.takeIf { it.isNotBlank() }
                    ?: adbFacts.host.takeIf { it.isNotBlank() }
                    ?: continue
                val port = candidate?.port ?: adbFacts.port.takeIf { it > 0 } ?: 5555
                val endpoint = "$host:$port"
                val id = "adb:$endpoint"
                val botId = boundBotIdLookup(id)
                items += BotConnectedDeviceItem(
                    id = id,
                    name = phase.model.ifBlank { candidate?.displayName?.ifBlank { host } ?: host },
                    category = "tv",
                    transport = "adb",
                    botId = botId,
                    bound = botId != null,
                    online = true,
                    endpoint = endpoint,
                )
            }
        }
        return items
    }

    private suspend fun scanTvs(budgetMs: Long): List<BotCandidateDeviceItem> {
        val found = withTimeoutOrNull(budgetMs) {
            try {
                tvScanner()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }.orEmpty()
        return found.mapNotNull { candidate ->
            if (!candidate.controllable && candidate.kind != AndroidAdbCandidateKind.ANDROID_TV) {
                return@mapNotNull null
            }
            BotCandidateDeviceItem(
                id = "tv:${candidate.id}",
                name = candidate.displayName.ifBlank { candidate.host },
                category = "tv",
                transport = "adb",
                address = candidate.host,
                port = candidate.port,
                online = true,
                connectable = true,
            )
        }
    }

    private suspend fun scanBle(budgetMs: Long): BleScanOutcome {
        val ble = bleDevicesProvider() ?: return BleScanOutcome()
        when (ble.scanPermissionState()) {
            BleScanPermissionState.PERMISSION_REQUIRED -> {
                return BleScanOutcome(
                    troubleshooting = listOf(
                        BotDeviceTroubleshootingItem(
                            code = "permission_required",
                            label = "需要开启蓝牙扫描权限",
                            action = "open_ble_settings",
                        ),
                    ),
                )
            }
            BleScanPermissionState.LOCATION_DISABLED -> {
                return BleScanOutcome(
                    troubleshooting = listOf(
                        BotDeviceTroubleshootingItem(
                            code = "permission_required",
                            label = "请开启定位服务以扫描蓝牙设备",
                            action = "open_ble_settings",
                        ),
                    ),
                )
            }
            BleScanPermissionState.GRANTED -> Unit
        }

        val lease = withContext(mainDispatcher) {
            ble.acquireScan(reason = "discover_devices", ttlMs = budgetMs + LEASE_TTL_GRACE_MS)
        }
        try {
            var latestSnapshot = ble.scanSnapshot.value
            val startedNanos = System.nanoTime()
            try {
                withTimeoutOrNull(budgetMs) {
                    ble.scanSnapshot.collect { snapshot ->
                        latestSnapshot = snapshot
                        when (snapshot.phase) {
                            BleScanPhase.PERMISSION_DENIED,
                            BleScanPhase.BLUETOOTH_OFF,
                            BleScanPhase.UNSUPPORTED,
                            BleScanPhase.FAILED,
                            BleScanPhase.CLEANUP_REQUIRED,
                            BleScanPhase.STOPPED,
                            -> throw BleSettledSignal()
                            BleScanPhase.SCANNING -> {
                                val hasSupported = snapshot.candidates.any {
                                    BotDeviceConnectCardBuilder.supportedBleCategory(it.name) != null
                                }
                                if (hasSupported) {
                                    if (bleSettleWindowMs > 0L) {
                                        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
                                        val remainingMs = (budgetMs - elapsedMs).coerceAtLeast(0L)
                                        delay(minOf(bleSettleWindowMs, remainingMs))
                                    }
                                    latestSnapshot = ble.scanSnapshot.value
                                    throw BleSettledSignal()
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            } catch (_: BleSettledSignal) {
                // Expected early completion when BLE discovery settled or reached terminal state.
            }

            if (latestSnapshot.phase == BleScanPhase.PERMISSION_DENIED) {
                return BleScanOutcome(
                    troubleshooting = listOf(
                        BotDeviceTroubleshootingItem(
                            code = "permission_required",
                            label = "需要开启蓝牙扫描权限",
                            action = "open_ble_settings",
                        ),
                    ),
                )
            }
            if (latestSnapshot.phase == BleScanPhase.BLUETOOTH_OFF) {
                return BleScanOutcome(
                    troubleshooting = listOf(
                        BotDeviceTroubleshootingItem(
                            code = "bluetooth",
                            label = "手机蓝牙未开启，请先打开蓝牙",
                            action = "open_ble_settings",
                        ),
                    ),
                )
            }

            val candidates = latestSnapshot.candidates.mapNotNull { dev ->
                val category = BotDeviceConnectCardBuilder.supportedBleCategory(dev.name)
                    ?: return@mapNotNull null
                BotCandidateDeviceItem(
                    id = "ble:${dev.id}",
                    name = dev.name.ifBlank { dev.id },
                    category = category,
                    transport = "ble",
                    peripheralId = dev.id,
                    online = true,
                    connectable = true,
                )
            }
            return BleScanOutcome(candidates = candidates)
        } finally {
            withContext(NonCancellable + mainDispatcher) {
                lease.close()
            }
        }
    }

    private suspend fun scanLan(budgetMs: Long): List<BotCandidateDeviceItem> {
        val lan = lanDiscoveryProvider() ?: return emptyList()
        val wasScanning = lan.facts.value.scanning
        var startedByUs = false
        val candidates = try {
            if (!wasScanning) {
                withContext(mainDispatcher) {
                    runCatching { lan.handle(PdshHostAction.LanScan(start = true)) }
                }
                startedByUs = true
                delay(budgetMs.coerceAtLeast(0L))
            }
            lan.facts.value.candidates
        } finally {
            if (startedByUs) {
                withContext(NonCancellable + mainDispatcher) {
                    runCatching { lan.handle(PdshHostAction.LanScan(start = false)) }
                }
            }
        }
        return candidates.map { item ->
            val parsed = runCatching { URI(item.url) }.getOrNull()
            val host = parsed?.host?.takeIf { it.isNotBlank() }
            val port = parsed?.port?.takeIf { it > 0 }
                ?: if (parsed?.scheme == "https") 443 else 80
            val (category, transport) = BotDeviceConnectCardBuilder.classifyLanCandidate(
                name = item.name,
                host = host.orEmpty(),
            )
            BotCandidateDeviceItem(
                id = "lan:${item.id}",
                name = item.name.ifBlank { host ?: item.url },
                category = category,
                transport = transport,
                address = host,
                port = port,
                online = true,
                connectable = true,
            )
        }
    }

    companion object {
        private const val DEFAULT_BLE_SETTLE_WINDOW_MS = 400L
        private const val DEFAULT_LAN_SCAN_DURATION_MS = 2_000L
        private const val LEASE_TTL_GRACE_MS = 1_000L

        private fun defaultBleDevices(context: Context): AndroidBleDevices? =
            runCatching { AndroidBleDevices.get(context.applicationContext) }.getOrNull()

        private fun defaultAdbFacts(context: Context): AndroidAdbFacts? =
            runCatching { AndroidAdbHost.get(context.applicationContext).facts.value }.getOrNull()

        private fun defaultLanDiscovery(context: Context): LanScanDriver? =
            runCatching { AndroidLanDiscovery.get(context.applicationContext) }.getOrNull()
    }
}
