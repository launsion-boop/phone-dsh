// SPDX-License-Identifier: MIT
// Stateful :app host adapter binding MetalioTransferController to the P09 MetalioConnectPage in :lib.
package com.phonedsh.probe.metalio

import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.page.MetalioBoundDeviceItem
import com.phonedsh.ui.page.MetalioConnectFacts
import com.phonedsh.ui.page.MetalioConnectPage
import com.phonedsh.ui.page.MetalioDeviceDetailsSnapshot
import com.phonedsh.ui.page.MetalioNearbyDeviceItem
import com.phonedsh.ui.page.MetalioPairingPhase
import com.phonedsh.ui.page.MetalioPairingTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Discover-tab entry row adapter converting [MetalioTransferUiState] into pure `:lib` row parameters. */
@Composable
internal fun MetalioDiscoverRow(
    state: MetalioTransferUiState,
    languageId: String?,
    onClick: () -> Unit,
    includeSection: Boolean = true,
    dividerBelow: Boolean = false,
) {
    com.phonedsh.ui.page.MetalioDiscoverRow(
        isOnline = !state.activeHost.isNullOrBlank(),
        hasBound = state.boundDevices.isNotEmpty() || state.lastEndpointUrl.isNotBlank(),
        activeHost = state.activeHost,
        primaryBoundHost = state.boundDevices.firstOrNull()?.host,
        languageId = languageId,
        onClick = onClick,
        includeSection = includeSection,
        dividerBelow = dividerBelow,
    )
}

/**
 * Stateful `:app` host for [MetalioConnectPage], driving LAN discovery, 2-step on-device tap pairing,
 * reconnects, forget, and Bot chat navigation while surfacing errors explicitly.
 */
@Composable
internal fun MetalioConnectHost(
    controller: MetalioTransferController,
    languageId: String?,
    onBack: () -> Unit,
    onOpenBotChat: suspend (host: String, title: String?) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()

    var pairingTarget by remember { mutableStateOf<MetalioPairingTarget?>(null) }
    var pairingPhase by remember { mutableStateOf<MetalioPairingPhase>(MetalioPairingPhase.Starting) }
    var connectingHost by remember { mutableStateOf<String?>(null) }
    var pageError by remember { mutableStateOf("") }

    DisposableEffect(controller) {
        controller.startLanDiscovery()
        onDispose {
            controller.stopLanDiscovery()
            controller.cancelLanPairing()
        }
    }

    LaunchedEffect(pairingTarget, state.activePairing, state.connecting, state.errorText) {
        val target = pairingTarget ?: return@LaunchedEffect
        if (pairingPhase is MetalioPairingPhase.Approved) return@LaunchedEffect
        val activeSession = state.activePairing
        when {
            activeSession != null -> {
                pairingPhase = MetalioPairingPhase.Waiting
            }
            !state.connecting && state.errorText.isNotBlank() && pairingPhase !is MetalioPairingPhase.Failed -> {
                pairingPhase = MetalioPairingPhase.Failed(state.errorText)
            }
            else -> Unit
        }
        target.host
    }

    suspend fun openChatOrReportError(host: String, title: String?) {
        val opened = onOpenBotChat(host, title)
        if (!opened) {
            pageError = UiStrings.settingsNativeText(
                languageId,
                "无法打开设备对话，请稍后再试",
                "Couldn't open the device chat. Please try again.",
            )
        }
    }

    fun startPairingFlow(name: String, host: String, port: Int) {
        pageError = ""
        pairingTarget = MetalioPairingTarget(name = name, host = host, port = port)
        pairingPhase = MetalioPairingPhase.Starting
        controller.startLanPairing(
            host = host,
            port = port,
            onApproved = { snap ->
                scope.launch {
                    if (pairingTarget?.host == host) {
                        pairingPhase = MetalioPairingPhase.Approved
                        delay(700)
                        pairingTarget = null
                        openChatOrReportError(
                            host = snap.host,
                            title = controller.state.value.deviceTitle.ifBlank { name },
                        )
                    }
                }
            },
        )
    }

    val boundItems = remember(state.boundDevices) {
        state.boundDevices.map { dev ->
            MetalioBoundDeviceItem(
                url = dev.url,
                host = dev.host,
                port = dev.port,
                name = dev.name,
                isOnline = dev.isOnline,
                isStock = dev.isStock,
            )
        }
    }
    val boundHostsLower = remember(state.boundDevices) {
        state.boundDevices.map { it.host.lowercase() }.toSet()
    }
    val nearbyItems = remember(state.discoveredDevices, boundHostsLower) {
        state.discoveredDevices
            .filter { dev -> dev.isMetalio && !dev.enrolled && dev.host.lowercase() !in boundHostsLower }
            .map { dev ->
                MetalioNearbyDeviceItem(
                    name = dev.serviceName,
                    host = dev.host,
                    port = dev.port,
                )
            }
    }
    val activeDetails = remember(state.snapshot, state.deviceChip, state.deviceFwVersion) {
        val snap = state.snapshot ?: return@remember null
        val firmwareLabel = if (state.deviceChip.isNotBlank()) {
            if (state.deviceFwVersion.isNotBlank()) "${state.deviceChip} · v${state.deviceFwVersion}"
            else state.deviceChip
        } else {
            null
        }
        MetalioDeviceDetailsSnapshot(
            firmwareLabel = firmwareLabel,
            sdMounted = snap.sdMounted,
            sdFreeFormatted = if (snap.sdMounted) Formatter.formatShortFileSize(context, snap.freeBytes) else null,
            installedApps = snap.apps.map { it.name },
        )
    }

    val facts = MetalioConnectFacts(
        boundDevices = boundItems,
        nearbyDevices = nearbyItems,
        discovering = state.discovering,
        connectingHost = connectingHost,
        activeDetails = activeDetails,
        pairingTarget = pairingTarget,
        pairingPhase = pairingPhase,
        lastHost = state.lastHost,
        pageError = pageError,
    )

    MetalioConnectPage(
        facts = facts,
        languageId = languageId,
        onBack = onBack,
        onRescan = {
            pageError = ""
            controller.startLanDiscovery()
        },
        onOpenChat = { dev ->
            scope.launch {
                pageError = ""
                openChatOrReportError(dev.host, dev.name)
            }
        },
        onConnectBound = { dev ->
            scope.launch {
                pageError = ""
                connectingHost = dev.host
                val devUrl = dev.url
                val res = if (!devUrl.isNullOrBlank()) {
                    controller.reconnectOpenDeviceUrl(devUrl)
                } else {
                    controller.connect(dev.host)
                }
                connectingHost = null
                res.onSuccess { snap ->
                    openChatOrReportError(
                        host = snap.host,
                        title = controller.state.value.deviceTitle.ifBlank { dev.name },
                    )
                }.onFailure { err ->
                    pageError = err.message ?: err.toString()
                }
            }
        },
        onDisconnect = { controller.disconnect(clearSavedHost = false) },
        onForgetDevice = { dev ->
            val devUrl = dev.url
            if (!devUrl.isNullOrBlank()) {
                controller.forgetOpenDevice(devUrl)
            } else {
                controller.disconnect(clearSavedHost = true)
            }
        },
        onStartPairing = ::startPairingFlow,
        onCancelPairing = { controller.cancelLanPairing() },
        onDismissPairing = { pairingTarget = null },
        validateManualAddress = MetalioTransferController::parseManualAddress,
        onConnectEnrollmentJson = { raw ->
            scope.launch {
                pageError = ""
                connectingHost = "open-device-v1"
                controller.connectOpenDevice(raw)
                    .onSuccess { snap ->
                        openChatOrReportError(
                            host = snap.host,
                            title = controller.state.value.deviceTitle.ifBlank { "Metalio" },
                        )
                    }
                    .onFailure { err -> pageError = err.message ?: err.toString() }
                connectingHost = null
            }
        },
        modifier = modifier,
    )
}
