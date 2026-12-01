// phone-dsh — :app tests: LAN SPKI SHA-256 pinning, lan-names-v2 golden regression, TrustManager & MCP store.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.SecurityLevel
import com.phonedsh.ui.page.FactState
import com.phonedsh.ui.page.LanCandidateFact
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLanPinStoreTest {
    private val fixedNow: Instant = Instant.parse("2027-01-15T12:00:00Z")
    private val fixedClock: Clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    private class FakeSecureStore : SecureStore {
        override val level: SecurityLevel = SecurityLevel.SOFTWARE
        val values = LinkedHashMap<String, ByteArray>()
        var failDelete: Boolean = false

        override suspend fun put(key: String, value: ByteArray) {
            values[key] = value.copyOf()
        }

        override suspend fun get(key: String): SecureLookup =
            values[key]?.let { SecureLookup.Found(it.copyOf()) } ?: SecureLookup.Absent

        override suspend fun delete(key: String) {
            if (failDelete) throw IllegalStateException("simulated keystore delete failure")
            values.remove(key)
        }
    }

    @Test
    fun canonicalHostnameMatchesSharedALabelGoldenVectors() {
        val repoRoot = requireNotNull(System.getProperty("pdsh.repo.root")) { "pdsh.repo.root missing" }
        val golden = File(repoRoot, "spec/device/v1/golden/lan-discovery-alabel.jsonl")
        val lines = golden.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertTrue(lines.isNotEmpty())
        var accepted = 0
        var rejected = 0
        for (line in lines) {
            val row = JsonValue.parse(line) as JsonObject
            val name = (row["name"] as JsonString).value
            val host = (row["host"] as JsonString).value
            val expectedUrl = (row["url"] as? JsonString)?.value
            val canon = LanCanonicalizer.canonicalHostname(host)
            if (expectedUrl != null) {
                accepted++
                assertNotNull("Expected valid host for $name", canon)
                assertTrue("Expected url to contain $canon for $name", expectedUrl.startsWith("https://$canon"))
            } else {
                rejected++
                assertNull("Expected invalid/A-label host rejected for $name ($host)", canon)
            }
        }
        assertTrue(accepted > 0 && rejected > 0)
    }

    @Test
    fun pinFormatAndEnrollmentEnforceStrictRulesAndSecretIsolation() {
        val dir = Files.createTempDirectory("pdsh-lan-pin-store")
        val file = dir.resolve("lan-pins.json").toFile()
        val secure = FakeSecureStore()
        val store = AndroidLanPinStore(file, secure, log = {})

        val rawDigest = ByteArray(32) { it.toByte() }.apply {
            this[0] = 0xFB.toByte()
            this[1] = 0xEF.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xFE.toByte()
            this[4] = 0xFC.toByte()
            this[5] = 0xFF.toByte()
        }
        val validB64 = Base64.getEncoder().encodeToString(rawDigest)
        assertTrue(validB64.contains('+'))
        assertTrue(validB64.contains('/'))
        val pin1 = "sha256/$validB64"
        val pin2 = LanCertificatePin.fromSpkiDer("second-spki-der".toByteArray()).value
        val pin3 = LanCertificatePin.fromSpkiDer("third-spki-der".toByteArray()).value

        assertNotNull(LanCertificatePin.parse(pin1))
        for (bad in listOf(
            "",
            validB64,
            "sha1/$validB64",
            "SHA256/$validB64",
            "sha256/" + validB64.dropLast(1),
            "sha256/$validB64=",
            "sha256/" + validB64.replace('+', '-'),
            "sha256/" + validB64.replace('/', '_'),
            "sha256/" + "A".repeat(42) + "B=", // non-canonical trailing bits
        )) {
            assertNull("Expected invalid pin rejected: $bad", LanCertificatePin.parse(bad))
        }

        // Reject A-labels, IP literals, non-https, non-/mcp, and invalid pin set sizes.
        for (badUrl in listOf(
            "https://xn--bcher-kva.local/mcp",
            "https://192.168.1.5/mcp",
            "https://[::1]/mcp",
            "http://lamp.local/mcp",
            "https://lamp.local/other",
            "https://LAMP.local/mcp",
            "https://lamp.local./mcp",
        )) {
            assertThrowsIllegalArg("url=$badUrl") { store.enroll(badUrl, listOf(pin1)) }
        }
        assertThrowsIllegalArg("empty pins") { store.enroll("https://lamp.local/mcp", emptyList()) }
        assertThrowsIllegalArg("duplicate pins") { store.enroll("https://lamp.local/mcp", listOf(pin1, pin1)) }
        assertThrowsIllegalArg("3 pins") { store.enroll("https://lamp.local/mcp", listOf(pin1, pin2, pin3)) }

        val bearerSecret = "pdsh-lan-secret-token-998877"
        val enrolled = store.enroll(
            url = "https://lamp.local:8443/mcp",
            pins = listOf(pin1, pin2),
            serverName = "Desk Lamp",
            displayName = "Living Room Lamp",
            bearerToken = bearerSecret,
        )
        assertEquals("https://lamp.local:8443/mcp", enrolled.url)
        assertEquals("lamp.local", enrolled.host)
        assertEquals(8443, enrolled.port)
        assertTrue(store.hasCredential(enrolled.url))
        assertEquals(bearerSecret, store.readBearerToken(enrolled.url))

        // Secret MUST NOT appear in on-disk JSON or MCP draft.
        val diskJson = file.readText(Charsets.UTF_8)
        assertFalse("Bearer token leaked to JSON", diskJson.contains(bearerSecret))

        val draft = requireNotNull(store.toMcpServerDraft(enrolled.url))
        assertEquals("Desk Lamp", draft.name)
        assertEquals(enrolled.url, draft.url)
        assertEquals("", draft.headers.single().value)
        assertEquals(FactState.YES, draft.headers.single().hasStoredValue)
        assertFalse(draft.toString().contains(bearerSecret))

        // Candidate draft for unpinned candidate never enrolls or stores credentials.
        val unpinnedDraft = requireNotNull(
            store.toMcpServerDraft(LanCandidateFact("id", "Kitchen", "https://kitchen.local/mcp")),
        )
        assertEquals(FactState.NO, unpinnedDraft.headers.single().hasStoredValue)
        assertNull(store.entry("https://kitchen.local/mcp"))

        // forget() MUST delete SecureStore credential FIRST and fail closed if delete throws!
        secure.failDelete = true
        val failedForget = try {
            store.forget(enrolled.url)
            false
        } catch (_: IOException) {
            true
        }
        assertTrue("forget must throw IOException when SecureStore.delete fails", failedForget)
        assertNotNull("Pin entry must remain until credential deletion succeeds", store.entry(enrolled.url))
        assertTrue(store.hasCredential(enrolled.url))

        // Once SecureStore.delete succeeds, both credential and pin entry are atomically removed.
        secure.failDelete = false
        assertTrue(store.forget(enrolled.url))
        assertNull(store.entry(enrolled.url))
        assertFalse(store.hasCredential(enrolled.url))
        assertTrue(secure.values.isEmpty())
    }

    @Test
    fun trustManagerAndHostnameVerifierEnforceStrictSpkiSanExpiryEkuAndNoTrustAll() {
        val dir = Files.createTempDirectory("pdsh-lan-tm")
        val store = AndroidLanPinStore(dir.resolve("pins.json").toFile(), FakeSecureStore(), log = {})

        val goodCert = TestCertFactory.create(
            dnsNames = listOf("LAMP.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        val rotatedCert = TestCertFactory.create(
            dnsNames = listOf("lamp.local"),
            sanCritical = true,
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = null, // absent EKU allowed
        )
        val otherKeyCert = TestCertFactory.create(
            dnsNames = listOf("lamp.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )

        val pin1 = LanCertificatePin.fromCertificate(goodCert).value
        val pin2 = LanCertificatePin.fromCertificate(rotatedCert).value
        store.enroll("https://lamp.local:8443/mcp", listOf(pin1, pin2))

        // Even if systemTrustManager trusts everything, a pinned endpoint MUST reject an unenrolled key!
        var systemDelegated = 0
        val permissiveSystemTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                systemDelegated++
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val tm = AndroidLanPinTrustManager(
            expectedHost = "lamp.local",
            expectedPort = 8443,
            pinStore = store,
            systemTrustManager = permissiveSystemTm,
            clock = fixedClock,
        )

        // Primary & rotated pin succeed on 2-arg and 3-arg SSLEngine overloads without consulting system TM.
        tm.checkServerTrusted(arrayOf(goodCert), "ECDHE_ECDSA")
        tm.checkServerTrusted(arrayOf(rotatedCert), "ECDHE_ECDSA", fakeEngine("lamp.local"))
        assertEquals(0, systemDelegated)

        // Unenrolled key MUST fail with TLS_PIN_MISMATCH (never falls back to OS trust!).
        assertPinDiagnostic(LanPinDiagnostic.TLS_PIN_MISMATCH) {
            tm.checkServerTrusted(arrayOf(otherKeyCert), "ECDHE_ECDSA")
        }
        assertEquals(0, systemDelegated)

        // 3-arg SSLEngine with wrong or null peerHost MUST fail with TLS_HOSTNAME_INVALID.
        assertPinDiagnostic(LanPinDiagnostic.TLS_HOSTNAME_INVALID) {
            tm.checkServerTrusted(arrayOf(goodCert), "ECDHE_ECDSA", fakeEngine("evil.local"))
        }
        assertPinDiagnostic(LanPinDiagnostic.TLS_HOSTNAME_INVALID) {
            tm.checkServerTrusted(arrayOf(goodCert), "ECDHE_ECDSA", fakeEngine(null))
        }

        // checkClientTrusted MUST always throw CertificateException.
        assertThrowsCertException { tm.checkClientTrusted(arrayOf(goodCert), "EC") }
        assertThrowsCertException { tm.checkClientTrusted(arrayOf(goodCert), "EC", null as SSLSocket?) }
        assertThrowsCertException { tm.checkClientTrusted(arrayOf(goodCert), "EC", fakeEngine("lamp.local")) }

        // Wildcard SAN, CN-only, expired, not-yet-valid, wrong EKU all fail closed with exact diagnostic!
        val sameKeyPair = TestCertFactory.generateEcKeyPair()
        val sameKeyPin = LanCertificatePin.fromSpkiDer(sameKeyPair.public.encoded).value
        store.enroll("https://sensor.local/mcp", listOf(sameKeyPin))
        val sensorTm = AndroidLanPinTrustManager("sensor.local", 443, store, permissiveSystemTm, fixedClock)

        val wildcardCert = TestCertFactory.create(
            keyPair = sameKeyPair,
            dnsNames = listOf("*.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        assertPinDiagnostic(LanPinDiagnostic.TLS_NAME_MISMATCH) {
            sensorTm.checkServerTrusted(arrayOf(wildcardCert), "ECDHE_ECDSA")
        }

        val cnOnlyCert = TestCertFactory.create(
            keyPair = sameKeyPair,
            subjectCn = "sensor.local",
            dnsNames = null,
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        assertPinDiagnostic(LanPinDiagnostic.TLS_NAME_MISMATCH) {
            sensorTm.checkServerTrusted(arrayOf(cnOnlyCert), "ECDHE_ECDSA")
        }

        val expiredCert = TestCertFactory.create(
            keyPair = sameKeyPair,
            dnsNames = listOf("sensor.local"),
            notBefore = fixedNow.minusSeconds(7200),
            notAfter = fixedNow.minusSeconds(5),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        assertPinDiagnostic(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED) {
            sensorTm.checkServerTrusted(arrayOf(expiredCert), "ECDHE_ECDSA")
        }

        val futureCert = TestCertFactory.create(
            keyPair = sameKeyPair,
            dnsNames = listOf("sensor.local"),
            notBefore = fixedNow.plusSeconds(30),
            notAfter = fixedNow.plusSeconds(7200),
            ekuOids = listOf(TestCertFactory.OID_SERVER_AUTH),
        )
        assertPinDiagnostic(LanPinDiagnostic.TLS_CERTIFICATE_EXPIRED) {
            sensorTm.checkServerTrusted(arrayOf(futureCert), "ECDHE_ECDSA")
        }

        val clientOnlyEkuCert = TestCertFactory.create(
            keyPair = sameKeyPair,
            dnsNames = listOf("sensor.local"),
            notBefore = fixedNow.minusSeconds(3600),
            notAfter = fixedNow.plusSeconds(3600),
            ekuOids = listOf(TestCertFactory.OID_CLIENT_AUTH),
        )
        assertPinDiagnostic(LanPinDiagnostic.TLS_EKU_INVALID) {
            sensorTm.checkServerTrusted(arrayOf(clientOnlyEkuCert), "ECDHE_ECDSA")
        }

        // A-label hostname MUST be refused immediately.
        val aLabelTm = AndroidLanPinTrustManager("xn--bcher-kva.local", 443, store, permissiveSystemTm, fixedClock)
        assertPinDiagnostic(LanPinDiagnostic.TLS_HOSTNAME_INVALID) {
            aLabelTm.checkServerTrusted(arrayOf(goodCert), "ECDHE_ECDSA")
        }

        // Unpinned port (443 vs 8443) delegates strictly to systemTrustManager (and real platform TM rejects self-signed!).
        val unpinnedTm = AndroidLanPinTrustManager("lamp.local", 443, store, clock = fixedClock)
        assertThrowsCertException {
            unpinnedTm.checkServerTrusted(arrayOf(goodCert), "ECDHE_ECDSA")
        }

        // HostnameVerifier checks exact host, SAN, validity, EKU, and SPKI pin.
        val hv = AndroidLanPinHostnameVerifier("lamp.local", 8443, store, clock = fixedClock)
        assertTrue(hv.verify("lamp.local", fakeSession(goodCert)))
        assertFalse(hv.verify("other.local", fakeSession(goodCert)))
        assertFalse(hv.verify("lamp.local", fakeSession(otherKeyCert)))

        // AndroidLanTlsConfig builds valid TLS 1.2+ config and rejects A-label hostnames.
        val tlsConfig = AndroidLanTlsConfig.create("lamp.local", 8443, store, clock = fixedClock)
        assertEquals("lamp.local", tlsConfig.host)
        assertEquals(8443, tlsConfig.port)
        assertThrowsIllegalArg("A-label tlsConfig") {
            AndroidLanTlsConfig.create("xn--bcher-kva.local", 443, store)
        }
    }

    private fun assertThrowsIllegalArg(label: String, block: () -> Unit) {
        val threw = try {
            block()
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue("Expected IllegalArgumentException for $label", threw)
    }

    private fun assertThrowsCertException(block: () -> Unit) {
        val threw = try {
            block()
            false
        } catch (_: CertificateException) {
            true
        }
        assertTrue("Expected CertificateException", threw)
    }

    private fun assertPinDiagnostic(expected: LanPinDiagnostic, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected LanPinCertificateException($expected)")
        } catch (ex: LanPinCertificateException) {
            assertEquals(expected, ex.diagnostic)
        }
    }

    private fun fakeEngine(peerHost: String?): SSLEngine = object : SSLEngine(peerHost, 8443) {
        override fun beginHandshake() {}
        override fun closeInbound() {}
        override fun closeOutbound() {}
        override fun getDelegatedTask(): Runnable? = null
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = arrayOf("TLSv1.2")
        override fun getEnableSessionCreation(): Boolean = false
        override fun getHandshakeStatus(): javax.net.ssl.SSLEngineResult.HandshakeStatus =
            javax.net.ssl.SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
        override fun getNeedClientAuth(): Boolean = false
        override fun getHandshakeSession(): SSLSession? = null
        override fun getSession(): SSLSession = fakeSession(null)
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedProtocols(): Array<String> = arrayOf("TLSv1.2")
        override fun getUseClientMode(): Boolean = true
        override fun getWantClientAuth(): Boolean = false
        override fun isInboundDone(): Boolean = false
        override fun isOutboundDone(): Boolean = false
        override fun setEnabledCipherSuites(suites: Array<out String>?) {}
        override fun setEnabledProtocols(protocols: Array<out String>?) {}
        override fun setEnableSessionCreation(flag: Boolean) {}
        override fun setNeedClientAuth(need: Boolean) {}
        override fun setUseClientMode(mode: Boolean) {}
        override fun setWantClientAuth(want: Boolean) {}
        override fun unwrap(src: java.nio.ByteBuffer?, dsts: Array<out java.nio.ByteBuffer>?, offset: Int, length: Int) =
            throw UnsupportedOperationException()
        override fun wrap(srcs: Array<out java.nio.ByteBuffer>?, offset: Int, length: Int, dst: java.nio.ByteBuffer?) =
            throw UnsupportedOperationException()
    }

    private fun fakeSession(cert: X509Certificate?): SSLSession = object : SSLSession {
        override fun getId(): ByteArray = ByteArray(0)
        override fun getSessionContext(): SSLSessionContext? = null
        override fun getCreationTime(): Long = 0
        override fun getLastAccessedTime(): Long = 0
        override fun invalidate() {}
        override fun isValid(): Boolean = true
        override fun putValue(name: String?, value: Any?) {}
        override fun getValue(name: String?): Any? = null
        override fun removeValue(name: String?) {}
        override fun getValueNames(): Array<String> = emptyArray()
        override fun getPeerCertificates(): Array<Certificate> =
            if (cert != null) arrayOf(cert) else emptyArray()
        override fun getLocalCertificates(): Array<Certificate>? = null
        @Suppress("DEPRECATION")
        override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> = emptyArray()
        override fun getPeerPrincipal(): Principal? = cert?.subjectX500Principal
        override fun getLocalPrincipal(): Principal? = null
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getProtocol(): String = "TLSv1.3"
        override fun getPeerHost(): String? = null
        override fun getPeerPort(): Int = -1
        override fun getPacketBufferSize(): Int = 0
        override fun getApplicationBufferSize(): Int = 0
    }

    /** Pure-JDK DER X.509 v3 self-signed certificate builder for unit tests. */
    private object TestCertFactory {
        val OID_SERVER_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
        val OID_CLIENT_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)
        private val OID_SAN = byteArrayOf(0x55, 0x1D, 0x11)
        private val OID_EKU = byteArrayOf(0x55, 0x1D, 0x25)
        private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
        private val OID_ECDSA_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
        private val UTC_FORMAT = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

        fun generateEcKeyPair(): java.security.KeyPair {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            return kpg.generateKeyPair()
        }

        fun create(
            keyPair: java.security.KeyPair = generateEcKeyPair(),
            subjectCn: String = "test-lan-device",
            dnsNames: List<String>?,
            sanCritical: Boolean = false,
            notBefore: Instant,
            notAfter: Instant,
            ekuOids: List<ByteArray>?,
        ): X509Certificate {
            val version = tlv(0xA0, tlv(0x02, byteArrayOf(0x02)))
            val serial = tlv(0x02, byteArrayOf(0x01, 0x23))
            val sigAlg = seq(oid(OID_ECDSA_SHA256))
            val name = seq(tlv(0x31, seq(oid(OID_CN) + tlv(0x0C, subjectCn.toByteArray(Charsets.UTF_8)))))
            val validity = seq(
                tlv(0x17, UTC_FORMAT.format(notBefore).toByteArray(Charsets.US_ASCII)) +
                    tlv(0x17, UTC_FORMAT.format(notAfter).toByteArray(Charsets.US_ASCII)),
            )
            val spki = keyPair.public.encoded

            val extOut = ByteArrayOutputStream()
            if (dnsNames != null) {
                val sanSeq = ByteArrayOutputStream()
                for (dns in dnsNames) sanSeq.write(tlv(0x82, dns.toByteArray(Charsets.US_ASCII)))
                extOut.write(makeExt(OID_SAN, sanCritical, seq(sanSeq.toByteArray())))
            }
            if (ekuOids != null) {
                val ekuSeq = ByteArrayOutputStream()
                for (item in ekuOids) ekuSeq.write(oid(item))
                extOut.write(makeExt(OID_EKU, false, seq(ekuSeq.toByteArray())))
            }

            val tbsBody = ByteArrayOutputStream().apply {
                write(version)
                write(serial)
                write(sigAlg)
                write(name)
                write(validity)
                write(name)
                write(spki)
                if (extOut.size() > 0) write(tlv(0xA3, seq(extOut.toByteArray())))
            }.toByteArray()
            val tbs = seq(tbsBody)

            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private)
            signer.update(tbs)
            val sigBytes = signer.sign()

            val certDer = seq(tbs + sigAlg + tlv(0x03, byteArrayOf(0x00) + sigBytes))
            val factory = CertificateFactory.getInstance("X.509")
            return factory.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        }

        private fun makeExt(oidBytes: ByteArray, critical: Boolean, value: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(oid(oidBytes))
            if (critical) body.write(tlv(0x01, byteArrayOf(0xFF.toByte())))
            body.write(tlv(0x04, value))
            return seq(body.toByteArray())
        }

        private fun seq(body: ByteArray): ByteArray = tlv(0x30, body)
        private fun oid(bytes: ByteArray): ByteArray = tlv(0x06, bytes)

        private fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            if (len < 128) {
                out.write(len)
            } else {
                val tmp = ArrayList<Byte>()
                var v = len
                while (v > 0) {
                    tmp.add(0, (v and 0xFF).toByte())
                    v = v ushr 8
                }
                out.write(0x80 or tmp.size)
                for (b in tmp) out.write(b.toInt() and 0xFF)
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
