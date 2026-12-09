// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.Context
import com.phonedsh.bot.devicebot.BotCandidateDeviceItem
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryHost
import com.phonedsh.bot.devicebot.BotDeviceDiscoveryRequest
import com.phonedsh.bot.devicebot.BotDeviceDiscoverySnapshot
import com.phonedsh.probe.AndroidBleDevices
import com.phonedsh.probe.AndroidLanDiscovery
import com.phonedsh.probe.AndroidTvDiscovery
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Live [BotDeviceDiscoveryHost] for Android (`spec/bot/v1/tool-contracts.md` §12).
 * Always runs live discovery across requested categories (`tv`, `ble`, `lan`) without
 * auto-pairing or creating a Bot.
 */
internal class AndroidDeviceDiscoveryHost(
    context: Context,
) : BotDeviceDiscoveryHost {
    private val appContext = context.applicationContext

    override suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot =
        withContext(Dispatchers.IO) {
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
                    if ("ble" in categories) scanBle() else emptyList()
                }
                val lanDeferred = async {
                    if ("lan" in categories) scanLan(minOf(budgetMs, 3_000L)) else emptyList()
                }
                BotDeviceDiscoverySnapshot(
                    connected = emptyList(),
                    candidates = tvDeferred.await() + bleDeferred.await() + lanDeferred.await(),
                )
            }
        }

    private suspend fun scanTvs(budgetMs: Long): List<BotCandidateDeviceItem> {
        val found = withTimeoutOrNull(budgetMs) {
            runCatching { AndroidTvDiscovery(appContext).scan() }.getOrDefault(emptyList())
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
                connectable = true,
            )
        }
    }

    private fun scanBle(): List<BotCandidateDeviceItem> {
        val devices = runCatching { AndroidBleDevices.get(appContext).facts.value.devices }
            .getOrDefault(emptyList())
        return devices.mapNotNull { dev ->
            val lower = dev.name.trim().lowercase(Locale.ROOT)
            val category = when {
                lower.startsWith("tonolink") || lower.startsWith("phoneagent") || lower.contains("xiaozhi") -> "board"
                lower.startsWith("metalio") -> "metalio"
                lower.startsWith("pdsh") -> "ble"
                else -> return@mapNotNull null
            }
            BotCandidateDeviceItem(
                id = "ble:${dev.id}",
                name = dev.name.ifBlank { dev.id },
                category = category,
                transport = "ble",
                peripheralId = dev.id,
                connectable = true,
            )
        }
    }

    private suspend fun scanLan(budgetMs: Long): List<BotCandidateDeviceItem> {
        val lan = runCatching { AndroidLanDiscovery.get(appContext) }.getOrNull() ?: return emptyList()
        val wasScanning = lan.facts.value.scanning
        if (!wasScanning) {
            withContext(Dispatchers.Main.immediate) {
                runCatching { lan.handle(PdshHostAction.LanScan(start = true)) }
            }
            delay(minOf(budgetMs, 2_000L))
        }
        val candidates = lan.facts.value.candidates
        if (!wasScanning) {
            withContext(Dispatchers.Main.immediate) {
                runCatching { lan.handle(PdshHostAction.LanScan(start = false)) }
            }
        }
        return candidates.map { item ->
            val parsed = runCatching { URI(item.url) }.getOrNull()
            val host = parsed?.host?.takeIf { it.isNotBlank() }
            val port = parsed?.port?.takeIf { it > 0 }
                ?: if (parsed?.scheme == "https") 443 else 80
            val lowerName = item.name.lowercase(Locale.ROOT)
            val lowerHost = host.orEmpty().lowercase(Locale.ROOT)
            val isMetalio = lowerName.contains("metalio") || lowerHost.contains("metalio")
            BotCandidateDeviceItem(
                id = "lan:${item.id}",
                name = item.name.ifBlank { host ?: item.url },
                category = if (isMetalio) "metalio" else "lan",
                transport = if (isMetalio) "open_device" else "lan_mcp",
                address = host,
                port = port,
                connectable = true,
            )
        }
    }
}
