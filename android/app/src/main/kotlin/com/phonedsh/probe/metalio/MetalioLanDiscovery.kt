// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.phonedsh.bot.metalio.MetalioAppBinding
import com.phonedsh.domain.connector.lan.DnsMessage
import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsName
import com.phonedsh.domain.connector.lan.DnsParseResult
import com.phonedsh.domain.connector.lan.DnsRecordData
import com.phonedsh.domain.connector.lan.LanDeviceCandidate
import com.phonedsh.domain.connector.lan.LanMdnsBrowser
import com.phonedsh.probe.AndroidMdnsHostResolver
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One `_pdsh-mcp._tcp.` LAN device discovered on the local network
 * for `pdsh-lan-pair-v1` no-QR onboarding (`spec/device/v1/metalio-elf-app.md` §3.3).
 */
data class DiscoveredMetalioDevice(
    val serviceName: String,
    val host: String,
    val port: Int,
    val isMetalio: Boolean,
    val enrolled: Boolean = false,
)

/**
 * `_pdsh-mcp._tcp.` browser for the Metalio pairing page, emitting a [StateFlow] of
 * [DiscoveredMetalioDevice] sorted with Metalio hosts first.
 *
 * ## Why a raw querier is the primary source
 *
 * Android's `NsdManager` never exposes the DNS-SD **SRV target** hostname: `resolveService`
 * hands back `NsdServiceInfo.host` as a resolved [InetAddress], so `host.hostName` is a bare
 * IPv4 literal (`192.168.31.88`) whose final label is all digits — exactly the shape
 * [MetalioAppBinding.canonicalLANHostname] must reject (it would be re-read as an address by
 * URL/SNI stacks). The service instance label is no fallback either: a real E-Ink unit
 * advertises `Metalio E-Ink 4`, which is not a hostname. The result was that genuine Metalio
 * hardware was silently dropped on Android while iOS (which gets `NetService.hostName`) listed it.
 *
 * This class therefore drives discovery from the same read-only mDNS querier the LAN MCP scan
 * uses ([LanMdnsBrowser] + [DnsMessageParser] in `:domain`, over Wi-Fi UDP 5353 with a
 * `MulticastLock`), which yields the real SRV target `metalio-xxxxxx.local`, the SRV port, the
 * instance label and the TXT strings intact. Every datagram is validated before it is looked at:
 *
 * - it must parse under the strict, bounded [DnsMessageParser];
 * - it must come from UDP 5353 and an on-link IPv4 source ([LanMdnsBrowser.acceptsSource]);
 * - instance/profile rules, TTL expiry and ambiguous-record fail-closed behaviour stay in
 *   [LanMdnsBrowser], so this class never re-implements the `pdsh-mcp-1` profile check;
 * - every validated A record is cached into [AndroidMdnsHostResolver] (and mirrored into
 *   [cachedAddress]) so the `.local` TLS/SNI handshake works even when system DNS cannot
 *   resolve `.local`.
 *
 * [NsdManager] keeps running in parallel as a best-effort secondary source. It only contributes
 * when a TXT `host` attribute or the service instance label canonicalizes cleanly, and its
 * results are deduplicated with the raw ones by canonical `(host, port)`.
 *
 * Nothing here connects, authorizes, enrolls or stores a device.
 *
 * Passing a `null` [context] disables every Android service (NSD, connectivity, `MulticastLock`)
 * and leaves only the socket-free [ingest] path, which is what the deterministic unit tests use.
 */
internal class MetalioLanDiscovery(
    context: Context? = null,
    private val isEnrolled: (host: String, port: Int) -> Boolean,
) {
    private val appContext: Context? = context?.applicationContext
    private val nsdManager: NsdManager? =
        appContext?.let { app -> runCatching { app.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _devices = MutableStateFlow<List<DiscoveredMetalioDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredMetalioDevice>> = _devices.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    private val lock = Any()

    /** The one mDNS state machine; owned by the raw path and by [refreshEnrolledFlags]. */
    private val browser = LanMdnsBrowser()
    /** TXT strings of the advertisements seen in the current datagram window, keyed by candidate id. */
    private val advertisementAttrs = HashMap<String, Map<String, String>>()
    /** Raw-querier advertisements keyed by canonical `host:port` (authoritative when present). */
    private val rawByEndpoint = LinkedHashMap<String, DiscoveredMetalioDevice>()
    /** `NsdManager` fallback advertisements keyed by canonical `host:port`. */
    private val nsdByEndpoint = LinkedHashMap<String, DiscoveredMetalioDevice>()
    /** Canonical hostname -> validated on-link IPv4, so a pairing can start without a fresh lookup. */
    private val resolvedByHost = ConcurrentHashMap<String, InetAddress>()

    private var nsdActive = false
    private var rawActive = false
    private var rawGeneration = 0
    private var rawJob: Job? = null
    @Volatile private var rawSocket: MulticastSocket? = null

    private val nsdResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var nsdResolving = false
    private var activeListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Starts browsing `_pdsh-mcp._tcp.` (idempotent; restarts cleanly if already active). */
    fun start() {
        stop()
        synchronized(lock) {
            nsdActive = nsdManager != null
            rawActive = appContext != null
            recomputeDiscoveringLocked()
        }
        acquireMulticastLock()
        startNsdBrowse()
        startRawBrowse()
    }

    /** Stops browsing, unregisters the active [NsdManager.DiscoveryListener], and releases locks. */
    fun stop() {
        val listenerToStop: NsdManager.DiscoveryListener?
        val jobToCancel: Job?
        synchronized(lock) {
            listenerToStop = activeListener
            activeListener = null
            nsdResolveQueue.clear()
            nsdResolving = false
            nsdActive = false
            rawActive = false
            rawGeneration++
            jobToCancel = rawJob
            rawJob = null
            recomputeDiscoveringLocked()
        }
        jobToCancel?.cancel()
        rawSocket?.let { socket -> runCatching { socket.close() } }
        rawSocket = null
        if (listenerToStop != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listenerToStop) }
        }
        releaseMulticastLock()
    }

    /** Re-evaluates `enrolled` status for all currently discovered devices (e.g. after pairing/forget). */
    fun refreshEnrolledFlags() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (rawByEndpoint.isEmpty() && nsdByEndpoint.isEmpty()) return
            syncRawLocked(now, forceEnrolled = true)
            for ((key, item) in nsdByEndpoint.entries.toList()) {
                nsdByEndpoint[key] = item.copy(enrolled = isEnrolled(item.host, item.port))
            }
            publishLocked()
        }
    }

    /** Returns the most recently observed IPv4 address for canonical [host], if known. */
    fun cachedAddress(host: String): InetAddress? = resolvedByHost[host.lowercase(Locale.ROOT)]

    // MARK: - Raw mDNS ingest (socket-free, deterministic; the unit tests drive this)

    /**
     * Folds one validated mDNS response datagram into the published list.
     *
     * [subnets] are the receiving interface's IPv4 address + prefix-length pairs; they gate both
     * the A records cached into [AndroidMdnsHostResolver] and the ones mirrored here.
     * Returns true when the datagram was accepted and the folded state changed.
     */
    internal fun ingest(
        datagram: ByteArray,
        length: Int,
        subnets: List<Pair<ByteArray, Int>>,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean {
        val message = (DnsMessageParser.parse(datagram, length) as? DnsParseResult.Ok)?.message ?: return false
        // Cache every validated on-link A record first: the TLS layer may need the name
        // before the instance is complete (PTR without SRV/TXT yet).
        AndroidMdnsHostResolver.recordValidatedPacket(datagram, length, subnets, nowMs)
        val advertisements = extractAdvertisements(message)
        if (advertisements.isNotEmpty()) {
            val records = AndroidMdnsHostResolver.extractValidatedARecords(datagram, length, subnets)
            for (advertisement in advertisements) {
                val ip = records[advertisement.targetKey] ?: continue
                val bytes = AndroidMdnsHostResolver.parseIpv4LiteralBytes(ip) ?: continue
                resolvedByHost[advertisement.host] =
                    runCatching { InetAddress.getByAddress(advertisement.host, bytes) }.getOrNull() ?: continue
            }
        }

        val changed = synchronized(lock) {
            for (advertisement in advertisements) {
                advertisementAttrs[advertisement.id] = advertisement.txt
            }
            if (!browser.accept(message, nowMs)) return@synchronized false
            syncRawLocked(nowMs, forceEnrolled = false)
            true
        }
        return changed
    }

    /** Rebuilds [rawByEndpoint] from the browser's validated candidates and publishes. */
    private fun syncRawLocked(nowMs: Long, forceEnrolled: Boolean) {
        val candidates = browser.candidates(nowMs)
        val previous = HashMap(rawByEndpoint)
        val next = LinkedHashMap<String, DiscoveredMetalioDevice>(candidates.size)
        val liveIds = HashSet<String>(candidates.size)
        for (candidate in candidates) {
            liveIds += candidate.id
            val endpoint = endpointOf(candidate) ?: continue
            val (host, port) = endpoint
            val key = endpointKey(host, port)
            val attrs = advertisementAttrs[candidate.id].orEmpty()
            val kept = previous[key]
            next[key] = DiscoveredMetalioDevice(
                serviceName = candidate.name.ifEmpty { host },
                host = host,
                port = port,
                isMetalio = isMetalioCandidate(candidate.name, host, attrs),
                enrolled = if (!forceEnrolled && kept != null) kept.enrolled else isEnrolled(host, port),
            )
        }
        advertisementAttrs.keys.retainAll(liveIds)
        rawByEndpoint.clear()
        rawByEndpoint.putAll(next)
        publishLocked()
    }

    private fun publishLocked() {
        // Canonical `host:port` is the identity: the raw querier wins over the NSD fallback for
        // the same endpoint because it carries the real SRV target and TXT strings.
        val merged = LinkedHashMap<String, DiscoveredMetalioDevice>(nsdByEndpoint.size + rawByEndpoint.size)
        merged.putAll(nsdByEndpoint)
        merged.putAll(rawByEndpoint)
        _devices.value = merged.values.sortedWith(
            compareByDescending<DiscoveredMetalioDevice> { it.isMetalio }
                .thenByDescending { it.enrolled }
                .thenBy { it.host }
                .thenBy { it.port },
        )
    }

    private fun recomputeDiscoveringLocked() {
        _discovering.value = nsdActive || rawActive
    }

    // MARK: - Raw mDNS transport

    private fun startRawBrowse() {
        if (appContext == null) return
        val gen = synchronized(lock) {
            rawGeneration++
            rawGeneration
        }
        val job = scope.launch { rawBrowse(gen) }
        synchronized(lock) { rawJob = job }
    }

    /**
     * @param gen the [rawGeneration] this coroutine owns; a newer start or a [stop] bumps it, so a
     *   cancelled older loop cannot clear the state of the one that replaced it.
     */
    private suspend fun rawBrowse(gen: Int) {
        val app = appContext ?: return
        fun stillCurrent(): Boolean = synchronized(lock) { rawGeneration == gen }
        fun finish() = synchronized(lock) {
            if (rawGeneration == gen) {
                rawSocket = null
                rawActive = false
                recomputeDiscoveringLocked()
            }
        }

        val wifi = wifiNetwork(app)
        if (wifi == null) {
            Log.d(TAG, "No multicast-capable Wi-Fi interface; raw mDNS browse skipped")
            finish()
            return
        }
        val (network, iface) = wifi
        val subnets = iface.interfaceAddresses
            .filter { it.address is Inet4Address }
            .map { it.address.address to it.networkPrefixLength.toInt() }
        if (subnets.isEmpty()) {
            finish()
            return
        }
        var opened: MulticastSocket? = null
        try {
            val (bound, legacyUnicast) = open(network, iface)
            opened = bound
            synchronized(lock) {
                if (rawGeneration == gen) rawSocket = bound
            }
            if (!currentCoroutineContext().isActive) return
            browse(gen, bound, legacyUnicast, subnets)
        } catch (err: IOException) {
            Log.w(TAG, "Raw mDNS browse stopped: ${err.message}")
        } catch (err: SecurityException) {
            Log.w(TAG, "Raw mDNS browse denied: ${err.message}")
        } finally {
            runCatching { opened?.close() }
            if (stillCurrent()) finish()
        }
    }

    /**
     * Repeats the browse query every [REBROWSE_INTERVAL_MS] for as long as the pairing page holds
     * discovery open, so a device that boots (or leaves deep sleep) after the page opened still
     * shows up without a manual rescan.
     */
    private suspend fun browse(
        gen: Int,
        socket: MulticastSocket,
        legacyUnicast: Boolean,
        subnets: List<Pair<ByteArray, Int>>,
    ) {
        val group = InetSocketAddress(
            InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP),
            LanMdnsBrowser.MDNS_PORT,
        )
        val queryId = if (legacyUnicast) (SystemClock.elapsedRealtime().toInt() and 0xffff) or 1 else 0
        val buffer = ByteArray(DnsMessageParser.MAX_MESSAGE_BYTES + 1)
        val resolveQueriedAt = HashMap<String, Long>()
        var resolveQueries = 0
        var nextBrowseAt = 0L
        socket.soTimeout = RECEIVE_SLICE_MS
        while (currentCoroutineContext().isActive && synchronized(lock) { rawGeneration == gen }) {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextBrowseAt) {
                nextBrowseAt = now + REBROWSE_INTERVAL_MS
                resolveQueries = 0
                send(socket, LanMdnsBrowser.browseQuery(queryId), group)
                // Re-publish so records that expired without a goodbye leave the list.
                synchronized(lock) { syncRawLocked(now, forceEnrolled = false) }
            }
            for (name in synchronized(lock) { browser.unresolved(now) }) {
                if (resolveQueries >= MAX_RESOLVE_QUERIES) break
                val key = name.key
                val last = resolveQueriedAt[key]
                if (last != null && now - last < RESOLVE_INTERVAL_MS) continue
                resolveQueriedAt[key] = now
                resolveQueries++
                send(socket, LanMdnsBrowser.resolveQuery(name, queryId), group)
            }
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (packet.length > DnsMessageParser.MAX_MESSAGE_BYTES) continue
            val source = packet.address?.address ?: continue
            // RFC 6762 §11: only on-link, from UDP 5353, counts.
            if (!LanMdnsBrowser.acceptsSource(source, packet.port, subnets)) continue
            val parsed = (DnsMessageParser.parse(buffer, packet.length) as? DnsParseResult.Ok)?.message ?: continue
            // A legacy-unicast answer echoes our query ID (RFC 6762 §6.7).
            if (legacyUnicast && parsed.id != queryId) continue
            ingest(buffer, packet.length, subnets, SystemClock.elapsedRealtime())
        }
    }

    private fun send(socket: MulticastSocket, bytes: ByteArray, group: InetSocketAddress) {
        try {
            socket.send(DatagramPacket(bytes, bytes.size, group))
        } catch (_: IOException) {
            // A lost query only means fewer answers; the next rebrowse repeats it.
        }
    }

    /** Port 5353 shared with the system responder when possible, else an ephemeral port. */
    private fun open(network: Network, iface: NetworkInterface): Pair<MulticastSocket, Boolean> {
        val shared = MulticastSocket(null as java.net.SocketAddress?)
        try {
            shared.reuseAddress = true
            shared.bind(InetSocketAddress(LanMdnsBrowser.MDNS_PORT))
            configure(shared, network, iface)
            shared.joinGroup(
                InetSocketAddress(InetAddress.getByAddress(LanMdnsBrowser.MDNS_IPV4_GROUP), 0),
                iface,
            )
            return shared to false
        } catch (_: IOException) {
            // Includes BindException: 5353 is not shareable here; use legacy unicast.
            shared.close()
        }
        val ephemeral = MulticastSocket(0)
        try {
            configure(ephemeral, network, iface)
        } catch (error: IOException) {
            ephemeral.close()
            throw error
        }
        return ephemeral to true
    }

    private fun configure(socket: MulticastSocket, network: Network, iface: NetworkInterface) {
        network.bindSocket(socket)
        socket.networkInterface = iface
        socket.timeToLive = 255
    }

    /** The multicast-capable Wi-Fi network and its interface; `null` when not on Wi-Fi. */
    private fun wifiNetwork(context: Context): Pair<Network, NetworkInterface>? {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION") // allNetworks is the API 26-compatible enumeration.
        val candidates = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks.toList()
        for (network in candidates.distinct()) {
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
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

    // MARK: - NsdManager fallback (secondary, best effort)

    private fun startNsdBrowse() {
        val manager = nsdManager ?: return
        val listener = createDiscoveryListener()
        synchronized(lock) {
            activeListener = listener
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (err: Throwable) {
            Log.w(TAG, "Failed to start NSD discovery for $SERVICE_TYPE: ${err.message}")
            synchronized(lock) {
                if (activeListener === listener) {
                    activeListener = null
                    nsdActive = false
                    recomputeDiscoveringLocked()
                }
            }
        }
    }

    private fun createDiscoveryListener(): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                synchronized(lock) {
                    if (activeListener === this) {
                        nsdActive = true
                        recomputeDiscoveringLocked()
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_pdsh-mcp", ignoreCase = true)) return
                synchronized(lock) {
                    if (activeListener !== this) return
                    nsdResolveQueue.addLast(serviceInfo)
                    if (!nsdResolving) {
                        nsdResolving = true
                        drainNextResolveLocked(this)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName.orEmpty()
                if (name.isEmpty()) return
                synchronized(lock) {
                    if (activeListener !== this) return
                    val removed = nsdByEndpoint.entries.filter { it.value.serviceName == name }.map { it.key }
                    if (removed.isEmpty()) return
                    for (key in removed) nsdByEndpoint.remove(key)
                    publishLocked()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        nsdActive = false
                        recomputeDiscoveringLocked()
                    }
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD startDiscoveryFailed ($serviceType): code=$errorCode")
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        nsdActive = false
                        recomputeDiscoveringLocked()
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stopDiscoveryFailed ($serviceType): code=$errorCode")
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        nsdActive = false
                        recomputeDiscoveringLocked()
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextResolveLocked(ownerListener: NsdManager.DiscoveryListener) {
        val manager = nsdManager
        if (manager == null || activeListener !== ownerListener) {
            nsdResolving = false
            nsdResolveQueue.clear()
            return
        }
        val next = nsdResolveQueue.removeFirstOrNull()
        if (next == null) {
            nsdResolving = false
            return
        }
        try {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.d(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: code=$errorCode")
                        synchronized(lock) {
                            drainNextResolveLocked(ownerListener)
                        }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        handleResolvedService(resolved, ownerListener)
                        synchronized(lock) {
                            drainNextResolveLocked(ownerListener)
                        }
                    }
                },
            )
        } catch (err: Throwable) {
            Log.w(TAG, "NSD resolveService threw for ${next.serviceName}: ${err.message}")
            drainNextResolveLocked(ownerListener)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleResolvedService(
        resolved: NsdServiceInfo,
        ownerListener: NsdManager.DiscoveryListener,
    ) {
        val port = resolved.port
        if (port !in 1..65535) return

        val attrs = runCatching { resolved.attributes }.getOrNull().orEmpty()
        val txt = attrs.mapValues { (_, value) -> value?.let { String(it, Charsets.UTF_8) }.orEmpty() }
        val profile = txt["profile"]?.trim()
        if (!profile.isNullOrEmpty() && profile != EXPECTED_PROFILE) {
            return
        }

        val serviceName = resolved.serviceName.orEmpty().trim()
        // `resolveService` never reports the SRV target, so the only hostnames this fallback can
        // trust are an explicit TXT `host` or an instance label that is itself a valid hostname.
        // A resolved IPv4 literal is deliberately not a candidate (see the class doc).
        val canonicalHost = extractCanonicalHost(txt, serviceName) ?: return

        val ipv4 = extractAddresses(resolved).firstOrNull { it is Inet4Address }
        if (ipv4 != null) {
            val namedAddr = runCatching { InetAddress.getByAddress(canonicalHost, ipv4.address) }.getOrNull()
            if (namedAddr != null) {
                resolvedByHost.putIfAbsent(canonicalHost, namedAddr)
                AndroidMdnsHostResolver.recordObservedAddress(canonicalHost, ipv4.address)
            }
        }

        val item = DiscoveredMetalioDevice(
            serviceName = serviceName.ifEmpty { canonicalHost },
            host = canonicalHost,
            port = port,
            isMetalio = isMetalioCandidate(serviceName, canonicalHost, txt),
            enrolled = isEnrolled(canonicalHost, port),
        )

        synchronized(lock) {
            if (activeListener !== ownerListener) return
            nsdByEndpoint[endpointKey(canonicalHost, port)] = item
            publishLocked()
        }
    }

    // MARK: - MulticastLock

    private fun acquireMulticastLock() {
        val app = appContext ?: return
        try {
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val existing = synchronized(lock) { multicastLock }
            if (existing != null && existing.isHeld) return
            val created = wifi.createMulticastLock("pdsh-metalio-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            synchronized(lock) { multicastLock = created }
        } catch (_: Throwable) {
            // Best-effort; the browse still works where the platform already forwards multicast.
        }
    }

    private fun releaseMulticastLock() {
        val held = synchronized(lock) {
            val prev = multicastLock
            multicastLock = null
            prev
        }
        runCatching {
            if (held != null && held.isHeld) held.release()
        }
    }

    internal companion object {
        const val SERVICE_TYPE: String = "_pdsh-mcp._tcp."
        const val EXPECTED_PROFILE: String = "pdsh-mcp-1"
        private const val TAG: String = "MetalioLanDiscovery"

        /** RFC 6762 §5.2 style repeat while the pairing page holds discovery open. */
        const val REBROWSE_INTERVAL_MS: Long = 4_000
        const val RESOLVE_INTERVAL_MS: Long = 1_000
        const val MAX_RESOLVE_QUERIES: Int = 64
        const val RECEIVE_SLICE_MS: Int = 200

        private fun endpointKey(host: String, port: Int): String = "$host:$port"

        /** The canonical `(host, port)` of a validated candidate, taken from its HTTPS URL. */
        private fun endpointOf(candidate: LanDeviceCandidate): Pair<String, Int>? {
            val uri = runCatching { java.net.URI(candidate.url) }.getOrNull() ?: return null
            val host = uri.host?.trimEnd('.').orEmpty()
            if (host.isEmpty()) return null
            val port = if (uri.port == -1) 443 else uri.port
            if (port !in 1..65535) return null
            return host to port
        }

        /**
         * The DNS-SD bits [LanMdnsBrowser] validates but does not hand out: SRV target as a
         * DnsName key, SRV port and the TXT strings, keyed by the same `service@host:port` id
         * the browser/decoder use.
         */
        internal fun extractAdvertisements(message: DnsMessage): List<RawAdvertisement> {
            val instances = LinkedHashMap<String, DnsName>()
            for (record in message.records) {
                val data = record.data
                if (data !is DnsRecordData.Ptr) continue
                if (!record.name.equalsIgnoreAsciiCase(LanMdnsBrowser.SERVICE_TYPE)) continue
                val target = data.target
                if (target.labelCount != 4) continue
                instances[target.key] = target
            }
            if (instances.isEmpty()) return emptyList()

            val out = ArrayList<RawAdvertisement>(instances.size)
            for (name in instances.values) {
                val service = strictUtf8(name.labels.first()) ?: continue
                if (service.isEmpty()) continue
                var srv: DnsRecordData.Srv? = null
                var txt: Map<String, String> = emptyMap()
                for (record in message.records) {
                    if (record.dnsClass != DnsMessageParser.CLASS_IN) continue
                    if (!record.name.equalsIgnoreAsciiCase(name)) continue
                    when (val data = record.data) {
                        is DnsRecordData.Srv -> srv = data
                        is DnsRecordData.Txt -> txt = parseTxtAttributes(data.raw)
                        else -> Unit
                    }
                }
                val srvData = srv ?: continue
                if (srvData.port !in 1..65535) continue
                val host = srvData.target.toHostnameText()?.trimEnd('.').orEmpty().lowercase(Locale.ROOT)
                if (host.isEmpty()) continue
                out += RawAdvertisement(
                    service = service,
                    host = host,
                    port = srvData.port,
                    targetKey = srvData.target.key,
                    txt = txt,
                )
            }
            return out
        }

        /**
         * DNS-SD TXT strings (`RFC 6763` §6.3): a sequence of length-prefixed `key=value`
         * entries. Duplicates and entries without `=` are dropped for lookup purposes; the
         * profile check itself is never done here — [LanMdnsBrowser] owns it.
         */
        internal fun parseTxtAttributes(raw: ByteArray): Map<String, String> {
            val out = HashMap<String, String>()
            var offset = 0
            while (offset < raw.size) {
                val length = raw[offset].toInt() and 0xFF
                offset++
                if (length > raw.size - offset) return out
                val end = offset + length
                var separator = offset
                while (separator < end && raw[separator] != '='.code.toByte()) separator++
                if (separator < end) {
                    val key = String(raw, offset, separator - offset, Charsets.UTF_8).lowercase(Locale.ROOT)
                    if (key.isNotEmpty() && !out.containsKey(key)) {
                        out[key] = String(raw, separator + 1, end - separator - 1, Charsets.UTF_8)
                    }
                }
                offset = end
            }
            return out
        }

        private fun strictUtf8(bytes: ByteArray): String? = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()

        @Suppress("DEPRECATION")
        private fun extractAddresses(info: NsdServiceInfo): List<InetAddress> {
            val result = ArrayList<InetAddress>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { result.addAll(info.hostAddresses) }
            }
            runCatching { info.host }?.getOrNull()?.let { addr ->
                if (result.none { it == addr }) result.add(addr)
            }
            return result
        }

        private fun extractCanonicalHost(txt: Map<String, String>, serviceName: String): String? {
            val candidates = ArrayList<String>(2)
            txt["host"]?.let { host -> candidates.add(host) }
            if (serviceName.isNotEmpty()) candidates.add(serviceName)
            for (raw in candidates) {
                val canonical = normalizeCandidateHostname(raw)
                if (canonical != null) return canonical
            }
            return null
        }

        internal fun normalizeCandidateHostname(raw: String): String? {
            val trimmed = raw.trim().trimEnd('.')
            if (trimmed.isEmpty()) return null
            val withLocal = if ('.' !in trimmed) "${trimmed}.local" else trimmed
            return MetalioAppBinding.canonicalLANHostname(withLocal)
        }

        /**
         * Mirrors the iOS `MetalioConnectPage.looksLikeMetalio` hint (`host`/name contains
         * `metalio`) and additionally accepts a TXT `model`/`device` that names a Metalio unit,
         * so a unit that advertises a non-`metalio-` hostname is still listed as Metalio.
         */
        internal fun isMetalioCandidate(
            serviceName: String,
            host: String,
            txt: Map<String, String>,
        ): Boolean {
            if (host.contains("metalio", ignoreCase = true)) return true
            if (serviceName.contains("metalio", ignoreCase = true)) return true
            val model = txt["model"].orEmpty()
            val device = txt["device"].orEmpty()
            return model.contains("metalio", ignoreCase = true) ||
                device.contains("metalio", ignoreCase = true)
        }
    }
}

/** One `_pdsh-mcp._tcp.` instance exactly as the DNS records spelled it. */
internal data class RawAdvertisement(
    val service: String,
    val host: String,
    val port: Int,
    val targetKey: String,
    val txt: Map<String, String>,
) {
    /** The same id `LanDiscoveryDecoder` derives, so TXT strings can be joined to a candidate. */
    val id: String get() = "$service@$host:$port"
}
