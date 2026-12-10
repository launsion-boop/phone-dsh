// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.probe.AndroidMdnsHostResolver
import java.io.ByteArrayOutputStream
import java.net.UnknownHostException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Deterministic proof of the Metalio LAN discovery fix (`spec/device/v1/metalio-elf-app.md` §3.3).
 *
 * The regression this pins: Android's `NsdManager.resolveService` reports `host` as a resolved
 * IPv4 literal and never the DNS-SD SRV target, so a real E-Ink unit advertising
 * `Metalio E-Ink 4` / `metalio-a1b2c3.local:8443` was silently dropped. Discovery now folds raw
 * mDNS responses instead, and these tests drive that fold with hand-built wire packets — no
 * socket, no `Context`, no `NsdManager`.
 */
class MetalioLanDiscoveryTest {
    private val subnets = listOf(byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 0) to 24)

    @Before
    fun setUp() {
        AndroidMdnsHostResolver.clearCacheForTesting()
    }

    @After
    fun tearDown() {
        AndroidMdnsHostResolver.clearCacheForTesting()
    }

    @Test
    fun discoversSpacedMetalioAdvertisementFromRawMdnsAndCachesItsARecord() {
        val discovery = newDiscovery()
        val packet = buildResponse(
            answers = listOf(
                ptr(INSTANCE, ttl = 120L),
                srv(INSTANCE, target = "metalio-a1b2c3.local", port = 8443, ttl = 120L),
                txt(INSTANCE, listOf("profile=pdsh-mcp-1"), ttl = 4500L),
            ),
            additionals = listOf(aRecord("metalio-a1b2c3.local", IPV4_88, ttl = 120L)),
        )

        assertTrue(discovery.ingest(packet, packet.size, subnets, nowMs = 1_000L))

        val devices = discovery.devices.value
        assertEquals(1, devices.size)
        val device = devices.single()
        // The SRV target hostname is preserved verbatim; the spaced instance label is the name.
        assertEquals("metalio-a1b2c3.local", device.host)
        assertEquals(8443, device.port)
        assertEquals("Metalio E-Ink 4", device.serviceName)
        assertTrue(device.isMetalio)
        assertFalse(device.enrolled)

        // The A record is reachable both through the discovery cache and the shared resolver.
        val cached = discovery.cachedAddress("metalio-a1b2c3.local")
        assertNotNull(cached)
        assertEquals("192.168.31.88", cached!!.hostAddress)

        val resolver = AndroidMdnsHostResolver(
            systemResolver = { throw UnknownHostException("no system DNS for $it") },
            nowMs = { 1_000L },
        )
        assertEquals("192.168.31.88", resolver.resolve("metalio-a1b2c3.local").hostAddress)

        // A goodbye PTR (TTL 0) removes it again.
        val goodbye = buildResponse(answers = listOf(ptr(INSTANCE, ttl = 0L)))
        discovery.ingest(goodbye, goodbye.size, subnets, nowMs = 2_000L)
        assertTrue(discovery.devices.value.isEmpty())
    }

    @Test
    fun tagsNonMetalioAdvertisementsFalseAndKeepsThemVisible() {
        val discovery = newDiscovery()
        val packet = buildResponse(
            answers = listOf(
                ptr(SPEAKER, ttl = 120L),
                srv(SPEAKER, target = "speaker-01.local", port = 443, ttl = 120L),
                txt(SPEAKER, listOf("profile=pdsh-mcp-1"), ttl = 4500L),
            ),
            additionals = listOf(aRecord("speaker-01.local", IPV4_200, ttl = 120L)),
        )

        assertTrue(discovery.ingest(packet, packet.size, subnets, nowMs = 1_000L))

        val device = discovery.devices.value.single()
        assertEquals("Kitchen Speaker", device.serviceName)
        assertEquals("speaker-01.local", device.host)
        assertEquals(443, device.port)
        assertFalse(device.isMetalio)
    }

    @Test
    fun detectsMetalioFromTxtModelEvenWhenHostAndNameAreNeutral() {
        val discovery = newDiscovery()
        val packet = buildResponse(
            answers = listOf(
                ptr(EINK, ttl = 120L),
                srv(EINK, target = "eink-42.local", port = 8443, ttl = 120L),
                txt(EINK, listOf("profile=pdsh-mcp-1", "model=Metalio E-Ink 4"), ttl = 4500L),
            ),
        )

        assertTrue(discovery.ingest(packet, packet.size, subnets, nowMs = 1_000L))

        val device = discovery.devices.value.single()
        assertEquals("eink-42.local", device.host)
        assertTrue(device.isMetalio)
    }

    @Test
    fun rejectsOffLinkAddressesMalformedPacketsAndNonHostnameTargets() {
        val discovery = newDiscovery()

        // Off-subnet A record: the advertisement is still valid, the address must not be cached.
        val offLink = buildResponse(
            answers = listOf(
                ptr(INSTANCE, ttl = 120L),
                srv(INSTANCE, target = "metalio-a1b2c3.local", port = 8443, ttl = 120L),
                txt(INSTANCE, listOf("profile=pdsh-mcp-1"), ttl = 4500L),
            ),
            additionals = listOf(aRecord("metalio-a1b2c3.local", byteArrayOf(10, 0, 0, 5), ttl = 120L)),
        )
        assertTrue(discovery.ingest(offLink, offLink.size, subnets, nowMs = 1_000L))
        assertEquals(1, discovery.devices.value.size)
        assertNull(discovery.cachedAddress("metalio-a1b2c3.local"))
        val resolver = AndroidMdnsHostResolver(
            systemResolver = { throw UnknownHostException("no system DNS for $it") },
            nowMs = { 1_000L },
        )
        var threw = false
        try {
            resolver.resolve("metalio-a1b2c3.local")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue("off-link A record must never be cached", threw)

        // A truncated datagram is refused outright.
        assertFalse(discovery.ingest(offLink.copyOf(offLink.size - 3), offLink.size - 3, subnets, nowMs = 2_000L))

        // `192.168.31.88` is not a legal `lan-mcp.md` canon hostname (numeric final label).
        val numericTarget = newDiscovery()
        val numeric = buildResponse(
            answers = listOf(
                ptr(INSTANCE, ttl = 120L),
                srv(INSTANCE, target = "192.168.31.88", port = 8443, ttl = 120L),
                txt(INSTANCE, listOf("profile=pdsh-mcp-1"), ttl = 4500L),
            ),
        )
        assertTrue(numericTarget.ingest(numeric, numeric.size, subnets, nowMs = 1_000L))
        assertTrue(numericTarget.devices.value.isEmpty())

        // Missing the `pdsh-mcp-1` profile TXT is outside the profile, as on iOS.
        val noProfile = newDiscovery()
        val unprofiled = buildResponse(
            answers = listOf(
                ptr(INSTANCE, ttl = 120L),
                srv(INSTANCE, target = "metalio-a1b2c3.local", port = 8443, ttl = 120L),
                txt(INSTANCE, listOf("path=/mcp"), ttl = 4500L),
            ),
        )
        assertTrue(noProfile.ingest(unprofiled, unprofiled.size, subnets, nowMs = 1_000L))
        assertTrue(noProfile.devices.value.isEmpty())
    }

    @Test
    fun parsesDnsSdTxtStringsWithoutLosingOrInventingEntries() {
        val raw = ByteArrayOutputStream().apply {
            for (entry in listOf("profile=pdsh-mcp-1", "model=Metalio E-Ink 4", "no-separator")) {
                val bytes = entry.toByteArray(Charsets.UTF_8)
                write(bytes.size)
                write(bytes)
            }
        }.toByteArray()

        val parsed = MetalioLanDiscovery.parseTxtAttributes(raw)
        assertEquals("pdsh-mcp-1", parsed["profile"])
        assertEquals("Metalio E-Ink 4", parsed["model"])
        assertFalse(parsed.containsKey("no-separator"))
    }

    private fun newDiscovery(
        isEnrolled: (String, Int) -> Boolean = { _, _ -> false },
    ): MetalioLanDiscovery = MetalioLanDiscovery(context = null, isEnrolled = isEnrolled)

    // MARK: - Wire helpers (no compression, so the fixture is readable byte by byte)

    private class Record(
        val name: String,
        val type: Int,
        val ttlSeconds: Long,
        val rdata: ByteArray,
    )

    private fun ptr(instance: String, ttl: Long) = Record(
        name = SERVICE_TYPE,
        type = DnsMessageParser.TYPE_PTR,
        ttlSeconds = ttl,
        rdata = encodeName(instance),
    )

    private fun srv(instance: String, target: String, port: Int, ttl: Long) = Record(
        name = instance,
        type = DnsMessageParser.TYPE_SRV,
        ttlSeconds = ttl,
        rdata = ByteArrayOutputStream().apply {
            write(0); write(0) // priority
            write(0); write(0) // weight
            write(port shr 8 and 0xFF); write(port and 0xFF)
            write(encodeName(target))
        }.toByteArray(),
    )

    private fun txt(instance: String, entries: List<String>, ttl: Long) = Record(
        name = instance,
        type = DnsMessageParser.TYPE_TXT,
        ttlSeconds = ttl,
        rdata = ByteArrayOutputStream().apply {
            for (entry in entries) {
                val bytes = entry.toByteArray(Charsets.UTF_8)
                write(bytes.size)
                write(bytes)
            }
        }.toByteArray(),
    )

    private fun aRecord(host: String, ipv4: ByteArray, ttl: Long) = Record(
        name = host,
        type = 1, // TYPE_A
        ttlSeconds = ttl,
        rdata = ipv4,
    )

    private fun buildResponse(answers: List<Record>, additionals: List<Record> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        fun u32(value: Long) {
            u16(((value ushr 16) and 0xFFFF).toInt())
            u16((value and 0xFFFF).toInt())
        }
        u16(0) // id
        u16(0x8400) // QR=1, AA=1, RCODE=0
        u16(0) // QDCOUNT
        u16(answers.size)
        u16(0) // NSCOUNT
        u16(additionals.size)
        for (record in answers + additionals) {
            out.write(encodeName(record.name))
            u16(record.type)
            u16(DnsMessageParser.CLASS_IN or 0x8000) // cache-flush
            u32(record.ttlSeconds)
            u16(record.rdata.size)
            out.write(record.rdata)
        }
        return out.toByteArray()
    }

    private fun encodeName(dotted: String): ByteArray = ByteArrayOutputStream().apply {
        for (label in dotted.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..63) { "label too long: $label" }
            write(bytes.size)
            write(bytes)
        }
        write(0)
    }.toByteArray()

    private companion object {
        private const val SERVICE_TYPE = "_pdsh-mcp._tcp.local"
        private const val INSTANCE = "Metalio E-Ink 4._pdsh-mcp._tcp.local"
        private const val SPEAKER = "Kitchen Speaker._pdsh-mcp._tcp.local"
        private const val EINK = "E-Ink 42._pdsh-mcp._tcp.local"
        private val IPV4_88 = byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 88.toByte())
        private val IPV4_200 = byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 200.toByte())
    }
}
