// SPDX-License-Identifier: MIT
package com.phonedsh.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvMotionProtocolTest {
    @Test
    fun packBinaryFrameMatchesSpecLayoutAndEndianness() {
        val uuid = UUID.fromString("550E8400-E29B-41D4-A716-446655440000")
        val sample = TvMotionProtocol.Sample(
            axG = 0.0,
            ayG = 1.0,
            azG = -0.5,
            gxDps = 100.0,
            gyDps = -250.0,
            gzDps = 2000.0, // saturates at +32767
            timestampMs = 0x01020304L,
            flags = 0,
        )

        val frame = TvMotionProtocol.packBinaryFrame(
            seq = 0x1234,
            sample = sample,
            buttonsMask = 0x01,
            deviceUuid = uuid,
        )

        assertEquals(40, frame.size)
        assertEquals(0x02.toByte(), frame[0])
        assertEquals(0x21.toByte(), frame[1])

        val le = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x1234.toShort(), le.getShort(2))
        assertEquals(0x01020304, le.getInt(4))
        assertEquals(0.toShort(), le.getShort(8))
        assertEquals(8192.toShort(), le.getShort(10))
        assertEquals((-4096).toShort(), le.getShort(12))
        assertEquals(1638.toShort(), le.getShort(14))
        assertEquals((-4096).toShort(), le.getShort(16))
        assertEquals(Short.MAX_VALUE, le.getShort(18))
        assertEquals(0x00.toByte(), frame[20])
        assertEquals(0x01.toByte(), frame[21])
        assertEquals(0.toShort(), le.getShort(22))

        val expectedUuid = byteArrayOf(
            0x55, 0x0E, 0x84.toByte(), 0x00, 0xE2.toByte(), 0x9B.toByte(), 0x41, 0xD4.toByte(),
            0xA7.toByte(), 0x16, 0x44, 0x66, 0x55, 0x44, 0x00, 0x00,
        )
        assertArrayEquals(expectedUuid, frame.copyOfRange(24, 40))
    }

    @Test
    fun androidSensorConversionPreservesSignAndConvertsUnits() {
        val sample = TvMotionProtocol.Sample.fromAndroidSensors(
            accelXMs2 = 0f,
            accelYMs2 = 9.80665f,
            accelZMs2 = -4.903325f,
            gyroXRadS = 0f,
            gyroYRadS = 0f,
            gyroZRadS = PI.toFloat(),
            monotonicTimestampMs = 12345L,
        )
        assertEquals(0.0, sample.axG, 1e-4)
        assertEquals(1.0, sample.ayG, 1e-4)
        assertEquals(-0.5, sample.azG, 1e-4)
        assertEquals(180.0, sample.gzDps, 1e-3)
        assertEquals(12345L, sample.timestampMs)
    }

    @Test
    fun decodeServerMessagesParsesWelcomeRoleAndPong() {
        val welcome = TvMotionProtocol.decodeServerMessage(
            """{"type":"welcome","protocol":1,"deviceId":"550e8400-e29b-41d4-a716-446655440000","assignedRole":"rightHand","sampleRateHz":100,"udpPort":47894}""",
        )
        assertEquals(
            TvMotionProtocol.ServerMessage.Welcome(
                deviceId = "550E8400-E29B-41D4-A716-446655440000",
                assignedRole = TvMotionProtocol.AssignedRole.RIGHT_HAND,
                sampleRateHz = 100,
                udpPort = 47894,
            ),
            welcome,
        )

        val role = TvMotionProtocol.decodeServerMessage(
            """{"type":"role","role":null,"label":"TV Ready"}""",
        )
        assertEquals(TvMotionProtocol.ServerMessage.Role(null, "TV Ready"), role)

        val pong = TvMotionProtocol.decodeServerMessage(
            """{"type":"pong","clientTime":999,"serverTime":1733300000123}""",
        )
        assertEquals(TvMotionProtocol.ServerMessage.Pong(999L, 1733300000123L), pong)
        assertNull(TvMotionProtocol.decodeServerMessage("""{"type":"unknown"}"""))
    }

    @Test
    fun packDsuDataPacketMatchesReferenceGoldenVector() {
        val pad = TvMotionProtocol.DsuGamepadState(slot = 1)
            .withButton(TvMotionProtocol.DsuButton.DPAD_UP, true)
            .withButton(TvMotionProtocol.DsuButton.OPTIONS, true)
            .withButton(TvMotionProtocol.DsuButton.A, true)
            .withButton(TvMotionProtocol.DsuButton.R2, true)
            .withButton(TvMotionProtocol.DsuButton.HOME, true)

        val sample = TvMotionProtocol.Sample(
            axG = 0.25,
            ayG = -0.5,
            azG = 1.0,
            gxDps = 12.5,
            gyDps = -45.0,
            gzDps = 180.0,
            timestampMs = 0L,
        )
        val packet = TvMotionProtocol.packDsuDataPacket(
            serverId = 0x1234_5678,
            packetNumber = 42L,
            mac6Bytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0x01),
            gamepad = pad,
            sample = sample,
            timestampUs = 9_876_543_210L,
        )
        assertEquals(TvMotionProtocol.DSU_PACKET_LENGTH, packet.size)
        val hex = packet.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(
            "44535553e9035400ab831c19785634120200100001020202aabbccddee0105012a00000018220100808080800000000000000000000000ff000000000000000000000000ea16b04c020000000000803e000000bf0000803f00004841000034c200003443",
            hex,
        )
    }
}
