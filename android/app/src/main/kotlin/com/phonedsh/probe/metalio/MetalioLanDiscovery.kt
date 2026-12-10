// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.phonedsh.bot.metalio.MetalioAppBinding
import com.phonedsh.probe.AndroidMdnsHostResolver
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One `_pdsh-mcp._tcp.` LAN device discovered via Android [NsdManager]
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
 * Lightweight Android [NsdManager] browser for `_pdsh-mcp._tcp.` emitting
 * [StateFlow] of [DiscoveredMetalioDevice] sorted with Metalio hosts first.
 *
 * - Validates every candidate hostname with [MetalioAppBinding.canonicalLANHostname].
 * - Verifies TXT `profile=pdsh-mcp-1` when TXT attributes are provided by Android NSD.
 * - Serializes `resolveService` calls to avoid `FAILURE_ALREADY_ACTIVE` on Android < 14.
 * - Caches observed IPv4 addresses into [AndroidMdnsHostResolver] so `.local` TLS handshakes
 *   work immediately even on Android builds where system DNS does not resolve `.local`.
 * - Cleanly unregisters the discovery listener and releases `MulticastLock` on [stop].
 */
internal class MetalioLanDiscovery(
    context: Context,
    private val isEnrolled: (host: String, port: Int) -> Boolean,
) {
    private val appContext: Context = context.applicationContext
    private val nsdManager: NsdManager? =
        runCatching { appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()

    private val _devices = MutableStateFlow<List<DiscoveredMetalioDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredMetalioDevice>> = _devices.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    private val lock = Any()
    private val foundByServiceName = LinkedHashMap<String, DiscoveredMetalioDevice>()
    private val resolvedByHost = ConcurrentHashMap<String, InetAddress>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var activeListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Starts browsing `_pdsh-mcp._tcp.` (idempotent; restarts cleanly if already active). */
    fun start() {
        val manager = nsdManager ?: return
        stop()
        val listener = createDiscoveryListener()
        synchronized(lock) {
            activeListener = listener
            _discovering.value = true
        }
        acquireMulticastLock()
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (err: Throwable) {
            Log.w(TAG, "Failed to start NSD discovery for $SERVICE_TYPE: ${err.message}")
            synchronized(lock) {
                if (activeListener === listener) {
                    activeListener = null
                    _discovering.value = false
                }
            }
            releaseMulticastLock()
        }
    }

    /** Stops browsing, unregisters the active [NsdManager.DiscoveryListener], and releases locks. */
    fun stop() {
        val listenerToStop: NsdManager.DiscoveryListener?
        synchronized(lock) {
            listenerToStop = activeListener
            activeListener = null
            resolveQueue.clear()
            resolving = false
            _discovering.value = false
        }
        if (listenerToStop != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listenerToStop) }
        }
        releaseMulticastLock()
    }

    /** Re-evaluates `enrolled` status for all currently discovered devices (e.g. after pairing/forget). */
    fun refreshEnrolledFlags() {
        synchronized(lock) {
            if (foundByServiceName.isEmpty()) return
            for ((key, item) in foundByServiceName.entries.toList()) {
                foundByServiceName[key] = item.copy(enrolled = isEnrolled(item.host, item.port))
            }
            publishLocked()
        }
    }

    /** Returns the most recently observed IPv4 address for canonical [host], if known. */
    fun cachedAddress(host: String): InetAddress? = resolvedByHost[host.lowercase(Locale.ROOT)]

    private fun createDiscoveryListener(): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                synchronized(lock) {
                    if (activeListener === this) {
                        _discovering.value = true
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_pdsh-mcp", ignoreCase = true)) return
                synchronized(lock) {
                    if (activeListener !== this) return
                    resolveQueue.addLast(serviceInfo)
                    if (!resolving) {
                        resolving = true
                        drainNextResolveLocked(this)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName.orEmpty()
                if (name.isEmpty()) return
                synchronized(lock) {
                    if (activeListener !== this) return
                    if (foundByServiceName.remove(name) != null) {
                        publishLocked()
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        _discovering.value = false
                    }
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD startDiscoveryFailed ($serviceType): code=$errorCode")
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        _discovering.value = false
                    }
                }
                releaseMulticastLock()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stopDiscoveryFailed ($serviceType): code=$errorCode")
                synchronized(lock) {
                    if (activeListener === this) {
                        activeListener = null
                        _discovering.value = false
                    }
                }
                releaseMulticastLock()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextResolveLocked(ownerListener: NsdManager.DiscoveryListener) {
        val manager = nsdManager
        if (manager == null || activeListener !== ownerListener) {
            resolving = false
            resolveQueue.clear()
            return
        }
        val next = resolveQueue.removeFirstOrNull()
        if (next == null) {
            resolving = false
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

    private fun handleResolvedService(
        resolved: NsdServiceInfo,
        ownerListener: NsdManager.DiscoveryListener,
    ) {
        val port = resolved.port
        if (port !in 1..65535) return

        val attrs = runCatching { resolved.attributes }.getOrNull().orEmpty()
        val profile = attrs["profile"]?.let { String(it, Charsets.UTF_8).trim() }
        if (!profile.isNullOrEmpty() && profile != EXPECTED_PROFILE) {
            return
        }

        val serviceName = resolved.serviceName.orEmpty().trim()
        val canonicalHost = extractCanonicalHost(resolved, attrs, serviceName) ?: return

        val hostAddresses = extractAddresses(resolved)
        val ipv4 = hostAddresses.firstOrNull { it is Inet4Address }
        if (ipv4 != null) {
            val namedAddr = runCatching { InetAddress.getByAddress(canonicalHost, ipv4.address) }.getOrNull()
            if (namedAddr != null) {
                resolvedByHost[canonicalHost] = namedAddr
                AndroidMdnsHostResolver.recordObservedAddress(canonicalHost, ipv4.address)
            }
        }

        val metalioHint = isMetalioCandidate(serviceName, canonicalHost, attrs)
        val enrolled = isEnrolled(canonicalHost, port)
        val item = DiscoveredMetalioDevice(
            serviceName = serviceName.ifEmpty { canonicalHost },
            host = canonicalHost,
            port = port,
            isMetalio = metalioHint,
            enrolled = enrolled,
        )

        synchronized(lock) {
            if (activeListener !== ownerListener) return
            foundByServiceName[serviceName.ifEmpty { "$canonicalHost:$port" }] = item
            publishLocked()
        }
    }

    private fun publishLocked() {
        // Deduplicate by canonical (host, port) keeping Metalio/named entry, sorted with Metalio hosts first.
        val dedup = LinkedHashMap<String, DiscoveredMetalioDevice>()
        for (item in foundByServiceName.values) {
            val key = "${item.host}:${item.port}"
            val prev = dedup[key]
            if (prev == null || (item.isMetalio && !prev.isMetalio)) {
                dedup[key] = item
            }
        }
        _devices.value = dedup.values.sortedWith(
            compareByDescending<DiscoveredMetalioDevice> { it.isMetalio }
                .thenByDescending { it.enrolled }
                .thenBy { it.host }
                .thenBy { it.port },
        )
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val existing = synchronized(lock) { multicastLock }
            if (existing != null && existing.isHeld) return
            val created = wifi.createMulticastLock("pdsh-metalio-nsd").apply {
                setReferenceCounted(false)
                acquire()
            }
            synchronized(lock) { multicastLock = created }
        } catch (_: Throwable) {
            // Best-effort; NSD may still succeed via Android's mdnsd without explicit MulticastLock.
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

        @Suppress("DEPRECATION")
        private fun extractCanonicalHost(
            info: NsdServiceInfo,
            attrs: Map<String, ByteArray?>,
            serviceName: String,
        ): String? {
            val candidates = ArrayList<String>(4)
            attrs["host"]?.let { bytes ->
                candidates.add(String(bytes, Charsets.UTF_8))
            }
            for (addr in extractAddresses(info)) {
                runCatching { addr.hostName }?.getOrNull()?.let { candidates.add(it) }
            }
            if (serviceName.isNotEmpty()) {
                candidates.add(serviceName)
            }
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

        internal fun isMetalioCandidate(
            serviceName: String,
            host: String,
            attrs: Map<String, ByteArray?>,
        ): Boolean {
            if (host.contains("metalio", ignoreCase = true)) return true
            if (serviceName.contains("metalio", ignoreCase = true)) return true
            val model = attrs["model"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
            val device = attrs["device"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
            return model.contains("metalio", ignoreCase = true) ||
                device.contains("metalio", ignoreCase = true)
        }
    }
}
