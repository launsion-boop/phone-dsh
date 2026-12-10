// phone-dsh — :app / com.phonedsh.probe.phonetools: bounded mDNS `network.browse`.
// SPDX-License-Identifier: MIT
//
// Runs an independent, bounded (1..5 s) IPv4 mDNS browse reusing `:domain`'s
// `LanMdnsBrowser` and `DnsMessageParser` without touching `AndroidLanDiscovery`
// UI state. Releases its `MulticastLock` and closes its socket in both
// cancellation and finally paths.

package com.phonedsh.probe.phonetools

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsParseResult
import com.phonedsh.domain.connector.lan.LanMdnsBrowser
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolPayload
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One discovered LAN service summary returned by `network.browse`. */
internal data class LocalNetworkServiceItem(
    val id: String,
    val name: String,
    val url: String,
)

/** Outcome of one bounded LAN browse. */
internal data class LocalNetworkBrowseResult(
    val status: String,
    val detail: String,
    val items: List<LocalNetworkServiceItem>,
)

/** Injectable browse runner so tests can verify Wi-Fi/no-Wi-Fi/services/timeout deterministically. */
internal fun interface LocalNetworkBrowseRunner {
    suspend fun browse(timeoutMs: Long): LocalNetworkBrowseResult
}

/** Provides `network.browse`. */
internal class AndroidLocalNetworkProvider(
    private val runner: LocalNetworkBrowseRunner,
) {
    suspend fun networkBrowse(args: JSONObject): PhoneToolPayload {
        val timeoutMs = resolveTimeoutMs(args)
        val result = runner.browse(timeoutMs)
        val items = JSONArray()
        for (service in result.items) {
            items.put(
                JSONObject()
                    .put("id", service.id)
                    .put("name", service.name)
                    .put("url", service.url),
            )
        }
        val data = JSONObject()
            .put("items", items)
            .put("count", result.items.size)
            .put("status", result.status)
            .put("detail", result.detail)
            .put("timeoutMs", timeoutMs)
        return PhoneToolPayload(data = data)
    }

    private fun resolveTimeoutMs(args: JSONObject): Long {
        if (args.has("timeoutMs") && !args.isNull("timeoutMs")) {
            return PhoneToolEnvelope.integer(
                obj = args,
                key = "timeoutMs",
                default = DEFAULT_TIMEOUT_MS,
                minimum = MIN_TIMEOUT_MS,
                maximum = MAX_TIMEOUT_MS,
            ).toLong()
        }
        if (args.has("duration") && !args.isNull("duration")) {
            val seconds = PhoneToolEnvelope.integer(
                obj = args,
                key = "duration",
                default = 3,
                minimum = 1,
                maximum = 5,
            )
            return seconds.toLong() * 1_000L
        }
        return DEFAULT_TIMEOUT_MS.toLong()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Int = 3_000
        const val MIN_TIMEOUT_MS: Int = 1_000
        const val MAX_TIMEOUT_MS: Int = 5_000
        const val STATUS_OK: String = "ok"
        const val STATUS_NO_WIFI: String = "no_wifi"
        const val STATUS_FAILED: String = "failed"

        fun create(
            context: Context,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): AndroidLocalNetworkProvider {
            val appContext = context.applicationContext ?: context
            return AndroidLocalNetworkProvider(
                runner = AndroidMdnsBrowseRunner(appContext, ioDispatcher),
            )
        }
    }
}

private class AndroidMdnsBrowseRunner(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher,
) : LocalNetworkBrowseRunner {
    override suspend fun browse(timeoutMs: Long): LocalNetworkBrowseResult {
        val clampedMs = timeoutMs.coerceIn(
            AndroidLocalNetworkProvider.MIN_TIMEOUT_MS.toLong(),
            AndroidLocalNetworkProvider.MAX_TIMEOUT_MS.toLong(),
        )
        return withContext(ioDispatcher) {
            val wifi = wifiNetwork()
                ?: return@withContext LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_NO_WIFI,
                    detail = "当前未连接 Wi-Fi，无法进行局域网 mDNS 浏览",
                    items = emptyList(),
                )
            val (network, iface) = wifi
            val subnets = iface.interfaceAddresses
                .filter { it.address is Inet4Address }
                .map { it.address.address to it.networkPrefixLength.toInt() }
            if (subnets.isEmpty()) {
                return@withContext LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_NO_WIFI,
                    detail = "Wi-Fi 接口没有可用的 IPv4 子网",
                    items = emptyList(),
                )
            }

            val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("pdsh-phone-tool-mdns")?.apply {
                setReferenceCounted(false)
            }
            val socketRef = AtomicReference<MulticastSocket?>(null)
            val job = currentCoroutineContext()[kotlinx.coroutines.Job]
            val cancelHandle = job?.invokeOnCompletion {
                socketRef.getAndSet(null)?.close()
                if (lock?.isHeld == true) {
                    runCatching { lock.release() }
                }
            }

            try {
                runCatching { lock?.acquire() }
                val (bound, legacyUnicast) = openSocket(network, iface)
                socketRef.set(bound)
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("network.browse cancelled")
                }
                val discovered = runBoundedBrowse(bound, legacyUnicast, subnets, clampedMs)
                LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_OK,
                    detail = if (discovered.isEmpty()) {
                        "在 ${clampedMs}ms 内未发现局域网服务"
                    } else {
                        "发现 ${discovered.size} 个局域网服务"
                    },
                    items = discovered,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_FAILED,
                    detail = "局域网 mDNS 浏览发生网络 I/O 异常",
                    items = emptyList(),
                )
            } catch (_: SecurityException) {
                LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_FAILED,
                    detail = "缺少局域网组播访问权限",
                    items = emptyList(),
                )
            } finally {
                cancelHandle?.dispose()
                socketRef.getAndSet(null)?.close()
                if (lock?.isHeld == true) {
                    runCatching { lock.release() }
                }
            }
        }
    }

    private suspend fun runBoundedBrowse(
        socket: MulticastSocket,
        legacyUnicast: Boolean,
        subnets: List<Pair<ByteArray, Int>>,
        timeoutMs: Long,
    ): List<LocalNetworkServiceItem> {
        val browser = LanMdnsBrowser()
        val group = InetSocketAddress(
            InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP),
            LanMdnsBrowser.MDNS_PORT,
        )
        val queryId = if (legacyUnicast) (SystemClock.elapsedRealtime().toInt() and 0xffff) or 1 else 0
        val buffer = ByteArray(DnsMessageParser.MAX_MESSAGE_BYTES + 1)
        val started = SystemClock.elapsedRealtime()
        val browseSchedule = mutableListOf(0L, 1_000L, 2_500L)
        val resolvedAt = HashMap<String, Long>()
        var resolveQueries = 0
        var datagrams = 0
        socket.soTimeout = RECEIVE_SLICE_MS

        while (currentCoroutineContext().isActive) {
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - started
            if (elapsed >= timeoutMs || datagrams >= MAX_DATAGRAMS) break

            if (browseSchedule.isNotEmpty() && elapsed >= browseSchedule.first()) {
                browseSchedule.removeAt(0)
                sendSafe(socket, LanMdnsBrowser.browseQuery(queryId), group)
            }
            for (name in browser.unresolved(now)) {
                val key = name.key
                val last = resolvedAt[key]
                if (resolveQueries >= MAX_RESOLVE_QUERIES || (last != null && now - last < RESOLVE_INTERVAL_MS)) {
                    continue
                }
                resolvedAt[key] = now
                resolveQueries++
                sendSafe(socket, LanMdnsBrowser.resolveQuery(name, queryId), group)
            }

            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            datagrams++
            if (packet.length > DnsMessageParser.MAX_MESSAGE_BYTES) continue
            val source = packet.address?.address ?: continue
            if (!LanMdnsBrowser.acceptsSource(source, packet.port, subnets)) continue
            val message = (DnsMessageParser.parse(buffer, packet.length) as? DnsParseResult.Ok)?.message ?: continue
            if (legacyUnicast && message.id != queryId) continue
            browser.accept(message, SystemClock.elapsedRealtime())
        }

        return browser.candidates(SystemClock.elapsedRealtime()).map {
            LocalNetworkServiceItem(id = it.id, name = it.name, url = it.url)
        }
    }

    private fun sendSafe(socket: MulticastSocket, bytes: ByteArray, group: InetSocketAddress) {
        try {
            socket.send(DatagramPacket(bytes, bytes.size, group))
        } catch (_: IOException) {
            // Bounded scan continues until timeout.
        }
    }

    private fun openSocket(network: Network, iface: NetworkInterface): Pair<MulticastSocket, Boolean> {
        val shared = MulticastSocket(null as java.net.SocketAddress?)
        try {
            shared.reuseAddress = true
            shared.bind(InetSocketAddress(LanMdnsBrowser.MDNS_PORT))
            configureSocket(shared, network, iface)
            shared.joinGroup(
                InetSocketAddress(InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP), 0),
                iface,
            )
            return shared to false
        } catch (_: IOException) {
            shared.close()
        }
        val ephemeral = MulticastSocket(0)
        try {
            configureSocket(ephemeral, network, iface)
        } catch (error: IOException) {
            ephemeral.close()
            throw error
        }
        return ephemeral to true
    }

    private fun configureSocket(socket: MulticastSocket, network: Network, iface: NetworkInterface) {
        network.bindSocket(socket)
        socket.networkInterface = iface
        socket.timeToLive = 255
    }

    private fun wifiNetwork(): Pair<Network, NetworkInterface>? {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        @Suppress("DEPRECATION")
        val candidates = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks.toList()
        for (network in candidates.distinct()) {
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val name = connectivity.getLinkProperties(network)?.interfaceName ?: continue
            val iface = try {
                NetworkInterface.getByName(name)
            } catch (_: IOException) {
                null
            } ?: continue
            if (iface.isUp && iface.supportsMulticast()) return network to iface
        }
        return null
    }

    companion object {
        private const val RECEIVE_SLICE_MS: Int = 200
        private const val MAX_DATAGRAMS: Int = 1_024
        private const val MAX_RESOLVE_QUERIES: Int = 32
        private const val RESOLVE_INTERVAL_MS: Long = 1_000L
    }
}
