// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsName
import com.phonedsh.domain.connector.lan.DnsParseResult
import com.phonedsh.domain.connector.lan.LanMdnsBrowser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Bounded RFC 6762 IPv4 `.local` mDNS A-record resolver for Android devices where
 * `InetAddress.getByName("<host>.local")` throws [UnknownHostException] (e.g. Redmi/Android 14).
 *
 * Resolution order:
 * 1. System DNS (`InetAddress.getByName(host)`).
 * 2. If system DNS fails and [host] is a `.local` name:
 *    a. Fresh (<= [CACHE_TTL_MS]) validated on-link IPv4 entry observed via mDNS cache.
 *    b. Bounded [RESOLVE_BUDGET_MS] IPv4 mDNS A-record query to `224.0.0.251:5353` over
 *       the active Wi-Fi interface (`wlan*`, holding `WifiManager.MulticastLock`):
 *       first via RFC 6762 §6.7 legacy unicast (ephemeral port, avoids `mdnsd` port-5353
 *       contention), then via shared port 5353 (multicast + RFC 6762 §5.4 QU bit).
 *
 * Security invariants:
 * - Every response datagram is validated by [DnsMessageParser.parse], must originate from
 *   an on-link Wi-Fi IPv4 source on UDP 5353 (`LanMdnsBrowser.acceptsSource`), and every
 *   returned A record is validated by [extractValidatedARecords] (rejects
 *   loopback, link-local, multicast, reserved, `ttl == 0`, and off-subnet IPv4 addresses).
 * - Never relaxes TLS SNI, SAN `dNSName`, SPKI pinning, or HTTP `Host` checks: callers
 *   still pass the original canonical `.local` hostname to TLS/HTTP layers.
 */
internal class AndroidMdnsHostResolver(
    private val context: Context? = null,
    private val systemResolver: (String) -> InetAddress = { host -> InetAddress.getByName(host) },
    private val mdnsQueryOverride: ((String) -> InetAddress?)? = null,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    /**
     * Resolves [host] to an [InetAddress], falling back to bounded IPv4 mDNS A-record
     * lookup when [host] ends with `.local` and system DNS cannot resolve it.
     */
    fun resolve(host: String): InetAddress {
        val canonical = normalizeHostname(host)
        val systemError = try {
            return systemResolver(canonical)
        } catch (err: UnknownHostException) {
            err
        }
        if (!isMdnsLocalHost(canonical)) {
            throw systemError
        }

        val now = nowMs()
        lookupCached(canonical, now)?.let { cached ->
            return cached
        }

        val resolved = if (mdnsQueryOverride != null) {
            mdnsQueryOverride.invoke(canonical)
        } else {
            queryMdnsOnWifi(canonical)
        }
        if (resolved != null) {
            val raw = resolved.address
            if (raw != null && raw.size == 4) {
                recordObservedAddress(canonical, raw, nowMs())
            }
            return InetAddress.getByAddress(canonical, resolved.address)
        }

        throw UnknownHostException("Unable to resolve mDNS host \"$canonical\" on local Wi-Fi")
            .apply { initCause(systemError) }
    }

    private fun queryMdnsOnWifi(canonicalHost: String): InetAddress? {
        val appContext = context?.applicationContext ?: return null
        val targetName = parseLocalDnsName(canonicalHost) ?: return null
        val wifi = activeWifiInterface(appContext) ?: return null
        val (network, iface) = wifi
        val subnets = iface.interfaceAddresses
            .filter { it.address is Inet4Address }
            .map { it.address.address to it.networkPrefixLength.toInt() }
        if (subnets.isEmpty()) return null

        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val lock = wifiManager.createMulticastLock("pdsh-mdns-resolve").apply { setReferenceCounted(false) }
        try {
            lock.acquire()
            // Phase 1: RFC 6762 §6.7 legacy unicast (ephemeral port). Avoids SO_REUSEADDR
            // contention with Android's system mdnsd and receives direct unicast replies from ESP-IDF/Avahi/Bonjour.
            val unicastHit = runQueryPhase(
                network = network,
                iface = iface,
                subnets = subnets,
                targetName = targetName,
                canonicalHost = canonicalHost,
                legacyUnicast = true,
                budgetMs = LEGACY_UNICAST_BUDGET_MS,
            )
            if (unicastHit != null) return unicastHit

            // Phase 2: Shared port 5353 multicast + QU-bit fallback for responders that only answer port 5353.
            return runQueryPhase(
                network = network,
                iface = iface,
                subnets = subnets,
                targetName = targetName,
                canonicalHost = canonicalHost,
                legacyUnicast = false,
                budgetMs = MULTICAST_FALLBACK_BUDGET_MS,
            )
        } catch (err: IOException) {
            Log.w(TAG, "mDNS resolve failed for $canonicalHost: ${err.message}")
            return null
        } catch (err: SecurityException) {
            Log.w(TAG, "mDNS resolve permission denied for $canonicalHost: ${err.message}")
            return null
        } finally {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    private fun runQueryPhase(
        network: Network,
        iface: NetworkInterface,
        subnets: List<Pair<ByteArray, Int>>,
        targetName: DnsName,
        canonicalHost: String,
        legacyUnicast: Boolean,
        budgetMs: Long,
    ): InetAddress? {
        val socket = openSocket(network, iface, legacyUnicast) ?: return null
        try {
            val group = InetSocketAddress(
                InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP),
                LanMdnsBrowser.MDNS_PORT,
            )
            val queryId = if (legacyUnicast) ((SystemClock.elapsedRealtime().toInt() and 0x7FFF) or 1) else 0
            val schedule = if (legacyUnicast) LEGACY_SCHEDULE_MS else MULTICAST_SCHEDULE_MS
            val pendingSends = schedule.toMutableList()
            val buffer = ByteArray(DnsMessageParser.MAX_MESSAGE_BYTES + 1)
            val started = SystemClock.elapsedRealtime()
            var sendCount = 0
            var datagrams = 0
            socket.soTimeout = RECEIVE_SLICE_MS

            while (datagrams < MAX_DATAGRAMS) {
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= budgetMs) break
                if (pendingSends.isNotEmpty() && elapsed >= pendingSends.first()) {
                    pendingSends.removeAt(0)
                    val preferUnicast = !legacyUnicast && (sendCount % 2 == 1)
                    val query = encodeARecordQuery(
                        name = targetName,
                        queryId = queryId,
                        unicastResponse = preferUnicast,
                    )
                    sendCount++
                    runCatching { socket.send(DatagramPacket(query, query.size, group)) }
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
                val parsed = (DnsMessageParser.parse(buffer, packet.length) as? DnsParseResult.Ok)?.message
                    ?: continue
                if (legacyUnicast && parsed.id != queryId) continue

                val records = extractValidatedARecords(buffer, packet.length, subnets)
                if (records.isEmpty()) continue
                cacheValidatedARecords(records, nowMs())

                val matchedIp = records[targetName.key] ?: continue
                val addrBytes = parseIpv4LiteralBytes(matchedIp) ?: continue
                return InetAddress.getByAddress(canonicalHost, addrBytes)
            }
            return null
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun openSocket(
        network: Network,
        iface: NetworkInterface,
        legacyUnicast: Boolean,
    ): MulticastSocket? {
        return if (legacyUnicast) {
            val ephemeral = MulticastSocket(0)
            try {
                network.bindSocket(ephemeral)
                ephemeral.networkInterface = iface
                ephemeral.timeToLive = 255
                ephemeral
            } catch (_: IOException) {
                runCatching { ephemeral.close() }
                null
            }
        } else {
            val shared = MulticastSocket(null as java.net.SocketAddress?)
            try {
                shared.reuseAddress = true
                shared.bind(InetSocketAddress(LanMdnsBrowser.MDNS_PORT))
                network.bindSocket(shared)
                shared.networkInterface = iface
                shared.timeToLive = 255
                shared.joinGroup(
                    InetSocketAddress(InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP), 0),
                    iface,
                )
                shared
            } catch (_: IOException) {
                runCatching { shared.close() }
                null
            }
        }
    }

    private fun activeWifiInterface(appContext: Context): Pair<Network, NetworkInterface>? {
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        @Suppress("DEPRECATION")
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks.toList()
        val seen = HashSet<Long>()
        for (network in networks) {
            if (!seen.add(network.networkHandle)) continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            val ifName = connectivity.getLinkProperties(network)?.interfaceName ?: continue
            if (!ifName.startsWith("wlan")) continue
            val iface = runCatching { NetworkInterface.getByName(ifName) }.getOrNull() ?: continue
            if (!iface.isUp) continue
            return network to iface
        }
        return null
    }

    private data class CachedEntry(
        val ipv4Bytes: ByteArray,
        val observedAtMs: Long,
    )

    companion object {
        private const val TAG: String = "AndroidMdnsResolver"
        private const val HEADER_BYTES: Int = 12
        private const val TYPE_A: Int = 1
        private const val QU_FLAG: Int = 0x8000

        const val CACHE_TTL_MS: Long = 30_000L
        const val RESOLVE_BUDGET_MS: Long = 2_500L
        private const val LEGACY_UNICAST_BUDGET_MS: Long = 1_300L
        private const val MULTICAST_FALLBACK_BUDGET_MS: Long = 1_200L
        private const val RECEIVE_SLICE_MS: Int = 120
        private const val MAX_DATAGRAMS: Int = 512
        private val LEGACY_SCHEDULE_MS: List<Long> = listOf(0L, 350L, 800L)
        private val MULTICAST_SCHEDULE_MS: List<Long> = listOf(0L, 350L, 750L)

        // Process-wide validated on-link IPv4 A-record cache keyed by `DnsName.key`.
        private val observedByKey = ConcurrentHashMap<String, CachedEntry>()

        internal fun normalizeHostname(host: String): String =
            host.trim().trimEnd('.').lowercase(Locale.ROOT)

        internal fun isMdnsLocalHost(host: String): Boolean {
            val normalized = normalizeHostname(host)
            return normalized.endsWith(".local") && normalized.length > ".local".length
        }

        internal fun parseLocalDnsName(host: String): DnsName? {
            val normalized = normalizeHostname(host)
            if (!isMdnsLocalHost(normalized)) return null
            val labels = normalized.split('.')
            if (labels.size < 2 || labels.any { it.isEmpty() || it.length > 63 }) return null
            return runCatching { DnsName.of(*labels.toTypedArray()) }.getOrNull()
        }

        /** Encodes a single RFC 6762 IPv4 `TYPE_A` query packet. */
        internal fun encodeARecordQuery(
            name: DnsName,
            queryId: Int = 0,
            unicastResponse: Boolean = false,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            fun u16(v: Int) {
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
            u16(queryId and 0xFFFF)
            u16(0) // standard query
            u16(1) // QDCOUNT = 1
            u16(0); u16(0); u16(0)
            for (label in name.labels) {
                out.write(label.size)
                out.write(label)
            }
            out.write(0)
            u16(TYPE_A)
            val qclass = if (unicastResponse) (DnsMessageParser.CLASS_IN or QU_FLAG) else DnsMessageParser.CLASS_IN
            u16(qclass)
            return out.toByteArray()
        }

        /**
         * Parses a validated mDNS response datagram and returns the on-link IPv4 [InetAddress]
         * matching [host], or `null` when missing/invalid/off-subnet.
         */
        internal fun parseValidatedARecordForHost(
            host: String,
            datagram: ByteArray,
            length: Int,
            subnets: List<Pair<ByteArray, Int>>,
        ): InetAddress? {
            val canonical = normalizeHostname(host)
            val targetName = parseLocalDnsName(canonical) ?: return null
            if (DnsMessageParser.parse(datagram, length) !is DnsParseResult.Ok) return null
            val records = extractValidatedARecords(datagram, length, subnets)
            val ip = records[targetName.key] ?: return null
            val bytes = parseIpv4LiteralBytes(ip) ?: return null
            return InetAddress.getByAddress(canonical, bytes)
        }

        /** Records any validated on-link IPv4 A records observed during mDNS discovery. */
        internal fun recordValidatedPacket(
            datagram: ByteArray,
            length: Int,
            subnets: List<Pair<ByteArray, Int>>,
            nowMs: Long = SystemClock.elapsedRealtime(),
        ) {
            val records = extractValidatedARecords(datagram, length, subnets)
            if (records.isNotEmpty()) {
                cacheValidatedARecords(records, nowMs)
            }
        }

        internal fun recordObservedAddress(
            host: String,
            ipv4Bytes: ByteArray,
            nowMs: Long = SystemClock.elapsedRealtime(),
        ) {
            if (ipv4Bytes.size != 4) return
            val name = parseLocalDnsName(host) ?: return
            observedByKey[name.key] = CachedEntry(ipv4Bytes.copyOf(), nowMs)
        }

        internal fun invalidate(host: String) {
            val name = parseLocalDnsName(host) ?: return
            observedByKey.remove(name.key)
        }

        internal fun clearCacheForTesting() {
            observedByKey.clear()
        }

        private fun lookupCached(canonicalHost: String, nowMs: Long): InetAddress? {
            val name = parseLocalDnsName(canonicalHost) ?: return null
            val entry = observedByKey[name.key] ?: return null
            val age = nowMs - entry.observedAtMs
            if (age < 0L || age > CACHE_TTL_MS) {
                observedByKey.remove(name.key, entry)
                return null
            }
            return InetAddress.getByAddress(canonicalHost, entry.ipv4Bytes)
        }

        private fun cacheValidatedARecords(records: Map<String, String>, nowMs: Long) {
            for ((key, ip) in records) {
                val bytes = parseIpv4LiteralBytes(ip) ?: continue
                observedByKey[key] = CachedEntry(bytes, nowMs)
            }
        }

        internal fun parseIpv4LiteralBytes(ip: String): ByteArray? {
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val v = parts[i].toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        internal fun extractValidatedARecords(
            bytes: ByteArray,
            length: Int,
            subnets: List<Pair<ByteArray, Int>>,
        ): Map<String, String> {
            if (length < HEADER_BYTES || length > bytes.size || length > DnsMessageParser.MAX_MESSAGE_BYTES) {
                return emptyMap()
            }
            val result = LinkedHashMap<String, String>()
            var offset = HEADER_BYTES
            fun u16(): Int? {
                if (length - offset < 2) return null
                val v = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
                offset += 2
                return v
            }
            fun u32(): Long? {
                val hi = u16()?.toLong() ?: return null
                val lo = u16()?.toLong() ?: return null
                return (hi shl 16) or lo
            }
            fun readNameKey(): String? {
                val labels = ArrayList<ByteArray>()
                var wire = 1
                var cursor = offset
                var cursorLimit = length
                var jumped = false
                var pointers = 0
                while (true) {
                    if (cursor >= cursorLimit) return null
                    val head = bytes[cursor].toInt() and 0xFF
                    when (head and 0xC0) {
                        0x00 -> {
                            if (head == 0) {
                                if (!jumped) offset = cursor + 1
                                return buildNameKey(labels)
                            }
                            if (head > cursorLimit - cursor - 1) return null
                            wire += head + 1
                            if (wire > DnsMessageParser.MAX_NAME_WIRE_BYTES) return null
                            labels.add(bytes.copyOfRange(cursor + 1, cursor + 1 + head))
                            cursor += head + 1
                        }
                        0xC0 -> {
                            if (cursor + 1 >= cursorLimit) return null
                            val target = ((head and 0x3F) shl 8) or (bytes[cursor + 1].toInt() and 0xFF)
                            if (target < HEADER_BYTES || target >= cursor) return null
                            if (++pointers > DnsMessageParser.MAX_POINTERS) return null
                            if (!jumped) offset = cursor + 2
                            jumped = true
                            cursorLimit = cursor
                            cursor = target
                        }
                        else -> return null
                    }
                }
            }

            val qd = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
            val an = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
            val ns = ((bytes[8].toInt() and 0xFF) shl 8) or (bytes[9].toInt() and 0xFF)
            val ar = ((bytes[10].toInt() and 0xFF) shl 8) or (bytes[11].toInt() and 0xFF)
            if (qd > DnsMessageParser.MAX_QUESTIONS || an + ns + ar > DnsMessageParser.MAX_RECORDS) {
                return emptyMap()
            }
            repeat(qd) {
                if (readNameKey() == null) return result
                if (u16() == null || u16() == null) return result
            }
            repeat(an + ns + ar) {
                val key = readNameKey() ?: return result
                val type = u16() ?: return result
                val rawClass = u16() ?: return result
                val ttl = u32() ?: return result
                val rdLen = u16() ?: return result
                if (rdLen > length - offset) return result
                val rdataStart = offset
                offset += rdLen
                val dnsClass = rawClass and 0x7FFF
                if (type == TYPE_A && dnsClass == DnsMessageParser.CLASS_IN && rdLen == 4 && ttl > 0L) {
                    val addr = bytes.copyOfRange(rdataStart, rdataStart + 4)
                    if (isValidOnLinkUnicastIpv4(addr, subnets)) {
                        result[key] = ipv4BytesToString(addr)
                    }
                }
            }
            return result
        }

        private fun isValidOnLinkUnicastIpv4(addr: ByteArray, subnets: List<Pair<ByteArray, Int>>): Boolean {
            if (addr.size != 4) return false
            val b0 = addr[0].toInt() and 0xFF
            val b1 = addr[1].toInt() and 0xFF
            if (b0 == 0 || b0 == 127 || b0 >= 224) return false
            if (b0 == 169 && b1 == 254) return false
            return LanMdnsBrowser.acceptsSource(addr, LanMdnsBrowser.MDNS_PORT, subnets)
        }

        private fun buildNameKey(labels: List<ByteArray>): String = buildString {
            for (label in labels) {
                append(label.size).append(':')
                for (byte in label) {
                    append(Integer.toHexString(foldAscii(byte.toInt() and 0xFF) or 0x100).substring(1))
                }
                append('/')
            }
        }

        private fun foldAscii(value: Int): Int = if (value in 'A'.code..'Z'.code) value + 32 else value

        private fun ipv4BytesToString(addr: ByteArray): String =
            "${addr[0].toInt() and 0xFF}.${addr[1].toInt() and 0xFF}.${addr[2].toInt() and 0xFF}.${addr[3].toInt() and 0xFF}"
    }
}
