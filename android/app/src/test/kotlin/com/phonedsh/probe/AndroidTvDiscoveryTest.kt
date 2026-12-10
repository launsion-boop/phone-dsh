// phone-dsh — :app tests: bounded mDNS TV friendly-name parsing, TYPE_A filtering, and candidate ranking.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe

import com.phonedsh.adb.TvDeviceRecord
import com.phonedsh.domain.connector.lan.DnsMessageParser
import com.phonedsh.domain.connector.lan.DnsParseResult
import com.phonedsh.ui.page.AndroidAdbCandidateKind
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidTvDiscoveryTest {
    private val lanSubnet = listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 50) to 24)

    @Test
    fun parsesCastFnFriendlyNameAndCompressedARecordOnSubnet() {
        val datagram = buildCastMdnsResponse(
            instanceLabel = "Chromecast-1234",
            srvHost = listOf("living-tv", "local"),
            fnValue = "Living Room OLED TV",
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 1, 77),
            aTtl = 120,
            useCompressedAName = true,
        )
        val parsed = DnsMessageParser.parse(datagram) as DnsParseResult.Ok
        val collector = TvMdnsCollector()
        collector.accept(datagram, datagram.size, parsed.message, "192.168.1.99", lanSubnet)

        val hits = collector.hits()
        assertEquals(1, hits.size)
        // Must resolve via the validated TYPE_A record (.77), NOT the sender IP (.99).
        assertEquals("192.168.1.77", hits[0].host)
        assertEquals("Living Room OLED TV", hits[0].friendlyName)
        assertEquals(TvMdnsServiceType.GOOGLE_CAST, hits[0].serviceType)
    }

    @Test
    fun rejectsSpoofedLoopbackLinkLocalMulticastOffSubnetAndGoodbyeARecords() {
        val badIps = listOf(
            byteArrayOf(127, 0, 0, 1),
            byteArrayOf(169.toByte(), 254.toByte(), 1, 2),
            byteArrayOf(224.toByte(), 0, 0, 251.toByte()),
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(8, 8, 8, 8), // off-subnet
            byteArrayOf(10, 0, 0, 5), // off-subnet
        )
        for (ip in badIps) {
            assertFalse("Should reject ${ip.map { it.toInt() and 0xFF }}", TvMdnsCollector.isValidOnLinkUnicastIpv4(ip, lanSubnet))
            val pkt = buildCastMdnsResponse(
                instanceLabel = "Evil-TV",
                srvHost = listOf("evil", "local"),
                fnValue = "Evil",
                ipv4 = ip,
                aTtl = 120,
                useCompressedAName = false,
            )
            assertTrue(TvMdnsCollector.extractValidatedARecords(pkt, pkt.size, lanSubnet).isEmpty())
        }

        // TTL == 0 (mDNS goodbye) MUST be ignored.
        val goodbye = buildCastMdnsResponse(
            instanceLabel = "Bye-TV",
            srvHost = listOf("bye", "local"),
            fnValue = "Bye",
            ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 1, 88),
            aTtl = 0,
            useCompressedAName = false,
        )
        assertTrue(TvMdnsCollector.extractValidatedARecords(goodbye, goodbye.size, lanSubnet).isEmpty())
    }

    @Test
    fun parseCastFriendlyNameHandlesRawTxtFramingSafely() {
        val txt = encodeTxt("id=abc", "FN=Sony Bravia 65", "md=BRAVIA")
        assertEquals("Sony Bravia 65", TvMdnsCollector.parseCastFriendlyName(txt))
        // Truncated TXT length returns null safely.
        assertNull(TvMdnsCollector.parseCastFriendlyName(byteArrayOf(20, 'f'.code.toByte(), 'n'.code.toByte())))
    }

    @Test
    fun mergePrioritizesNamesAndNeverMarksControllableFromMdnsAlone() {
        val openPorts = mapOf(
            "192.168.1.10" to setOf(5555, 8009),
            "192.168.1.20" to setOf(5555),
            "192.168.1.30" to setOf(8009),
            "192.168.1.40" to setOf(5555),
        )
        val mdnsHits = listOf(
            // Both _googlecast and _androidtvremote2 for .10 -> _androidtvremote2 wins.
            TvMdnsHit("192.168.1.10", "Cast Name", TvMdnsServiceType.GOOGLE_CAST),
            TvMdnsHit("192.168.1.10", "Mi TV Master", TvMdnsServiceType.ANDROID_TV_REMOTE),
            // mDNS-only host .50 (no TCP 5555) -> controllable MUST remain false!
            TvMdnsHit("192.168.1.50", "Bedroom Cast", TvMdnsServiceType.GOOGLE_CAST),
        )
        val remembered = listOf(
            TvDeviceRecord("SER-10", "Old Model", "192.168.1.10", 5555, lastSeenEpochSeconds = 500),
            TvDeviceRecord("SER-20", "Shield TV Pro", "192.168.1.20", 5555, lastSeenEpochSeconds = 400),
        )

        val merged = TvDiscoveryMerge.merge(openPorts, mdnsHits, remembered)
        val byHost = merged.associateBy { it.host }

        // Name priority: mDNS (_androidtvremote2 > _googlecast) > remembered.model > "TV · $host".
        assertEquals("Mi TV Master", byHost.getValue("192.168.1.10").displayName)
        assertTrue(byHost.getValue("192.168.1.10").controllable)
        assertEquals(AndroidAdbCandidateKind.ANDROID_TV, byHost.getValue("192.168.1.10").kind)

        assertEquals("Shield TV Pro", byHost.getValue("192.168.1.20").displayName)
        assertTrue(byHost.getValue("192.168.1.20").controllable)

        assertEquals("TV · 192.168.1.40", byHost.getValue("192.168.1.40").displayName)
        assertTrue(byHost.getValue("192.168.1.40").controllable)

        // Non-5555 and mDNS-only devices MUST NEVER be marked controllable!
        assertFalse(byHost.getValue("192.168.1.30").controllable)
        assertEquals("局域网设备 · 192.168.1.30", byHost.getValue("192.168.1.30").displayName)
        assertFalse(byHost.getValue("192.168.1.50").controllable)
        assertEquals("Bedroom Cast", byHost.getValue("192.168.1.50").displayName)
        assertEquals(AndroidAdbCandidateKind.CAST, byHost.getValue("192.168.1.50").kind)

        // All controllable candidates must sort ahead of non-controllable ones.
        val firstNonControllable = merged.indexOfFirst { !it.controllable }
        assertEquals(3, firstNonControllable)
    }

    @Test
    fun mergeRecognizesAlternateAdbPort4555AsControllableAndroidTv() {
        val merged = TvDiscoveryMerge.merge(
            openPorts = mapOf("192.0.2.25" to setOf(4555)),
        )
        assertEquals(1, merged.size)
        val tv = merged.single()
        assertEquals("192.0.2.25:4555", tv.id)
        assertEquals(4555, tv.port)
        assertEquals(AndroidAdbCandidateKind.ANDROID_TV, tv.kind)
        assertTrue(tv.controllable)
    }

    private fun encodeTxt(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            val bytes = e.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun buildCastMdnsResponse(
        instanceLabel: String,
        srvHost: List<String>,
        fnValue: String,
        ipv4: ByteArray,
        aTtl: Long,
        useCompressedAName: Boolean,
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
        fun writeName(labels: List<String>) {
            for (label in labels) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
        }

        val serviceLabels = listOf("_googlecast", "_tcp", "local")
        val instanceLabels = listOf(instanceLabel) + serviceLabels

        // Header: ID=0, QR=1 (0x8400), QD=0, AN=4, NS=0, AR=0
        u16(0); u16(0x8400); u16(0); u16(4); u16(0); u16(0)

        // 1. PTR _googlecast._tcp.local -> instance
        writeName(serviceLabels)
        u16(DnsMessageParser.TYPE_PTR); u16(DnsMessageParser.CLASS_IN); u32(120)
        val ptrRdata = ByteArrayOutputStream().apply {
            for (l in instanceLabels) {
                val b = l.toByteArray(Charsets.UTF_8)
                write(b.size); write(b)
            }
            write(0)
        }.toByteArray()
        u16(ptrRdata.size); out.write(ptrRdata)

        // 2. SRV instance -> srvHost:8009
        writeName(instanceLabels)
        u16(DnsMessageParser.TYPE_SRV); u16(DnsMessageParser.CLASS_IN); u32(120)
        val srvTargetOffsetInRdata = 6
        val srvRdata = ByteArrayOutputStream().apply {
            write(0); write(0); write(0); write(0)
            write((8009 ushr 8) and 0xFF); write(8009 and 0xFF)
            for (l in srvHost) {
                val b = l.toByteArray(Charsets.UTF_8)
                write(b.size); write(b)
            }
            write(0)
        }.toByteArray()
        u16(srvRdata.size)
        val srvTargetPointer = out.size() + srvTargetOffsetInRdata
        out.write(srvRdata)

        // 3. TXT instance -> fn=<fnValue>
        writeName(instanceLabels)
        u16(DnsMessageParser.TYPE_TXT); u16(DnsMessageParser.CLASS_IN); u32(120)
        val txtRdata = encodeTxt("fn=$fnValue", "id=cast-1")
        u16(txtRdata.size); out.write(txtRdata)

        // 4. A srvHost -> ipv4 (optionally compressed pointer back to SRV target)
        if (useCompressedAName) {
            u16(0xC000 or srvTargetPointer)
        } else {
            writeName(srvHost)
        }
        u16(1); u16(DnsMessageParser.CLASS_IN); u32(aTtl)
        u16(4); out.write(ipv4)

        return out.toByteArray()
    }
}
