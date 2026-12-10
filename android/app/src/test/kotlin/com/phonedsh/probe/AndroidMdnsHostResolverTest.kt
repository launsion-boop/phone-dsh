// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsName
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AndroidMdnsHostResolverTest {
    @Before
    fun setUp() {
        AndroidMdnsHostResolver.clearCacheForTesting()
    }

    @After
    fun tearDown() {
        AndroidMdnsHostResolver.clearCacheForTesting()
    }

    @Test
    fun fallsBackToMdnsForLocalHostCachesResultAndRespectsInvalidation() {
        val clockMs = AtomicLong(1_000L)
        val mdnsCalls = AtomicInteger(0)
        val expectedBytes = byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 88.toByte())
        val resolver = AndroidMdnsHostResolver(
            systemResolver = { throw UnknownHostException("Unable to resolve host \"$it\"") },
            mdnsQueryOverride = { host ->
                mdnsCalls.incrementAndGet()
                assertEquals("metalio-000001.local", host)
                InetAddress.getByAddress(host, expectedBytes)
            },
            nowMs = { clockMs.get() },
        )

        val first = resolver.resolve("metalio-000001.local")
        assertEquals("metalio-000001.local", first.hostName)
        assertArrayEquals(expectedBytes, first.address)
        assertEquals(1, mdnsCalls.get())

        // Second lookup within TTL hits cache without re-querying mDNS
        clockMs.set(5_000L)
        val second = resolver.resolve("METALIO-000001.LOCAL.")
        assertEquals("metalio-000001.local", second.hostName)
        assertArrayEquals(expectedBytes, second.address)
        assertEquals(1, mdnsCalls.get())

        // Invalidation forces fresh mDNS lookup
        AndroidMdnsHostResolver.invalidate("metalio-000001.local")
        val third = resolver.resolve("metalio-000001.local")
        assertArrayEquals(expectedBytes, third.address)
        assertEquals(2, mdnsCalls.get())
    }

    @Test
    fun nonLocalHostDoesNotInvokeMdnsFallback() {
        val mdnsCalls = AtomicInteger(0)
        val resolver = AndroidMdnsHostResolver(
            systemResolver = { throw UnknownHostException("no dns") },
            mdnsQueryOverride = {
                mdnsCalls.incrementAndGet()
                InetAddress.getByAddress(it, byteArrayOf(192.toByte(), 168.toByte(), 1, 2))
            },
        )

        var threw = false
        try {
            resolver.resolve("example.com")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, mdnsCalls.get())
    }

    @Test
    fun parsesValidatedOnLinkARecordAndRejectsOffSubnetOrZeroTtl() {
        val subnets = listOf(byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 10.toByte()) to 24)
        val validPacket = buildMdnsAResponse(
            hostLabels = listOf("metalio-000001", "local"),
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 42.toByte()),
            ttlSeconds = 120L,
        )
        val resolved = AndroidMdnsHostResolver.parseValidatedARecordForHost(
            host = "metalio-000001.local",
            datagram = validPacket,
            length = validPacket.size,
            subnets = subnets,
        )
        assertNotNull(resolved)
        assertEquals("metalio-000001.local", resolved!!.hostName)
        assertEquals("192.168.31.42", resolved.hostAddress)

        // Off-subnet IPv4 MUST be rejected
        val offSubnet = buildMdnsAResponse(
            hostLabels = listOf("metalio-000001", "local"),
            ipv4 = byteArrayOf(10, 0, 0, 5),
            ttlSeconds = 120L,
        )
        assertNull(
            AndroidMdnsHostResolver.parseValidatedARecordForHost(
                host = "metalio-000001.local",
                datagram = offSubnet,
                length = offSubnet.size,
                subnets = subnets,
            ),
        )

        // Loopback IPv4 MUST be rejected
        val loopback = buildMdnsAResponse(
            hostLabels = listOf("metalio-000001", "local"),
            ipv4 = byteArrayOf(127, 0, 0, 1),
            ttlSeconds = 120L,
        )
        assertNull(
            AndroidMdnsHostResolver.parseValidatedARecordForHost(
                host = "metalio-000001.local",
                datagram = loopback,
                length = loopback.size,
                subnets = subnets,
            ),
        )

        // TTL=0 goodbye record MUST be rejected
        val goodbye = buildMdnsAResponse(
            hostLabels = listOf("metalio-000001", "local"),
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 31.toByte(), 42.toByte()),
            ttlSeconds = 0L,
        )
        assertNull(
            AndroidMdnsHostResolver.parseValidatedARecordForHost(
                host = "metalio-000001.local",
                datagram = goodbye,
                length = goodbye.size,
                subnets = subnets,
            ),
        )
    }

    @Test
    fun encodesStandardAndQuMdnsARecordQueries() {
        val name = DnsName.of("metalio-000001", "local")
        val stdQuery = AndroidMdnsHostResolver.encodeARecordQuery(name, queryId = 0x1234, unicastResponse = false)
        assertEquals(0x12, stdQuery[0].toInt() and 0xFF)
        assertEquals(0x34, stdQuery[1].toInt() and 0xFF)
        // Last two bytes = QCLASS (0x0001)
        assertEquals(0x00, stdQuery[stdQuery.size - 2].toInt() and 0xFF)
        assertEquals(0x01, stdQuery[stdQuery.size - 1].toInt() and 0xFF)

        val quQuery = AndroidMdnsHostResolver.encodeARecordQuery(name, queryId = 0, unicastResponse = true)
        assertEquals(0x80, quQuery[quQuery.size - 2].toInt() and 0xFF)
        assertEquals(0x01, quQuery[quQuery.size - 1].toInt() and 0xFF)

        assertTrue(AndroidMdnsHostResolver.isMdnsLocalHost("metalio-000001.local"))
        assertFalse(AndroidMdnsHostResolver.isMdnsLocalHost(".local"))
        assertFalse(AndroidMdnsHostResolver.isMdnsLocalHost("192.168.1.50"))
    }

    private fun buildMdnsAResponse(
        hostLabels: List<String>,
        ipv4: ByteArray,
        ttlSeconds: Long,
        queryId: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun u32(v: Long) {
            u16(((v ushr 16) and 0xFFFF).toInt())
            u16((v and 0xFFFF).toInt())
        }
        u16(queryId)
        u16(0x8400) // QR=1, AA=1, RCODE=0
        u16(0) // QDCOUNT
        u16(1) // ANCOUNT
        u16(0) // NSCOUNT
        u16(0) // ARCOUNT
        for (label in hostLabels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        u16(1) // TYPE_A
        u16(DnsMessageParser.CLASS_IN or 0x8000) // cache-flush + IN
        u32(ttlSeconds)
        u16(4)
        out.write(ipv4)
        return out.toByteArray()
    }
}
