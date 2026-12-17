// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import android.util.AtomicFile
import com.phonedsh.gateway.EgressPolicy
import com.phonedsh.gateway.GatewayCredential
import com.phonedsh.gateway.GatewayFailure
import com.phonedsh.gateway.GatewayCredentialProvider
import com.phonedsh.gateway.GatewaySession
import com.phonedsh.gateway.GatewayTransport
import com.phonedsh.gateway.HttpUrlConnectionGatewayTransport
import com.phonedsh.gateway.GatewayHostRule
import com.phonedsh.gateway.GatewayUrl
import com.phonedsh.gateway.PrivateNetworkAddress
import com.phonedsh.ui.page.EgressAllowListFacts
import com.phonedsh.ui.page.EgressRule
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.egressEntryValue
import com.phonedsh.ui.page.validateEgressEntry
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Persist and publish one snapshot for both the settings UI and gateway redirect checks. */
internal class NetworkAccessSettings(file: File) : EgressPolicy {
    private data class Saved(
        val hosts: List<String>,
        val allowAll: Boolean,
        val migratedLegacyDefault: Boolean = false,
    )
    private val disk = AtomicFile(file)
    private val current = MutableStateFlow(readAndMigrateFacts())
    val facts = current.asStateFlow()

    fun readGateway(
        transport: GatewayTransport = HttpUrlConnectionGatewayTransport(),
        approveWrite: ((String, GatewayUrl, (() -> Boolean)?) -> GatewayFailure?)? = null,
    ) = GatewaySession(
        transport = transport,
        credentialProvider = GatewayCredentialProvider { GatewayCredential.None },
        egress = this,
        anonymousReadsOnly = true,
        approveWrite = approveWrite,
    )

    override fun permits(url: GatewayUrl): Boolean {
        val state = current.value
        val rules = state.rules ?: return false
        if (!url.isHttp || state.failure != null) return false
        // PC-20261204: Match iOS NSAllowsLocalNetworking — public hosts require HTTPS;
        // loopback and private/local LAN hosts also permit plain HTTP.
        // gateway-security.md §5 (PC-20261216-private-lan-egress): private-LAN literals need no entry.
        if (PrivateNetworkAddress.isPrivateLanLiteral(url.host)) return true
        if (url.scheme == "http" && !isLocalOrPrivateCleartextHost(url.host)) return false
        return state.allowAllOverride == true || rules.any { GatewayHostRule.hostMatches(url.host, it.host) }
    }

    override fun admitsMcpGrant(url: GatewayUrl) = false

    @Synchronized fun refresh() { current.value = readFacts() }
    fun add(raw: String) = edit { saved ->
        val host = egressEntryValue(raw)
        if (saved.allowAll || validateEgressEntry(host, saved.hosts) != null) saved
        else saved.copy(hosts = saved.hosts + host, migratedLegacyDefault = true)
    }
    fun remove(host: String) = edit { it.copy(hosts = it.hosts - host, migratedLegacyDefault = true) }
    fun toggle(on: Boolean) = edit {
        if (it.allowAll && !on && it.hosts.isEmpty()) Saved(DEFAULT_HOSTS, false, migratedLegacyDefault = true)
        else it.copy(allowAll = on, migratedLegacyDefault = true)
    }
    fun restore() = edit { Saved(DEFAULT_HOSTS, false, migratedLegacyDefault = true) }

    @Synchronized private fun edit(change: (Saved) -> Saved) {
        try {
            val before = read()
            val after = change(before)
            if (before != after) {
                write(after)
            }
            val confirmed = read()
            check(confirmed == after)
            current.value = confirmed.toFacts()
        } catch (_: Exception) {
            current.value = unavailable("无法保存网络访问规则。请重试以重新读取。")
        }
    }

    private fun write(saved: Saved) {
        val obj = JSONObject()
            .put("version", 1)
            .put("allowAll", saved.allowAll)
            .put("migratedLegacyDefault", saved.migratedLegacyDefault)
            .put("hosts", JSONArray(saved.hosts))
        val stream = disk.startWrite()
        try {
            stream.write(obj.toString().toByteArray(Charsets.UTF_8))
            disk.finishWrite(stream)
        } catch (error: Exception) {
            disk.failWrite(stream)
            throw error
        }
    }

    private fun readAndMigrateFacts(): EgressAllowListFacts = try {
        val saved = read()
        if (!saved.migratedLegacyDefault && !saved.allowAll && saved.hosts.toSet() == DEFAULT_HOSTS.toSet()) {
            val migrated = Saved(DEFAULT_HOSTS, allowAll = true, migratedLegacyDefault = true)
            write(migrated)
            val confirmed = read()
            check(confirmed == migrated)
            confirmed.toFacts()
        } else {
            saved.toFacts()
        }
    } catch (_: Exception) {
        unavailable("无法读取本机网络访问规则。请重试。")
    }

    private fun readFacts() = try { read().toFacts() }
        catch (_: Exception) { unavailable("无法读取本机网络访问规则。请重试。") }

    private fun unavailable(message: String) = EgressAllowListFacts(failure = message)
    private fun Saved.toFacts() = EgressAllowListFacts(
        rules = hosts.map { EgressRule(id = it, host = it) },
        writable = FactState.YES,
        allowAllOverride = allowAll,
    )

    private fun read(): Saved {
        val bytes = try { disk.readFully() } catch (error: FileNotFoundException) {
            if (disk.baseFile.exists() || File(disk.baseFile.path + ".bak").exists() ||
                disk.baseFile.parentFile?.let { it.isDirectory && it.canRead() && it.canExecute() } != true) throw error
            // PC-20261204: Fresh install defaults to allow-all while keeping DEFAULT_HOSTS stashed.
            return Saved(DEFAULT_HOSTS, allowAll = true, migratedLegacyDefault = true)
        }
        val obj = JSONObject(bytes.toString(Charsets.UTF_8))
        require(obj.get("version") == 1)
        val allowAll = obj.get("allowAll") as Boolean
        val migratedLegacyDefault = obj.optBoolean("migratedLegacyDefault", false)
        val entries = obj.getJSONArray("hosts")
        val hosts = LinkedHashSet<String>()
        for (i in 0 until entries.length()) {
            val entry = entries.get(i) as String
            require(egressEntryValue(entry) == entry && validateEgressEntry(entry, hosts) == null)
            hosts.add(entry)
        }
        return Saved(hosts.toList(), allowAll, migratedLegacyDefault)
    }

    companion object {
        internal val DEFAULT_HOSTS = listOf(
            "wttr.in", "api.open-meteo.com", "geocoding-api.open-meteo.com", "api.github.com",
            "raw.githubusercontent.com", "github.com", "pypi.org", "files.pythonhosted.org",
            "registry.npmjs.org", "cdn.jsdelivr.net", "unpkg.com", "en.wikipedia.org",
            "zh.wikipedia.org", "example.com",
        )
        private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".home.arpa", ".internal", ".localdomain")

        internal fun isLocalOrPrivateCleartextHost(rawHost: String): Boolean {
            var host = rawHost.trim().lowercase()
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length - 1)
            }
            val zone = host.indexOf('%')
            if (zone >= 0) host = host.substring(0, zone)
            if (host.endsWith(".")) host = host.dropLast(1)
            if (host.isEmpty()) return false
            if (host == "localhost" || LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
            if (':' in host) return isLocalOrPrivateIPv6(host)
            if ('.' !in host) return true
            parseIPv4(host)?.let { return isLocalOrPrivateIPv4(it) }
            return false
        }

        private fun parseIPv4(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = IntArray(4)
            for (i in 0..3) {
                val part = parts[i]
                if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                out[i] = value
            }
            return out
        }

        private fun isLocalOrPrivateIPv4(octets: IntArray): Boolean {
            val a = octets[0]
            val b = octets[1]
            return a == 127 ||
                (a == 0 && b == 0 && octets[2] == 0 && octets[3] == 0) ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }

        private fun isLocalOrPrivateIPv6(host: String): Boolean {
            if (host == "::1" || host == "::" || host == "0:0:0:0:0:0:0:1" || host == "0:0:0:0:0:0:0:0") return true
            if (host.startsWith("::ffff:")) {
                val mapped = host.removePrefix("::ffff:")
                parseIPv4(mapped)?.let { return isLocalOrPrivateIPv4(it) }
                val hex = mapped.split(':')
                if (hex.size == 2) {
                    val hi = hex[0].toIntOrNull(16)
                    val lo = hex[1].toIntOrNull(16)
                    if (hi != null && lo != null && hi in 0..0xffff && lo in 0..0xffff) {
                        return isLocalOrPrivateIPv4(intArrayOf(hi shr 8, hi and 0xff, lo shr 8, lo and 0xff))
                    }
                }
            }
            val first = host.substringBefore(':').toIntOrNull(16) ?: return false
            return first in 0xfc00..0xfdff || first in 0xfe80..0xfebf
        }
        private var instance: NetworkAccessSettings? = null
        @Synchronized fun get(context: Context): NetworkAccessSettings =
            instance ?: NetworkAccessSettings(File(context.applicationContext.filesDir, "egress-settings.json"))
                .also { instance = it }
    }
}
