// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.domain.connector.ble.BleLinkCodec
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GAP-20 security & protocol tests for [AndroidBleLinkAdapter]:
 * - Single in-flight write queue (CCCD TX -> CCCD Audio -> HELLO -> exchanges)
 * - Generation bump + disconnect/close BEFORE notifying waiters on timeout/error/service-changed
 * - Late `onCharacteristicWrite`/`onDescriptorWrite`/`onCharacteristicChanged` strictly ignored
 * - MTU 247 success and fallback to MTU 23 (`writeLimit = 20`)
 * - Strict single Link service & single RX/TX/Audio characteristic property checks
 * - GAP-16: HELLO sent over wire never sets bit 11 (`PDSH_TASKS`)
 */
class AndroidBleLinkAdapterTest {
    private class ManualScheduler : BleLinkScheduler {
        data class Scheduled(val delayMillis: Long, val action: () -> Unit, var cancelled: Boolean = false)

        val entries = ArrayList<Scheduled>()

        override fun schedule(delayMillis: Long, action: () -> Unit): BleLinkTimerHandle {
            val item = Scheduled(delayMillis, action)
            entries.add(item)
            return BleLinkTimerHandle { item.cancelled = true }
        }

        fun fireLatestActive(delayMillis: Long? = null) {
            val item = entries.last { !it.cancelled && (delayMillis == null || it.delayMillis == delayMillis) }
            item.action()
        }
    }

    private inner class FakeGattSession(
        var serviceList: List<BleLinkGattServiceInfo> = validLinkServices(),
        var requestMtuSucceeds: Boolean = true,
        var writeCharSucceeds: Boolean = true,
        var setNotifySucceeds: Boolean = true,
    ) : BleLinkGattSession {
        var mtuRequested: Int? = null
        var discoverCalled = 0
        val notifyEnabled = ArrayList<UUID>()
        val descriptorWrites = ArrayList<Pair<UUID, UUID>>()
        val charWrites = ArrayList<Pair<UUID, ByteArray>>()
        var disconnectedCount = 0
        var closedCount = 0
        val eventsLog = ArrayList<String>()

        override fun requestMtu(mtu: Int): Boolean {
            mtuRequested = mtu
            eventsLog.add("requestMtu($mtu)")
            return requestMtuSucceeds
        }

        override fun discoverServices(): Boolean {
            discoverCalled++
            eventsLog.add("discoverServices")
            return true
        }

        override fun services(): List<BleLinkGattServiceInfo> = serviceList

        override fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean {
            notifyEnabled.add(characteristicUuid)
            eventsLog.add("setNotify($characteristicUuid)")
            return setNotifySucceeds
        }

        override fun writeDescriptor(characteristicUuid: UUID, descriptorUuid: UUID, value: ByteArray): Boolean {
            descriptorWrites.add(characteristicUuid to descriptorUuid)
            eventsLog.add("writeDescriptor($characteristicUuid)")
            return true
        }

        override fun writeCharacteristicWithResponse(characteristicUuid: UUID, value: ByteArray): Boolean {
            charWrites.add(characteristicUuid to value.copyOf())
            eventsLog.add("writeChar($characteristicUuid)")
            return writeCharSucceeds
        }

        override fun disconnect() {
            disconnectedCount++
            eventsLog.add("disconnect")
        }

        override fun close() {
            closedCount++
            eventsLog.add("close")
        }
    }

    private fun validLinkServices(): List<BleLinkGattServiceInfo> = listOf(
        BleLinkGattServiceInfo(
            uuid = BleLinkGattSpec.SERVICE_UUID,
            characteristics = listOf(
                BleLinkGattCharInfo(BleLinkGattSpec.RX_UUID, BleLinkGattSpec.PROPERTY_WRITE, hasCccd = false),
                BleLinkGattCharInfo(BleLinkGattSpec.TX_UUID, BleLinkGattSpec.PROPERTY_NOTIFY, hasCccd = true),
                BleLinkGattCharInfo(BleLinkGattSpec.AUDIO_UP_UUID, BleLinkGattSpec.PROPERTY_NOTIFY, hasCccd = true),
            ),
        ),
    )

    private fun helloAckBody(tools: Boolean = true, bootId: Long = 42L): ByteArray =
        ByteArray(if (tools) 33 else 25).apply {
            this[1] = 2
            this[2] = 1
            this[19] = (bootId and 0xFF).toByte()
            this[24] = 2 // max_envelope = 512
            if (tools) {
                this[5] = 0x10 // bit 20
                "PDSH".toByteArray(Charsets.US_ASCII).copyInto(this, 25)
                this[29] = 1 // ext version = 1
                this[32] = 0x10 // max_rpc = 4096
            }
        }

    private fun completeHandshake(
        session: FakeGattSession,
        cb: BleLinkGattCallback,
        mtu: Int = 247,
        mtuStatus: Int = BleLinkGattSpec.GATT_SUCCESS,
    ) {
        cb.onConnectionStateChange(session, BleLinkGattSpec.GATT_SUCCESS, BleLinkGattSpec.STATE_CONNECTED)
        if (session.requestMtuSucceeds) {
            cb.onMtuChanged(session, mtu, mtuStatus)
        }
        cb.onServicesDiscovered(session, BleLinkGattSpec.GATT_SUCCESS)
        // Strict CCCD order: TX first, then Audio.
        assertEquals(listOf(BleLinkGattSpec.TX_UUID to BleLinkGattSpec.CCCD_UUID), session.descriptorWrites)
        cb.onDescriptorWrite(session, BleLinkGattSpec.TX_UUID, BleLinkGattSpec.CCCD_UUID, BleLinkGattSpec.GATT_SUCCESS)
        assertEquals(
            listOf(
                BleLinkGattSpec.TX_UUID to BleLinkGattSpec.CCCD_UUID,
                BleLinkGattSpec.AUDIO_UP_UUID to BleLinkGattSpec.CCCD_UUID,
            ),
            session.descriptorWrites,
        )
        cb.onDescriptorWrite(session, BleLinkGattSpec.AUDIO_UP_UUID, BleLinkGattSpec.CCCD_UUID, BleLinkGattSpec.GATT_SUCCESS)
        // HELLO written over RX; verify bit 10 set and bit 11 == 0 (GAP-16).
        assertEquals(1, session.charWrites.size)
        val helloFrame = BleLinkCodec.Reassembler().push(session.charWrites.single().second)!!
        assertEquals(0x01, helloFrame.opcode)
        assertArrayEquals(BleLinkCodec.hello(), helloFrame.body)
        val caps = (helloFrame.body[2].toInt() and 0xFF) or ((helloFrame.body[3].toInt() and 0xFF) shl 8)
        assertTrue((caps and (1 shl 10)) != 0)
        assertEquals(0, caps and (1 shl 11))

        cb.onCharacteristicWrite(session, BleLinkGattSpec.RX_UUID, BleLinkGattSpec.GATT_SUCCESS)
        val writeLimit = if (mtuStatus == BleLinkGattSpec.GATT_SUCCESS && mtu >= 23) (mtu - 3).coerceIn(20, 244) else 20
        val ackSegments = BleLinkCodec.Frame(0x81, 1, helloAckBody(true)).segments(writeLimit)
        for (seg in ackSegments) {
            cb.onCharacteristicChanged(session, BleLinkGattSpec.TX_UUID, seg)
        }
    }

    @Test
    fun handshakeTimeoutBumpsGenerationClosesOldGattAndIgnoresLateCallbacks() = runBlocking {
        val scheduler = ManualScheduler()
        val sessions = ArrayList<FakeGattSession>()
        val callbacks = ArrayList<BleLinkGattCallback>()
        val adapter = AndroidBleLinkAdapter(
            gattOps = { cb ->
                callbacks.add(cb)
                FakeGattSession().also { sessions.add(it) }
            },
            scheduler = scheduler,
        )

        // Connection #1
        val connect1 = async { adapter.connect() }
        yield()
        val s1 = sessions[0]
        val cb1 = callbacks[0]
        completeHandshake(s1, cb1, mtu = 247)
        val peer1 = connect1.await()
        assertTrue(peer1.supportsTools)
        val gen1 = adapter.generation

        // Start an exchange on gen1 and let its 3s monotonic exchange timer expire.
        val ex1 = async { runCatching { adapter.exchange(0x02, byteArrayOf()) } }
        yield()
        assertEquals(2, s1.charWrites.size)
        scheduler.fireLatestActive(AndroidBleLinkAdapter.DEFAULT_EXCHANGE_TIMEOUT_MS)

        // Generation MUST have incremented and old GATT MUST be disconnected + closed immediately.
        assertNotEquals(gen1, adapter.generation)
        assertTrue(adapter.generation > gen1)
        assertEquals(1, s1.disconnectedCount)
        assertEquals(1, s1.closedCount)
        assertFalse(adapter.isConnected)
        assertTrue(ex1.await().isFailure)

        // Reconnect as connection #2
        val connect2 = async { adapter.connect() }
        yield()
        val s2 = sessions[1]
        val cb2 = callbacks[1]
        val gen2 = adapter.generation
        assertTrue(gen2 > gen1)

        // Inject late callbacks from stale connection #1 (writeComplete, descriptorWrite, notify, serviceChanged):
        // NONE of them may advance or kill connection #2!
        cb1.onCharacteristicWrite(s1, BleLinkGattSpec.RX_UUID, BleLinkGattSpec.GATT_SUCCESS)
        cb1.onDescriptorWrite(s1, BleLinkGattSpec.TX_UUID, BleLinkGattSpec.CCCD_UUID, BleLinkGattSpec.GATT_SUCCESS)
        cb1.onCharacteristicChanged(s1, BleLinkGattSpec.TX_UUID, BleLinkCodec.Frame(0x82, 2, byteArrayOf(9)).segments(244).single())
        cb1.onServiceChanged(s1)
        assertEquals(gen2, adapter.generation)
        assertEquals(0, s2.disconnectedCount)

        // Complete handshake #2 and run a real exchange cleanly.
        completeHandshake(s2, cb2, mtu = 247)
        connect2.await()
        val ex2 = async { adapter.exchange(0x02, byteArrayOf(5)) }
        yield()
        // Stale write error from s1 during active exchange on s2 is STILL ignored!
        cb1.onCharacteristicWrite(s1, BleLinkGattSpec.RX_UUID, 133)
        assertTrue(adapter.isConnected)

        cb2.onCharacteristicWrite(s2, BleLinkGattSpec.RX_UUID, BleLinkGattSpec.GATT_SUCCESS)
        cb2.onCharacteristicChanged(s2, BleLinkGattSpec.TX_UUID, BleLinkCodec.Frame(0x82, 2, byteArrayOf(7)).segments(244).single())
        assertArrayEquals(byteArrayOf(7), ex2.await())
    }

    @Test
    fun mtuFailureDegradesTo23AndFragmentsWritesSerially() = runBlocking {
        val scheduler = ManualScheduler()
        lateinit var s: FakeGattSession
        lateinit var cb: BleLinkGattCallback
        val adapter = AndroidBleLinkAdapter(
            gattOps = { callback ->
                cb = callback
                FakeGattSession().also { s = it }
            },
            scheduler = scheduler,
        )

        val connectJob = async { adapter.connect() }
        yield()
        // MTU request returns error -> degrades to MTU=23 (writeLimit=20).
        completeHandshake(s, cb, mtu = 512, mtuStatus = 133)
        connectJob.await()

        val payload = ByteArray(50) { it.toByte() }
        val ex = async { adapter.exchange(0x54, payload) }
        yield()

        // Must send segments strictly one at a time, each <= 20 bytes, waiting for onCharacteristicWrite.
        var sentCount = 1 // first write was HELLO
        val reassembler = BleLinkCodec.Reassembler()
        var decoded: BleLinkCodec.Frame? = null
        while (decoded == null) {
            assertEquals(sentCount + 1, s.charWrites.size)
            val seg = s.charWrites.last().second
            assertTrue("segment must fit MTU=23 budget (<=20B)", seg.size <= 20)
            decoded = reassembler.push(seg)
            sentCount++
            cb.onCharacteristicWrite(s, BleLinkGattSpec.RX_UUID, BleLinkGattSpec.GATT_SUCCESS)
        }
        assertArrayEquals(payload, decoded.body)
        cb.onCharacteristicChanged(s, BleLinkGattSpec.TX_UUID, BleLinkCodec.Frame(0xD4, 2, byteArrayOf(0, 50, 0)).segments(20).single())
        assertArrayEquals(byteArrayOf(0, 50, 0), ex.await())
    }

    @Test
    fun serviceValidationAndServiceChangedFailClosed() = runBlocking {
        val duplicateServices = listOf(validLinkServices().first(), validLinkServices().first())
        assertTrue(AndroidBleLinkAdapter.validateLinkServices(emptyList()) != null)
        assertTrue(AndroidBleLinkAdapter.validateLinkServices(duplicateServices) != null)
        val wrongProps = listOf(
            BleLinkGattServiceInfo(
                BleLinkGattSpec.SERVICE_UUID,
                listOf(
                    BleLinkGattCharInfo(BleLinkGattSpec.RX_UUID, BleLinkGattSpec.PROPERTY_NOTIFY, false),
                    BleLinkGattCharInfo(BleLinkGattSpec.TX_UUID, BleLinkGattSpec.PROPERTY_NOTIFY, true),
                    BleLinkGattCharInfo(BleLinkGattSpec.AUDIO_UP_UUID, BleLinkGattSpec.PROPERTY_NOTIFY, true),
                ),
            ),
        )
        assertTrue(AndroidBleLinkAdapter.validateLinkServices(wrongProps) != null)

        val scheduler = ManualScheduler()
        lateinit var s: FakeGattSession
        lateinit var cb: BleLinkGattCallback
        val adapter = AndroidBleLinkAdapter(
            gattOps = { callback -> cb = callback; FakeGattSession().also { s = it } },
            scheduler = scheduler,
        )
        val connectJob = async { adapter.connect() }
        yield()
        completeHandshake(s, cb)
        connectJob.await()
        val genBefore = adapter.generation

        cb.onServiceChanged(s)
        assertTrue(adapter.generation > genBefore)
        assertFalse(adapter.isConnected)
        assertEquals(1, s.disconnectedCount)
        assertEquals(1, s.closedCount)
    }
}
