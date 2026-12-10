// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.phonedsh.adb.AdbTelemetry
import com.phonedsh.adb.TvDeviceRecord
import com.phonedsh.domain.connector.lan.DnsMessage
import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsName
import com.phonedsh.domain.connector.lan.DnsParseResult
import com.phonedsh.domain.connector.lan.DnsRecordData
import com.phonedsh.domain.connector.lan.LanMdnsBrowser
import com.phonedsh.ui.page.AndroidAdbCandidate
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Service type recognized by bounded TV mDNS browsing, ordered by naming priority. */
internal enum class TvMdnsServiceType(
    val serviceName: DnsName,
    val priority: Int,
    val candidateKind: AndroidAdbCandidateKind,
) {
    ANDROID_TV_REMOTE(DnsName.of("_androidtvremote2", "_tcp", "local"), 0, AndroidAdbCandidateKind.ANDROID_TV),
    ADB_TCP(DnsName.of("_adb", "_tcp", "local"), 1, AndroidAdbCandidateKind.ANDROID_TV),
    GOOGLE_CAST(DnsName.of("_googlecast", "_tcp", "local"), 2, AndroidAdbCandidateKind.CAST),
    AIRPLAY(DnsName.of("_airplay", "_tcp", "local"), 3, AndroidAdbCandidateKind.AIRPLAY),
    ROKU(DnsName.of("_roku-rcp", "_tcp", "local"), 4, AndroidAdbCandidateKind.ROKU),
}

/** One validated mDNS friendly-name observation tied to an on-link Wi-Fi IPv4 host. */
internal data class TvMdnsHit(
    val host: String,
    val friendlyName: String,
    val serviceType: TvMdnsServiceType,
)

/**
 * Pure mDNS parser/collector for TV friendly names (`_androidtvremote2._tcp`,
 * `_googlecast._tcp`, `_airplay._tcp`, `_roku-rcp._tcp`) built on `:domain`'s
 * strict [DnsMessageParser].
 */
internal class TvMdnsCollector(private val maxInstances: Int = MAX_INSTANCES) {
    private class Instance(
        val serviceType: TvMdnsServiceType,
        val name: DnsName,
        var instanceLabel: ByteArray,
        var sourceIp: String,
    ) {
        var srvTargetKey: String? = null
        var txtRaw: ByteArray? = null
    }

    private val instances = LinkedHashMap<String, Instance>()
    private val hostIps = HashMap<String, String>()

    /** Accepts one validated response datagram + its already-checked on-link [sourceIp]. */
    fun accept(
        datagram: ByteArray,
        length: Int,
        message: DnsMessage,
        sourceIp: String,
        subnets: List<Pair<ByteArray, Int>>,
    ) {
        // Extract validated TYPE_A (IPv4) records from the raw wire packet.
        for ((nameKey, ip) in extractValidatedARecords(datagram, length, subnets)) {
            hostIps[nameKey] = ip
        }

        // Pass 1: PTR records create or remove instances.
        for (record in message.records) {
            if (record.dnsClass != DnsMessageParser.CLASS_IN) continue
            val ptr = record.data as? DnsRecordData.Ptr ?: continue
            val serviceType = TvMdnsServiceType.entries.firstOrNull {
                record.name.equalsIgnoreAsciiCase(it.serviceName)
            } ?: continue
            val label = extractInstanceLabel(ptr.target, serviceType.serviceName) ?: continue
            val key = ptr.target.key
            if (record.ttlSeconds == 0L) {
                instances.remove(key)
                continue
            }
            val existing = instances[key]
            if (existing != null) {
                existing.instanceLabel = label
                existing.sourceIp = sourceIp
            } else if (instances.size < maxInstances) {
                instances[key] = Instance(serviceType, ptr.target, label, sourceIp)
            }
        }

        // Pass 2: SRV and TXT records enrich tracked instances.
        for (record in message.records) {
            if (record.dnsClass != DnsMessageParser.CLASS_IN) continue
            val instance = instances[record.name.key] ?: continue
            when (val data = record.data) {
                is DnsRecordData.Srv -> {
                    instance.srvTargetKey = if (record.ttlSeconds == 0L) null else data.target.key
                }
                is DnsRecordData.Txt -> {
                    instance.txtRaw = if (record.ttlSeconds == 0L) null else data.raw
                }
                else -> Unit
            }
        }
    }

    /** Tracked instances still missing SRV or TXT for bounded follow-up queries. */
    fun unresolved(): List<DnsName> =
        instances.values.filter { it.srvTargetKey == null || it.txtRaw == null }.map { it.name }

    /** Best friendly-name hits per IPv4 host. */
    fun hits(): List<TvMdnsHit> {
        val byHost = LinkedHashMap<String, TvMdnsHit>()
        for (instance in instances.values) {
            val ip = instance.srvTargetKey?.let { hostIps[it] } ?: instance.sourceIp
            val labelName = strictUtf8(instance.instanceLabel)?.trim().orEmpty()
            val friendlyName = when (instance.serviceType) {
                TvMdnsServiceType.GOOGLE_CAST ->
                    instance.txtRaw?.let(::parseCastFriendlyName)?.takeIf { it.isNotBlank() } ?: labelName
                else -> labelName
            }
            if (friendlyName.isBlank()) continue
            val hit = TvMdnsHit(host = ip, friendlyName = friendlyName, serviceType = instance.serviceType)
            val prev = byHost[ip]
            if (prev == null || hit.serviceType.priority < prev.serviceType.priority) {
                byHost[ip] = hit
            }
        }
        return byHost.values.toList()
    }

    companion object {
        const val MAX_INSTANCES: Int = 128
        private const val TYPE_A: Int = 1
        private const val HEADER_BYTES: Int = 12

        fun browseQuery(id: Int = 0): ByteArray = encodeQuery(
            id = id,
            questions = TvMdnsServiceType.entries.map { it.serviceName to DnsMessageParser.TYPE_PTR },
        )

        fun resolveQuery(instance: DnsName, id: Int = 0): ByteArray = encodeQuery(
            id = id,
            questions = listOf(
                instance to DnsMessageParser.TYPE_SRV,
                instance to DnsMessageParser.TYPE_TXT,
            ),
        )

        /** Parses `fn=<friendly name>` from raw DNS-SD TXT bytes without collapsing duplicate keys. */
        fun parseCastFriendlyName(txt: ByteArray): String? {
            var index = 0
            while (index < txt.size) {
                val len = txt[index].toInt() and 0xFF
                index += 1
                if (len > txt.size - index) return null
                val entry = txt.copyOfRange(index, index + len)
                index += len
                val eq = entry.indexOf('='.code.toByte())
                if (eq <= 0) continue
                val key = String(entry, 0, eq, Charsets.ISO_8859_1)
                if (key.equals("fn", ignoreCase = true)) {
                    val value = strictUtf8(entry.copyOfRange(eq + 1, entry.size))?.trim()
                    if (!value.isNullOrEmpty()) return value
                }
            }
            return null
        }

        /**
         * Walks an already-[DnsMessageParser]-validated response to extract
         * `TYPE_A` (4B IPv4) records with strict backwards-only compression
         * pointers (<= 16 hops), ignoring `ttl == 0` goodbyes and refusing
         * loopback, link-local, multicast, reserved, or off-subnet IPv4 addresses.
         */
        fun extractValidatedARecords(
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

        fun isValidOnLinkUnicastIpv4(addr: ByteArray, subnets: List<Pair<ByteArray, Int>>): Boolean {
            if (addr.size != 4) return false
            val b0 = addr[0].toInt() and 0xFF
            val b1 = addr[1].toInt() and 0xFF
            // Reject unspecified (0.x), loopback (127.x), link-local (169.254.x), multicast/reserved (>=224.x).
            if (b0 == 0 || b0 == 127 || b0 >= 224) return false
            if (b0 == 169 && b1 == 254) return false
            return LanMdnsBrowser.acceptsSource(addr, LanMdnsBrowser.MDNS_PORT, subnets)
        }

        private fun encodeQuery(id: Int, questions: List<Pair<DnsName, Int>>): ByteArray {
            val out = ByteArrayOutputStream()
            fun u16(v: Int) {
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
            u16(id and 0xFFFF)
            u16(0) // standard query
            u16(questions.size)
            u16(0); u16(0); u16(0)
            for ((name, type) in questions) {
                for (label in name.labels) {
                    out.write(label.size)
                    out.write(label)
                }
                out.write(0)
                u16(type)
                u16(DnsMessageParser.CLASS_IN)
            }
            return out.toByteArray()
        }

        private fun extractInstanceLabel(name: DnsName, serviceType: DnsName): ByteArray? {
            val labels = name.labels
            val svcLabels = serviceType.labels
            if (labels.size != svcLabels.size + 1) return null
            for (i in svcLabels.indices) {
                val a = labels[i + 1]
                val b = svcLabels[i]
                if (a.size != b.size) return null
                for (j in a.indices) {
                    val ca = foldAscii(a[j].toInt() and 0xFF)
                    val cb = foldAscii(b[j].toInt() and 0xFF)
                    if (ca != cb) return null
                }
            }
            return labels[0]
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

        private fun strictUtf8(bytes: ByteArray): String? = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}

/**
 * Pure merge & ranking for TV candidates.
 *
 * Name priority: mDNS (`_androidtvremote2` > `_googlecast` > `_airplay` > `_roku-rcp`)
 * > remembered [TvDeviceRecord.model] > `"TV · $host"` (when ADB/Android TV) or `"局域网设备 · $host"`.
 * `controllable` is ONLY `true` when TCP 5555 answered — mDNS never sets it.
 */
internal object TvDiscoveryMerge {
    const val ADB_PORT: Int = 5555
    val ADB_PORTS: List<Int> = listOf(5555, 4555)
    const val CAST_PORT: Int = 8009
    const val AIRPLAY_PORT: Int = 7000
    const val ROKU_PORT: Int = 8060
    val XIAOMI_SERVICE_PORTS: Set<Int> = setOf(6095, 6091)
    val MEDIA_SERVICE_PORTS: Set<Int> = setOf(6466, 6467)

    fun merge(
        openPorts: Map<String, Set<Int>>,
        mdnsHits: List<TvMdnsHit> = emptyList(),
        remembered: List<TvDeviceRecord> = emptyList(),
    ): List<AndroidAdbCandidate> {
        val bestMdnsByHost = HashMap<String, TvMdnsHit>()
        for (hit in mdnsHits) {
            if (hit.host.isBlank() || hit.friendlyName.isBlank()) continue
            val existing = bestMdnsByHost[hit.host]
            if (existing == null || hit.serviceType.priority < existing.serviceType.priority) {
                bestMdnsByHost[hit.host] = hit
            }
        }
        val rememberedByHost = HashMap<String, TvDeviceRecord>()
        for (record in remembered) {
            if (record.host.isNotBlank() && record.host !in rememberedByHost) {
                rememberedByHost[record.host] = record
            }
        }

        val allHosts = LinkedHashSet<String>()
        allHosts.addAll(openPorts.keys)
        allHosts.addAll(bestMdnsByHost.keys)

        return allHosts.map { host ->
            val ports = openPorts[host].orEmpty()
            val mdns = bestMdnsByHost[host]
            val rememberedRecord = rememberedByHost[host]
            val kind = kindOf(ports, mdns?.serviceType)
            val discoveredAdbPort = ADB_PORTS.firstOrNull { it in ports }
            val controllable = discoveredAdbPort != null
            val port = discoveredAdbPort ?: rememberedRecord?.port?.takeIf { it in 1..65535 } ?: ADB_PORT
            val fallbackName = if (controllable || kind == AndroidAdbCandidateKind.ANDROID_TV) {
                "TV · $host"
            } else {
                "局域网设备 · $host"
            }
            val displayName = mdns?.friendlyName?.trim()?.takeIf { it.isNotEmpty() }
                ?: rememberedRecord?.model?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackName
            AndroidAdbCandidate(
                id = "$host:$port",
                host = host,
                port = port,
                displayName = displayName,
                kind = kind,
                controllable = controllable,
            )
        }.sortedWith(
            compareByDescending<AndroidAdbCandidate> { it.controllable }
                .thenByDescending { it.kind == AndroidAdbCandidateKind.ANDROID_TV }
                .thenBy { it.displayName.lowercase() }
                .thenBy { it.host },
        )
    }

    private fun kindOf(ports: Set<Int>, mdnsType: TvMdnsServiceType?): AndroidAdbCandidateKind = when {
        ports.any { it in ADB_PORTS || it in XIAOMI_SERVICE_PORTS } -> AndroidAdbCandidateKind.ANDROID_TV
        CAST_PORT in ports -> AndroidAdbCandidateKind.CAST
        AIRPLAY_PORT in ports -> AndroidAdbCandidateKind.AIRPLAY
        ROKU_PORT in ports -> AndroidAdbCandidateKind.ROKU
        ports.any { it in MEDIA_SERVICE_PORTS } -> AndroidAdbCandidateKind.SMART_TV
        mdnsType != null -> mdnsType.candidateKind
        else -> AndroidAdbCandidateKind.UNKNOWN
    }
}

/**
 * Foreground TV discovery for the Android ADB page: bounded TCP probes of the
 * current Wi-Fi subnet running in parallel with bounded mDNS friendly-name
 * browsing (`_androidtvremote2._tcp`, `_googlecast._tcp`, `_airplay._tcp`,
 * `_roku-rcp._tcp`) parsed through `:domain`'s [DnsMessageParser].
 */
internal class AndroidTvDiscovery(
    context: Context,
    private val rememberedProvider: () -> List<TvDeviceRecord> = { emptyList() },
) {
    private val context: Context = context.applicationContext

    /**
     * One bounded scan; the caller owns cancellation (this function is cooperative).
     *
     * When [onProgress] is provided, merged candidates are pushed as soon as any
     * TCP port hit or mDNS reply arrives so controllable TVs appear in ~40 ms
     * instead of waiting for the full sweep budget.
     */
    suspend fun scan(
        onProgress: ((List<AndroidAdbCandidate>) -> Unit)? = null,
    ): List<AndroidAdbCandidate> = withContext(Dispatchers.IO) {
        val startedNs = System.nanoTime()
        val wifiInterfaces = wifiInterfaces()
        val targets = wifiInterfaces.flatMap { iface ->
            subnetHosts(iface.networkInterface).map { host -> LanTarget(iface.network, host) }
        }.take(MAX_HOSTS)
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "adb.discovery.start",
                mapOf(
                    "interfaces" to wifiInterfaces.map { it.networkInterface.name },
                    "target_count" to targets.size,
                    "ports" to PORTS,
                    "budget_ms" to OVERALL_BUDGET_MS,
                ),
            )
        }
        if (targets.isEmpty()) {
            if (AdbTelemetry.isEnabled()) {
                AdbTelemetry.record(
                    "adb.discovery.done",
                    mapOf(
                        "candidates" to 0,
                        "controllable" to 0,
                        "port_hits" to 0,
                        "mdns_hits" to 0,
                        "reason" to "no_wifi_targets",
                        "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                    ),
                )
            }
            return@withContext emptyList()
        }

        val remembered = runCatching { rememberedProvider() }.getOrDefault(emptyList())

        // Port-major so the ADB port is probed across the subnet first: even a
        // short budget favours 5555 evidence, which is what makes a candidate 可控制.
        val jobs = ArrayList<ProbeJob>(targets.size * PORTS.size)
        for (port in PORTS) {
            for (target in targets) jobs.add(ProbeJob(target.network, target.host, port))
        }

        val openPorts = ConcurrentHashMap<String, MutableSet<Int>>()
        val next = AtomicInteger()
        val mdnsHits = java.util.Collections.synchronizedList(ArrayList<TvMdnsHit>())
        val progressLock = Any()

        fun emitProgress() {
            val callback = onProgress ?: return
            val snapshot = synchronized(progressLock) {
                val portsCopy = HashMap<String, Set<Int>>(openPorts.size)
                for ((host, set) in openPorts) {
                    portsCopy[host] = HashSet(set)
                }
                val mdnsCopy = synchronized(mdnsHits) { mdnsHits.toList() }
                TvDiscoveryMerge.merge(portsCopy, mdnsCopy, remembered)
            }
            callback(snapshot)
        }

        withTimeoutOrNull(OVERALL_BUDGET_MS) {
            coroutineScope {
                val mdnsDeferred = async {
                    browseMdns(wifiInterfaces.firstOrNull { it.networkInterface.supportsMulticast() })
                }
                val tcpJob = launch {
                    coroutineScope {
                        repeat(minOf(CONCURRENCY, jobs.size)) {
                            launch {
                                while (isActive) {
                                    val index = next.getAndIncrement()
                                    if (index >= jobs.size) break
                                    val job = jobs[index]
                                    if (probe(job)) {
                                        val added = openPorts
                                            .computeIfAbsent(job.host) { ConcurrentHashMap.newKeySet() }
                                            .add(job.port)
                                        if (AdbTelemetry.isEnabled()) {
                                            AdbTelemetry.record(
                                                "adb.discovery.port_hit",
                                                mapOf(
                                                    "host" to job.host,
                                                    "port" to job.port,
                                                    "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                                                ),
                                            )
                                        }
                                        if (added) emitProgress()
                                    }
                                }
                            }
                        }
                    }
                }
                val hits = mdnsDeferred.await()
                if (AdbTelemetry.isEnabled()) {
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    for (hit in hits) {
                        AdbTelemetry.record(
                            "adb.discovery.mdns_hit",
                            mapOf(
                                "host" to hit.host,
                                "friendly_name" to AdbTelemetry.preview(hit.friendlyName, 120),
                                "service_type" to hit.serviceType.name,
                                "duration_ms" to elapsedMs,
                            ),
                        )
                    }
                }
                if (hits.isNotEmpty()) {
                    mdnsHits.addAll(hits)
                    emitProgress()
                }
                tcpJob.join()
            }
        }
        val finalMdns = synchronized(mdnsHits) { mdnsHits.toList() }
        val candidates = TvDiscoveryMerge.merge(openPorts, finalMdns, remembered)
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "adb.discovery.done",
                mapOf(
                    "candidates" to candidates.size,
                    "controllable" to candidates.count { it.controllable },
                    "port_hits" to openPorts.values.sumOf { it.size },
                    "mdns_hits" to finalMdns.size,
                    "candidate_summary" to candidates.take(20).map {
                        "${it.host}:${it.port}(${it.kind.name},ctrl=${it.controllable})"
                    },
                    "duration_ms" to (System.nanoTime() - startedNs) / 1_000_000L,
                ),
            )
        }
        candidates
    }

    /** Bounded mDNS browse for TV friendly names; always releases lock and socket in `finally`. */
    private suspend fun browseMdns(wifi: WifiInterface?): List<TvMdnsHit> {
        if (wifi == null) return emptyList()
        val subnets = wifi.networkInterface.interfaceAddresses
            .filter { it.address is Inet4Address }
            .map { it.address.address to it.networkPrefixLength.toInt() }
        if (subnets.isEmpty()) return emptyList()
        val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return emptyList()
        val lock = wifiManager.createMulticastLock("pdsh-tv-discovery").apply { setReferenceCounted(false) }
        val collector = TvMdnsCollector()
        var opened: MulticastSocket? = null
        try {
            lock.acquire()
            val (socket, legacyUnicast) = openMulticast(wifi.network, wifi.networkInterface)
            opened = socket
            val group = InetSocketAddress(
                InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP),
                LanMdnsBrowser.MDNS_PORT,
            )
            val queryId = if (legacyUnicast) (SystemClock.elapsedRealtime().toInt() and 0xFFFF) or 1 else 0
            val buffer = ByteArray(DnsMessageParser.MAX_MESSAGE_BYTES + 1)
            val started = SystemClock.elapsedRealtime()
            val browseAt = MDNS_BROWSE_SCHEDULE_MS.toMutableList()
            val resolved = HashMap<String, Long>()
            var resolveQueries = 0
            var datagrams = 0
            socket.soTimeout = MDNS_RECEIVE_SLICE_MS

            withTimeoutOrNull(MDNS_BUDGET_MS) {
                while (isActive) {
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - started
                    if (elapsed >= MDNS_BUDGET_MS || datagrams >= MDNS_MAX_DATAGRAMS) break
                    if (browseAt.isNotEmpty() && elapsed >= browseAt.first()) {
                        browseAt.removeAt(0)
                        sendDatagram(socket, TvMdnsCollector.browseQuery(queryId), group)
                    }
                    for (name in collector.unresolved()) {
                        val key = name.key
                        val last = resolved[key]
                        if (resolveQueries >= MDNS_MAX_RESOLVE_QUERIES ||
                            (last != null && now - last < MDNS_RESOLVE_INTERVAL_MS)
                        ) {
                            continue
                        }
                        resolved[key] = now
                        resolveQueries++
                        sendDatagram(socket, TvMdnsCollector.resolveQuery(name, queryId), group)
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    datagrams++
                    if (packet.length > DnsMessageParser.MAX_MESSAGE_BYTES) continue
                    val sourceBytes = packet.address?.address ?: continue
                    if (!LanMdnsBrowser.acceptsSource(sourceBytes, packet.port, subnets)) continue
                    val message = (DnsMessageParser.parse(buffer, packet.length) as? DnsParseResult.Ok)?.message
                        ?: continue
                    if (legacyUnicast && message.id != queryId) continue
                    val sourceIp = (packet.address as? Inet4Address)?.hostAddress ?: continue
                    collector.accept(buffer, packet.length, message, sourceIp, subnets)
                }
            }
        } catch (_: IOException) {
            // Partial mDNS results are returned; TCP probing still runs independently.
        } catch (_: SecurityException) {
            // Missing multicast permission falls back cleanly to TCP probing.
        } finally {
            runCatching { opened?.close() }
            runCatching { if (lock.isHeld) lock.release() }
        }
        return collector.hits()
    }

    private fun openMulticast(network: Network, iface: NetworkInterface): Pair<MulticastSocket, Boolean> {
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
            return shared to false
        } catch (_: IOException) {
            runCatching { shared.close() }
        }
        val ephemeral = MulticastSocket(0)
        try {
            network.bindSocket(ephemeral)
            ephemeral.networkInterface = iface
            ephemeral.timeToLive = 255
        } catch (error: IOException) {
            runCatching { ephemeral.close() }
            throw error
        }
        return ephemeral to true
    }

    private fun sendDatagram(socket: MulticastSocket, bytes: ByteArray, group: InetSocketAddress) {
        try {
            socket.send(DatagramPacket(bytes, bytes.size, group))
        } catch (_: IOException) {
            // A dropped query only means fewer answers.
        }
    }

    /** One TCP connect. [Network.bindSocket] keeps the dial on Wi-Fi, never the VPN route. */
    private fun probe(job: ProbeJob): Boolean {
        val socket = Socket()
        return try {
            job.network.bindSocket(socket)
            socket.connect(InetSocketAddress(job.host, job.port), CONNECT_TIMEOUT_MS)
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }

    /** Every active Wi-Fi network interface (`wlan*`), excluding VPN/cellular. */
    private fun wifiInterfaces(): List<WifiInterface> {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return emptyList()
        @Suppress("DEPRECATION") // allNetworks is the API 26-compatible enumeration.
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks.toList()
        val seen = HashSet<Long>()
        val result = ArrayList<WifiInterface>()
        for (network in networks) {
            if (!seen.add(network.networkHandle)) continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            val interfaceName = connectivity.getLinkProperties(network)?.interfaceName ?: continue
            if (!interfaceName.startsWith("wlan")) continue
            if (EXCLUDED_INTERFACE_PREFIXES.any { interfaceName.startsWith(it) }) continue
            val iface = try {
                NetworkInterface.getByName(interfaceName)
            } catch (_: IOException) {
                null
            } ?: continue
            if (!iface.isUp) continue
            result.add(WifiInterface(network, iface))
        }
        return result
    }

    /** Usable host addresses (network and broadcast excluded) for one interface. */
    private fun subnetHosts(iface: NetworkInterface): List<String> {
        val hosts = LinkedHashSet<Long>()
        for (address in iface.interfaceAddresses) {
            val ipv4 = address.address as? Inet4Address ?: continue
            if (ipv4.isLoopbackAddress || ipv4.isLinkLocalAddress) continue
            val value = ipv4Value(ipv4)
            val prefix = address.networkPrefixLength.toInt().coerceIn(0, 32)
            val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
            val network = value and mask
            val broadcast = network or (mask.inv() and 0xffffffffL)
            if (broadcast <= network) continue
            var host = network + 1
            while (host < broadcast && hosts.size < MAX_HOSTS) {
                if (host in 1..0xfffffffeL) hosts.add(host)
                host++
            }
        }
        return hosts.map(::ipv4Text)
    }

    private fun ipv4Value(address: Inet4Address): Long {
        val bytes = address.address
        if (bytes.size != 4) return 0
        return ((bytes[0].toLong() and 0xff) shl 24) or
            ((bytes[1].toLong() and 0xff) shl 16) or
            ((bytes[2].toLong() and 0xff) shl 8) or
            (bytes[3].toLong() and 0xff)
    }

    private fun ipv4Text(value: Long): String =
        "${(value ushr 24) and 0xff}.${(value ushr 16) and 0xff}.${(value ushr 8) and 0xff}.${value and 0xff}"

    private data class WifiInterface(val network: Network, val networkInterface: NetworkInterface)
    private data class LanTarget(val network: Network, val host: String)
    private data class ProbeJob(val network: Network, val host: String, val port: Int)

    private companion object {
        val PORTS: List<Int> = listOf(5555, 4555, 6095, 6091, 8009, 7000, 6466, 6467, 8060)

        const val CONCURRENCY: Int = 96
        const val CONNECT_TIMEOUT_MS: Int = 350
        const val OVERALL_BUDGET_MS: Long = 4_500
        const val MAX_HOSTS: Int = 4_096

        const val MDNS_BUDGET_MS: Long = 2_800
        const val MDNS_MAX_DATAGRAMS: Int = 2_048
        const val MDNS_MAX_RESOLVE_QUERIES: Int = 64
        const val MDNS_RESOLVE_INTERVAL_MS: Long = 800
        const val MDNS_RECEIVE_SLICE_MS: Int = 150
        val MDNS_BROWSE_SCHEDULE_MS: List<Long> = listOf(0, 700, 1_600)

        /** Families that must never be treated as the LAN even if a name looked close. */
        val EXCLUDED_INTERFACE_PREFIXES: List<String> =
            listOf("pdp_ip", "rmnet", "ccmni", "tun", "utun", "ppp", "ipsec", "lo")
    }
}
