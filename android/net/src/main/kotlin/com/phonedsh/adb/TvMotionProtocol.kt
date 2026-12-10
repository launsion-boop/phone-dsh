// SPDX-License-Identifier: MIT
package com.phonedsh.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * GameOnTV External Phone IMU Protocol v1 (`0x02 / 0x21`).
 *
 * Implements the exact 40-byte Format A binary wire frame (little-endian fields + 16-byte
 * big-endian RFC 4122 UUID), WebSocket control JSON messages (`hello`, `button`, `ping`,
 * `welcome`, `role`, `pong`), and Android SensorManager SI unit conversions.
 */
public object TvMotionProtocol {
    public const val PROTOCOL_VERSION: Int = 1
    public const val DEFAULT_WS_PORT: Int = 47893
    public const val DEFAULT_UDP_PORT: Int = 47894
    public const val DEFAULT_SAMPLE_RATE_HZ: Int = 100
    public const val BINARY_MAGIC: Byte = 0x02
    public const val BINARY_TYPE_IMU: Byte = 0x21
    public const val BINARY_FRAME_LENGTH: Int = 40
    public const val ACCEL_SCALE_LSB_PER_G: Double = 8192.0
    public const val GYRO_SCALE_LSB_PER_DPS: Double = 16.384
    public const val G_TO_MS2: Double = 9.80665
    public const val RAD_TO_DEG: Double = 180.0 / PI
    public const val SWING_JOIN_THRESHOLD_DPS: Double = 220.0

    public const val FLAG_STICKS3_BOARD_AXES: Int = 0x01
    public const val FLAG_GRAVITY_ONLY: Int = 0x02

    // Cemuhook DSU v1001 constants (PLAYONTV_PROTOCOL.md §3, UDP 26760)
    public const val DSU_DEFAULT_PORT: Int = 26760
    public const val DSU_VERSION: Int = 1001
    public const val DSU_MSG_DATA: Int = 0x0010_0002
    public const val DSU_PACKET_LENGTH: Int = 100
    public const val DSU_LENGTH_FIELD: Int = 84

    public enum class DsuButton {
        DPAD_LEFT, DPAD_DOWN, DPAD_RIGHT, DPAD_UP,
        OPTIONS, R3, L3, SHARE,
        Y, B, A, X, R1, L1, R2, L2,
        HOME,
    }

    public data class DsuGamepadState(
        public val slot: Int = 0,
        public val buttons1: Int = 0,
        public val buttons2: Int = 0,
        public val homeButton: Int = 0,
        public val touchButton: Int = 0,
        public val leftStickX: Int = 128,
        public val leftStickY: Int = 128,
        public val rightStickX: Int = 128,
        public val rightStickY: Int = 128,
        public val l2Analog: Int = 0,
        public val r2Analog: Int = 0,
        public val battery: Int = 0x05,
        public val connected: Boolean = true,
    ) {
        public fun isPressed(button: DsuButton): Boolean = when (button) {
            DsuButton.DPAD_LEFT -> (buttons1 and 0x80) != 0
            DsuButton.DPAD_DOWN -> (buttons1 and 0x40) != 0
            DsuButton.DPAD_RIGHT -> (buttons1 and 0x20) != 0
            DsuButton.DPAD_UP -> (buttons1 and 0x10) != 0
            DsuButton.OPTIONS -> (buttons1 and 0x08) != 0
            DsuButton.R3 -> (buttons1 and 0x04) != 0
            DsuButton.L3 -> (buttons1 and 0x02) != 0
            DsuButton.SHARE -> (buttons1 and 0x01) != 0
            DsuButton.Y -> (buttons2 and 0x80) != 0
            DsuButton.B -> (buttons2 and 0x40) != 0
            DsuButton.A -> (buttons2 and 0x20) != 0
            DsuButton.X -> (buttons2 and 0x10) != 0
            DsuButton.R1 -> (buttons2 and 0x08) != 0
            DsuButton.L1 -> (buttons2 and 0x04) != 0
            DsuButton.R2 -> (buttons2 and 0x02) != 0 || r2Analog > 127
            DsuButton.L2 -> (buttons2 and 0x01) != 0 || l2Analog > 127
            DsuButton.HOME -> homeButton != 0
        }

        public fun withButton(button: DsuButton, pressed: Boolean): DsuGamepadState {
            fun setBit(value: Int, bit: Int): Int = if (pressed) (value or bit) else (value and bit.inv())
            return when (button) {
                DsuButton.DPAD_LEFT -> copy(buttons1 = setBit(buttons1, 0x80))
                DsuButton.DPAD_DOWN -> copy(buttons1 = setBit(buttons1, 0x40))
                DsuButton.DPAD_RIGHT -> copy(buttons1 = setBit(buttons1, 0x20))
                DsuButton.DPAD_UP -> copy(buttons1 = setBit(buttons1, 0x10))
                DsuButton.OPTIONS -> copy(buttons1 = setBit(buttons1, 0x08))
                DsuButton.R3 -> copy(buttons1 = setBit(buttons1, 0x04))
                DsuButton.L3 -> copy(buttons1 = setBit(buttons1, 0x02))
                DsuButton.SHARE -> copy(buttons1 = setBit(buttons1, 0x01))
                DsuButton.Y -> copy(buttons2 = setBit(buttons2, 0x80))
                DsuButton.B -> copy(buttons2 = setBit(buttons2, 0x40))
                DsuButton.A -> copy(buttons2 = setBit(buttons2, 0x20))
                DsuButton.X -> copy(buttons2 = setBit(buttons2, 0x10))
                DsuButton.R1 -> copy(buttons2 = setBit(buttons2, 0x08))
                DsuButton.L1 -> copy(buttons2 = setBit(buttons2, 0x04))
                DsuButton.R2 -> copy(buttons2 = setBit(buttons2, 0x02), r2Analog = if (pressed) 255 else 0)
                DsuButton.L2 -> copy(buttons2 = setBit(buttons2, 0x01), l2Analog = if (pressed) 255 else 0)
                DsuButton.HOME -> copy(homeButton = if (pressed) 1 else 0)
            }
        }

        public fun released(): DsuGamepadState = copy(
            buttons1 = 0,
            buttons2 = 0,
            homeButton = 0,
            touchButton = 0,
            leftStickX = 128,
            leftStickY = 128,
            rightStickX = 128,
            rightStickY = 128,
            l2Analog = 0,
            r2Analog = 0,
        )
    }

    public fun dsuMacBytes(uuid: UUID): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(uuid.mostSignificantBits)
        bb.putLong(uuid.leastSignificantBits)
        val raw = bb.array()
        return byteArrayOf(
            ((raw[0].toInt() and 0xFE) or 0x02).toByte(),
            raw[1], raw[2], raw[3], raw[4], raw[5],
        )
    }

    public fun dsuServerId(uuid: UUID): Int {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(uuid.mostSignificantBits)
        bb.putLong(uuid.leastSignificantBits)
        val raw = bb.array()
        val id = (raw[12].toInt() and 0xFF) or
            ((raw[13].toInt() and 0xFF) shl 8) or
            ((raw[14].toInt() and 0xFF) shl 16) or
            ((raw[15].toInt() and 0xFF) shl 24)
        return if (id == 0) 0x504C_4159 else id
    }

    /**
     * Packs a standard 100-byte little-endian Cemuhook `DSUS 0x100002` controller + 6-axis IMU packet
     * with IEEE 802.3 CRC32 (bytes 8..11 zeroed during calculation).
     */
    public fun packDsuDataPacket(
        serverId: Int,
        packetNumber: Long,
        mac6Bytes: ByteArray,
        gamepad: DsuGamepadState,
        sample: Sample,
        timestampUs: Long,
    ): ByteArray {
        val buf = ByteArray(DSU_PACKET_LENGTH)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)

        buf[0] = 'D'.code.toByte()
        buf[1] = 'S'.code.toByte()
        buf[2] = 'U'.code.toByte()
        buf[3] = 'S'.code.toByte()
        bb.putShort(4, DSU_VERSION.toShort())
        bb.putShort(6, DSU_LENGTH_FIELD.toShort())
        bb.putInt(8, 0) // CRC32 placeholder
        bb.putInt(12, serverId)
        bb.putInt(16, DSU_MSG_DATA)

        buf[20] = gamepad.slot.coerceIn(0, 3).toByte()
        buf[21] = if (gamepad.connected) 2 else 0
        buf[22] = 2 // Full Gyro
        buf[23] = 2 // Wireless
        val macLen = minOf(6, mac6Bytes.size)
        for (i in 0 until macLen) {
            buf[24 + i] = mac6Bytes[i]
        }
        buf[30] = (gamepad.battery and 0xFF).toByte()
        buf[31] = if (gamepad.connected) 1 else 0
        bb.putInt(32, (packetNumber and 0xFFFFFFFFL).toInt())

        buf[36] = (gamepad.buttons1 and 0xFF).toByte()
        buf[37] = (gamepad.buttons2 and 0xFF).toByte()
        buf[38] = (gamepad.homeButton and 0xFF).toByte()
        buf[39] = (gamepad.touchButton and 0xFF).toByte()
        buf[40] = gamepad.leftStickX.coerceIn(0, 255).toByte()
        buf[41] = gamepad.leftStickY.coerceIn(0, 255).toByte()
        buf[42] = gamepad.rightStickX.coerceIn(0, 255).toByte()
        buf[43] = gamepad.rightStickY.coerceIn(0, 255).toByte()
        buf[54] = gamepad.l2Analog.coerceIn(0, 255).toByte()
        buf[55] = gamepad.r2Analog.coerceIn(0, 255).toByte()

        bb.putLong(68, timestampUs)
        bb.putFloat(76, if (sample.axG.isFinite()) sample.axG.toFloat() else 0f)
        bb.putFloat(80, if (sample.ayG.isFinite()) sample.ayG.toFloat() else 0f)
        bb.putFloat(84, if (sample.azG.isFinite()) sample.azG.toFloat() else 0f)
        bb.putFloat(88, if (sample.gxDps.isFinite()) sample.gxDps.toFloat() else 0f)
        bb.putFloat(92, if (sample.gyDps.isFinite()) sample.gyDps.toFloat() else 0f)
        bb.putFloat(96, if (sample.gzDps.isFinite()) sample.gzDps.toFloat() else 0f)

        val crc = CRC32()
        crc.update(buf)
        bb.putInt(8, crc.value.toInt())
        return buf
    }

    public enum class Button(public val wireName: String, public val maskBit: Int) {
        PRIMARY("primary", 0x01),
        SECONDARY("secondary", 0x02),
    }

    public enum class ButtonAction(public val wireName: String) {
        DOWN("down"),
        UP("up"),
    }

    public enum class AssignedRole(
        public val wireName: String,
        public val defaultLabel: String,
        public val localizedLabel: String,
    ) {
        RACKET("racket", "Racket", "主球拍 · 1P"),
        LEFT_HAND("leftHand", "Left Hand", "左手 · 1P"),
        RIGHT_HAND("rightHand", "Right Hand", "右手 · 2P"),
        ;

        public companion object {
            public fun fromWire(raw: String?): AssignedRole? =
                entries.firstOrNull { it.wireName == raw }
        }
    }

    public data class Sample(
        public val axG: Double,
        public val ayG: Double,
        public val azG: Double,
        public val gxDps: Double,
        public val gyDps: Double,
        public val gzDps: Double,
        public val timestampMs: Long,
        public val flags: Int = 0,
    ) {
        public val gyroMagnitudeDps: Double
            get() = sqrt(gxDps * gxDps + gyDps * gyDps + gzDps * gzDps)

        public companion object {
            /**
             * Converts Android SensorManager readings (`m/s^2` and `rad/s`) into `phone_portrait`
             * protocol units (`g` and `deg/s`). Signs already match `phone_portrait`.
             */
            public fun fromAndroidSensors(
                accelXMs2: Float,
                accelYMs2: Float,
                accelZMs2: Float,
                gyroXRadS: Float,
                gyroYRadS: Float,
                gyroZRadS: Float,
                monotonicTimestampMs: Long,
                flags: Int = 0,
            ): Sample = Sample(
                axG = accelXMs2.toDouble() / G_TO_MS2,
                ayG = accelYMs2.toDouble() / G_TO_MS2,
                azG = accelZMs2.toDouble() / G_TO_MS2,
                gxDps = gyroXRadS.toDouble() * RAD_TO_DEG,
                gyDps = gyroYRadS.toDouble() * RAD_TO_DEG,
                gzDps = gyroZRadS.toDouble() * RAD_TO_DEG,
                timestampMs = monotonicTimestampMs and 0xFFFFFFFFL,
                flags = flags and 0x03,
            )
        }
    }

    public sealed interface ServerMessage {
        public data class Welcome(
            public val deviceId: String,
            public val assignedRole: AssignedRole?,
            public val sampleRateHz: Int,
            public val udpPort: Int,
        ) : ServerMessage

        public data class Role(
            public val role: AssignedRole?,
            public val label: String,
        ) : ServerMessage

        public data class Pong(
            public val clientTimeMs: Long,
            public val serverTimeMs: Long?,
        ) : ServerMessage
    }

    public fun clampInt16(value: Double): Short {
        if (!value.isFinite()) return 0
        val rounded = value.roundToInt()
        return rounded.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    public fun packBinaryFrame(
        seq: Int,
        sample: Sample,
        buttonsMask: Int,
        deviceUuid: UUID,
    ): ByteArray {
        val frame = ByteArray(BINARY_FRAME_LENGTH)
        val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0, BINARY_MAGIC)
        bb.put(1, BINARY_TYPE_IMU)
        bb.putShort(2, (seq and 0xFFFF).toShort())
        bb.putInt(4, (sample.timestampMs and 0xFFFFFFFFL).toInt())
        bb.putShort(8, clampInt16(sample.axG * ACCEL_SCALE_LSB_PER_G))
        bb.putShort(10, clampInt16(sample.ayG * ACCEL_SCALE_LSB_PER_G))
        bb.putShort(12, clampInt16(sample.azG * ACCEL_SCALE_LSB_PER_G))
        bb.putShort(14, clampInt16(sample.gxDps * GYRO_SCALE_LSB_PER_DPS))
        bb.putShort(16, clampInt16(sample.gyDps * GYRO_SCALE_LSB_PER_DPS))
        bb.putShort(18, clampInt16(sample.gzDps * GYRO_SCALE_LSB_PER_DPS))
        bb.put(20, (sample.flags and 0x03).toByte())
        bb.put(21, (buttonsMask and 0x03).toByte())
        bb.putShort(22, 0)

        val uuidBuf = ByteBuffer.wrap(frame, 24, 16).order(ByteOrder.BIG_ENDIAN)
        uuidBuf.putLong(deviceUuid.mostSignificantBits)
        uuidBuf.putLong(deviceUuid.leastSignificantBits)
        return frame
    }

    public fun encodeHelloJson(
        deviceUuid: UUID,
        name: String,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
        axes: String = "phone_portrait",
    ): String {
        val cleanName = name.trim().ifEmpty { "Phone" }
        return buildString {
            append("{\"type\":\"hello\",\"protocol\":")
            append(PROTOCOL_VERSION)
            append(",\"deviceId\":\"")
            append(deviceUuid.toString().uppercase())
            append("\",\"name\":\"")
            append(escapeJson(cleanName))
            append("\",\"sampleRateHz\":")
            append(sampleRateHz)
            append(",\"axes\":\"")
            append(escapeJson(axes))
            append("\"}")
        }
    }

    public fun encodeButtonJson(
        deviceUuid: UUID,
        button: Button,
        action: ButtonAction,
        timestampMs: Long,
    ): String = buildString {
        append("{\"type\":\"button\",\"deviceId\":\"")
        append(deviceUuid.toString().uppercase())
        append("\",\"button\":\"")
        append(button.wireName)
        append("\",\"action\":\"")
        append(action.wireName)
        append("\",\"ts_ms\":")
        append(timestampMs and 0xFFFFFFFFL)
        append("}")
    }

    public fun encodePingJson(clientTimeMs: Long): String =
        "{\"type\":\"ping\",\"clientTime\":$clientTimeMs}"

    public fun updateButtonsMask(mask: Int, button: Button, action: ButtonAction): Int =
        when (action) {
            ButtonAction.DOWN -> (mask or button.maskBit) and 0x03
            ButtonAction.UP -> (mask and button.maskBit.inv()) and 0x03
        }

    public fun decodeServerMessage(text: String): ServerMessage? {
        val type = extractStringField(text, "type") ?: return null
        return when (type) {
            "welcome" -> {
                val deviceId = extractStringField(text, "deviceId")?.uppercase().orEmpty()
                val role = AssignedRole.fromWire(extractStringField(text, "assignedRole"))
                val hz = extractLongField(text, "sampleRateHz")?.toInt() ?: DEFAULT_SAMPLE_RATE_HZ
                val rawPort = extractLongField(text, "udpPort")?.toInt() ?: DEFAULT_UDP_PORT
                val udpPort = if (rawPort in 1..65535) rawPort else DEFAULT_UDP_PORT
                ServerMessage.Welcome(
                    deviceId = deviceId,
                    assignedRole = role,
                    sampleRateHz = hz,
                    udpPort = udpPort,
                )
            }
            "role" -> {
                val role = AssignedRole.fromWire(extractStringField(text, "role"))
                val label = extractStringField(text, "label") ?: role?.defaultLabel ?: "TV Ready"
                ServerMessage.Role(role = role, label = label)
            }
            "pong" -> {
                val clientTime = extractLongField(text, "clientTime") ?: return null
                val serverTime = extractLongField(text, "serverTime")
                ServerMessage.Pong(clientTimeMs = clientTime, serverTimeMs = serverTime)
            }
            else -> null
        }
    }

    private fun escapeJson(raw: String): String = buildString(raw.length + 4) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    private fun extractStringField(json: String, key: String): String? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val raw = regex.find(json)?.groupValues?.getOrNull(1) ?: return null
        return raw.replace("\\\"", "\"").replace("\\\\", "\\")
    }

    private fun extractLongField(json: String, key: String): Long? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)")
        return regex.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }
}
