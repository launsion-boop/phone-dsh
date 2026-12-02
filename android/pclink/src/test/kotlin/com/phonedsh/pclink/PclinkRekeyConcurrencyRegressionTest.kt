// SPDX-License-Identifier: MIT
// Regression tests for BUG-AND-304: PclinkClient rekey close/switch must be
// serialized with sendMutex and PclinkE2eSession.seal must never reuse a seq/nonce.
package com.phonedsh.pclink

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PclinkRekeyConcurrencyRegressionTest {

    /**
     * Multi-session in-memory PC endpoint that tracks per-sid keys and sequence
     * numbers independently so live rekey handshakes and old-session close frames
     * can both be decrypted and verified with real ChaCha20-Poly1305 AEAD.
     */
    private class RekeyCapableFakePc(
        private val pcIdentity: PclinkIdentity,
        private val phoneIdentity: PclinkIdentity,
    ) : FakePcServer {
        private class SessionState(
            val sid: String,
            val sidBytes: ByteArray,
            val th2: ByteArray,
            val keys: PclinkCrypto.SessionKeys,
        ) {
            var sendSeq: Long = 0
            var lastRecvSeq: Long? = null
        }

        private val sessions = ConcurrentHashMap<String, SessionState>()
        val closeCodesBySid = ConcurrentHashMap<String, String>()
        val decryptErrors = CopyOnWriteArrayList<Throwable>()

        @Volatile
        var sawOutOfOrderSeq: Boolean = false

        override suspend fun onConnect(link: FakeRelayLink) = Unit

        override suspend fun onFrame(link: FakeRelayLink, frame: PclinkJson) {
            when (frame["type"]?.stringValue) {
                "e2e.handshake" -> handleHandshake(link, frame)
                "e2e" -> handleE2e(frame)
            }
        }

        private suspend fun handleHandshake(link: FakeRelayLink, frame: PclinkJson) {
            val body = frame["body"] ?: return
            val sidText = frame.requiredString("sid")
            when (body["type"]?.stringValue) {
                "session.init" -> {
                    val sidRaw = PclinkBase64Url.decode(sidText, 16)
                    val eph = PclinkBase64Url.decode(body.requiredString("eph"), 32)
                    val phoneNonce = PclinkBase64Url.decode(body.requiredString("nonce"), 32)
                    val initTranscript = PclinkCrypto.sessionInitTranscript(
                        phoneMachineId = phoneIdentity.machineId,
                        pcMachineId = pcIdentity.machineId,
                        sid = sidRaw,
                        ephPhone = eph,
                        noncePhone = phoneNonce,
                    )
                    val th1 = PclinkCrypto.sha256(initTranscript)
                    val ephemeral = PclinkCrypto.generateX25519()
                    val pcNonce = PclinkRandom.bytes(32)
                    val respTranscript = PclinkCrypto.sessionRespTranscript(th1, ephemeral.publicKey, pcNonce)
                    val th2 = PclinkCrypto.sha256(respTranscript)
                    val dh = PclinkCrypto.x25519SharedSecret(ephemeral.privateKey, eph)
                    val keys = PclinkCrypto.sessionKeys(dh, th2)
                    val signature = pcIdentity.sign(respTranscript)
                    val confirm = PclinkCrypto.confirmation(keys.confirmPC, th2)
                    sessions[sidText] = SessionState(sidText, sidRaw, th2, keys)
                    link.deliver(
                        pclinkObject(
                            "v" to PclinkJson.Integer(1),
                            "type" to PclinkJson.Text("e2e.handshake"),
                            "sid" to PclinkJson.Text(sidText),
                            "from" to PclinkJson.Text(pcIdentity.machineId),
                            "to" to PclinkJson.Text(phoneIdentity.machineId),
                            "body" to pclinkObject(
                                "v" to PclinkJson.Integer(1),
                                "type" to PclinkJson.Text("session.resp"),
                                "sid" to PclinkJson.Text(sidText),
                                "eph" to PclinkJson.Text(PclinkBase64Url.encode(ephemeral.publicKey)),
                                "nonce" to PclinkJson.Text(PclinkBase64Url.encode(pcNonce)),
                                "sig" to PclinkJson.Text(PclinkBase64Url.encode(signature)),
                                "confirm" to PclinkJson.Text(PclinkBase64Url.encode(confirm)),
                            ),
                        ),
                    )
                }
                "session.confirm" -> {
                    val state = sessions[sidText] ?: return
                    val signature = PclinkBase64Url.decode(body.requiredString("sig"), 64)
                    val confirm = PclinkBase64Url.decode(body.requiredString("confirm"), 32)
                    val transcript = PclinkCrypto.sessionConfirmTranscript(
                        th2 = state.th2,
                        phoneMachineId = phoneIdentity.machineId,
                        pcMachineId = pcIdentity.machineId,
                        sid = state.sidBytes,
                    )
                    val th3 = PclinkCrypto.sha256(transcript)
                    if (!PclinkCrypto.ed25519Verify(phoneIdentity.publicKey, transcript, signature)) return
                    if (!PclinkCrypto.constantTimeEquals(confirm, PclinkCrypto.confirmation(state.keys.confirmPhone, th3))) {
                        return
                    }
                    val hello = PclinkPeerHello.make(
                        role = "pc",
                        caps = listOf("workspace/1", PclinkCrypto.SUITE),
                        dshVersion = "0.2.2-rc.1",
                        dshCommit = "66491b05",
                        appName = "dsh-pclink",
                        appVersion = "0.1.0",
                        name = "My PC",
                    )
                    val seq = synchronized(state) {
                        val allocated = state.sendSeq
                        state.sendSeq += 1
                        allocated
                    }
                    val plaintext = PclinkJsonEncoder.encode(hello.json)
                    val aad = PclinkCrypto.aad(state.sid, seq, pcIdentity.machineId, phoneIdentity.machineId)
                    val sealed = PclinkCrypto.aeadSeal(
                        plaintext,
                        state.keys.pcToPhone,
                        PclinkCrypto.aeadNonce(seq),
                        aad,
                    )
                    link.deliver(
                        pclinkObject(
                            "v" to PclinkJson.Integer(1),
                            "type" to PclinkJson.Text("e2e"),
                            "sid" to PclinkJson.Text(state.sid),
                            "seq" to PclinkJson.Integer(seq),
                            "from" to PclinkJson.Text(pcIdentity.machineId),
                            "to" to PclinkJson.Text(phoneIdentity.machineId),
                            "body" to PclinkJson.Text(PclinkBase64Url.encode(sealed)),
                        ),
                    )
                }
            }
        }

        private fun handleE2e(frame: PclinkJson) {
            val sidText = frame["sid"]?.stringValue ?: return
            val state = sessions[sidText] ?: return
            val seq = frame["seq"]?.longValue ?: return
            try {
                synchronized(state) {
                    val expected = (state.lastRecvSeq ?: -1L) + 1L
                    if (seq != expected) sawOutOfOrderSeq = true
                    state.lastRecvSeq = seq
                }
                val body = PclinkBase64Url.decode(frame.requiredString("body"))
                val aad = PclinkCrypto.aad(sidText, seq, phoneIdentity.machineId, pcIdentity.machineId)
                val plaintext = PclinkCrypto.aeadOpen(
                    body,
                    state.keys.phoneToPC,
                    PclinkCrypto.aeadNonce(seq),
                    aad,
                )
                val inner = PclinkJsonParser.parseObject(plaintext)
                if (inner["type"]?.stringValue == "session.close") {
                    inner["code"]?.stringValue?.let { code -> closeCodesBySid[sidText] = code }
                }
            } catch (error: Throwable) {
                decryptErrors.add(error)
            }
        }
    }

    @Test
    fun concurrentSealCallsProduceStrictlyUniqueContiguousSequenceNumbers() {
        val session = c4EstablishedGoldenSession()
        val threads = 8
        val perThread = 25
        val total = threads * perThread
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val sealedSeqs = CopyOnWriteArrayList<Long>()
        try {
            val futures = (0 until threads).map { worker ->
                pool.submit {
                    start.await()
                    for (index in 0 until perThread) {
                        val frame = session.seal(
                            pclinkObject(
                                "type" to PclinkJson.Text("rpc.call"),
                                "id" to PclinkJson.Text("w$worker-$index"),
                            ),
                        )
                        sealedSeqs.add(frame["seq"]!!.longValue!!)
                    }
                }
            }
            start.countDown()
            for (future in futures) future.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertEquals(total, sealedSeqs.size)
        assertEquals("every sealed frame must use a unique AEAD nonce/seq", total, sealedSeqs.toSet().size)
        assertEquals((0L until total.toLong()).toList(), sealedSeqs.sorted())
    }

    @Test
    fun concurrentSendInnerAcrossRekeyNeverDuplicatesSeqOrFailsWithSessionExpired() = runBlocking {
        val phone = PclinkIdentity.generate()
        val pc = PclinkIdentity.generate()
        val server = RekeyCapableFakePc(pcIdentity = pc, phoneIdentity = phone)
        val relayFactory = FakeRelayFactory(server)
        val client = PclinkClient(
            identityStore = C4IdentityStore(phone.seed),
            pairingStore = C4PairingStore(c4RecordFor(pc)),
            relayLinkFactory = relayFactory,
            configuration = PclinkClientConfiguration(
                handshakeStepTimeout = Duration.ofSeconds(3),
                sessionThresholds = PclinkSessionThresholds(
                    softFrames = 6,
                    hardFrames = 500,
                    softBytes = 1024L * 1024L,
                    hardBytes = 16L * 1024L * 1024L,
                ),
            ),
        )
        try {
            withTimeout(10_000) { client.connectAndWait() }
            val initialSession = client.activeSession()!!
            val initialSid = initialSession.sid

            val senders = (0 until 6).map { worker ->
                async(Dispatchers.Default) {
                    for (index in 0 until 6) {
                        client.sendInner(
                            pclinkObject(
                                "type" to PclinkJson.Text("rpc.stream.cancel"),
                                "streamId" to PclinkJson.Text("st-$worker-$index"),
                            ),
                        )
                    }
                }
            }
            senders.awaitAll()

            c4Await(timeoutMillis = 5_000) {
                val active = client.activeSession()
                active != null && active.sid != initialSid && server.closeCodesBySid[initialSid] == "rekey"
            }

            assertEquals(PclinkSessionPhase.CLOSED, initialSession.phase)
            val newSession = client.activeSession()!!
            assertNotEquals(initialSid, newSession.sid)
            assertEquals(PclinkSessionPhase.ESTABLISHED, newSession.phase)
            assertEquals("rekey", server.closeCodesBySid[initialSid])
            assertTrue("client stays online after rekey", client.status().state.isOnline)
            assertTrue("every frame must decrypt cleanly: ${server.decryptErrors}", server.decryptErrors.isEmpty())
            assertFalse("PC must never observe out-of-order or duplicate seq", server.sawOutOfOrderSeq)

            val link = relayFactory.connected.single()
            val e2eBySid = link.sent
                .filter { it["type"]?.stringValue == "e2e" }
                .groupBy { it.requiredString("sid") }

            assertTrue("rekey must have produced at least two session sids", e2eBySid.size >= 2)
            for ((sid, frames) in e2eBySid) {
                val seqs = frames.map { it["seq"]!!.longValue!! }
                assertEquals(
                    "duplicate seq (nonce reuse) on sid $sid: $seqs",
                    seqs.size,
                    seqs.toSet().size,
                )
                assertEquals(
                    "non-contiguous or out-of-order seq on sid $sid: $seqs",
                    (0L until seqs.size.toLong()).toList(),
                    seqs,
                )
            }
        } finally {
            client.stop()
        }
    }

    @Test
    fun finishRekeyWithStaleLinkClosesReplacementWithoutClobberingLiveSession() = runBlocking {
        val phone = PclinkIdentity.generate()
        val pc = PclinkIdentity.generate()
        val server = RekeyCapableFakePc(pcIdentity = pc, phoneIdentity = phone)
        val relayFactory = FakeRelayFactory(server)
        val record = c4RecordFor(pc)
        val client = PclinkClient(
            identityStore = C4IdentityStore(phone.seed),
            pairingStore = C4PairingStore(record),
            relayLinkFactory = relayFactory,
        )
        try {
            withTimeout(10_000) { client.connectAndWait() }
            val liveSession = client.activeSession()!!
            val liveSid = liveSession.sid

            val staleLink = FakeRelayLink(server = server)
            val staleReplacement = PclinkE2eSession(phone, record)
            val staleHello = PclinkPeerHello.make(
                role = "pc",
                caps = listOf("workspace/1", PclinkCrypto.SUITE),
                dshVersion = "0.2.2-rc.1",
                dshCommit = "66491b05",
                appName = "dsh-pclink",
                appVersion = "0.1.0",
                name = "My PC",
            )
            val staleHandshake = PclinkHandshake(staleReplacement, staleHello) {}

            val installed = client.finishRekey(
                expectedOld = null,
                rekey = staleHandshake,
                replacement = staleReplacement,
                hello = staleHello,
                targetLink = staleLink,
            )

            assertFalse("finishRekey must return false when targetLink !== active link", installed)
            assertEquals("stale replacement must be closed", PclinkSessionPhase.CLOSED, staleReplacement.phase)
            assertEquals("live session must remain active", liveSid, client.activeSession()?.sid)
            assertEquals("live session must NOT be closed", PclinkSessionPhase.ESTABLISHED, liveSession.phase)

            // Prove the live session still seals and transmits cleanly.
            client.sendInner(
                pclinkObject(
                    "type" to PclinkJson.Text("rpc.stream.cancel"),
                    "streamId" to PclinkJson.Text("after-stale-rekey"),
                ),
            )
            assertTrue("every frame must decrypt cleanly: ${server.decryptErrors}", server.decryptErrors.isEmpty())
        } finally {
            client.stop()
        }
    }

    @Test
    fun completeRekeyAbortsOnConcurrentDisconnectReconnectAndNullOriginLink() = runBlocking {
        val phone = PclinkIdentity.generate()
        val pc = PclinkIdentity.generate()
        val server = RekeyCapableFakePc(pcIdentity = pc, phoneIdentity = phone)
        val relayFactory = FakeRelayFactory(server)
        val record = c4RecordFor(pc)
        val client = PclinkClient(
            identityStore = C4IdentityStore(phone.seed),
            pairingStore = C4PairingStore(record),
            relayLinkFactory = relayFactory,
            configuration = PclinkClientConfiguration(
                handshakeStepTimeout = Duration.ofSeconds(3),
            ),
        )
        try {
            withTimeout(10_000) { client.connectAndWait() }
            val firstLink = relayFactory.connected.single()
            val firstSession = client.activeSession()!!
            val firstSid = firstSession.sid

            val staleRekeySession = PclinkE2eSession(phone, record)
            val staleHello = PclinkPeerHello.make(
                role = "pc",
                caps = listOf("workspace/1", PclinkCrypto.SUITE),
                dshVersion = "0.2.2-rc.1",
                dshCommit = "66491b05",
                appName = "dsh-pclink",
                appVersion = "0.1.0",
                name = "My PC",
            )
            val staleHandshake = PclinkHandshake(staleRekeySession, staleHello) {}

            // 1. Null originLink must never fall back to the live `this.link`.
            val nullLinkResult = client.completeRekey(
                rekey = staleHandshake,
                hello = staleHello,
                originLink = null,
                expectedOld = firstSession,
            )
            assertFalse("null originLink must abort completeRekey without fallback", nullLinkResult)
            assertEquals(PclinkSessionPhase.CLOSED, staleRekeySession.phase)
            assertEquals(firstSid, client.activeSession()?.sid)

            // 2. Simulate concurrent disconnect + reconnect while an earlier rekey from `firstLink`
            //    reaches `completeRekey(...)` after `this.link` has moved to `secondLink`.
            val inFlightRekeySession = PclinkE2eSession(phone, record)
            val inFlightHandshake = PclinkHandshake(inFlightRekeySession, staleHello) {}

            firstLink.close(1006, "dropped")
            client.disconnect()
            withTimeout(10_000) { client.connectAndWait() }
            val reconnectedSession = client.activeSession()!!
            val reconnectedSid = reconnectedSession.sid
            val secondLink = relayFactory.connected.last()
            assertTrue("reconnect must have installed a fresh link", secondLink !== firstLink)

            val afterReconnectResult = client.completeRekey(
                rekey = inFlightHandshake,
                hello = staleHello,
                originLink = firstLink,
                expectedOld = firstSession,
            )
            assertFalse("stale rekey from dropped link must abort after reconnect", afterReconnectResult)
            assertEquals(PclinkSessionPhase.CLOSED, inFlightRekeySession.phase)
            assertEquals("reconnected session must survive untouched", reconnectedSid, client.activeSession()?.sid)
            assertEquals(PclinkSessionPhase.ESTABLISHED, reconnectedSession.phase)

            // 3. Even if originLink matches `secondLink`, an unregistered/closed rekey handshake
            //    must never overwrite the live session.
            val unregisteredSession = PclinkE2eSession(phone, record)
            val unregisteredHandshake = PclinkHandshake(unregisteredSession, staleHello) {}
            val unregisteredResult = client.completeRekey(
                rekey = unregisteredHandshake,
                hello = staleHello,
                originLink = secondLink,
                expectedOld = reconnectedSession,
            )
            assertFalse("unregistered rekeyHandshake must not swap session", unregisteredResult)
            assertEquals(PclinkSessionPhase.CLOSED, unregisteredSession.phase)
            assertEquals(reconnectedSid, client.activeSession()?.sid)
        } finally {
            client.stop()
        }
    }
}
