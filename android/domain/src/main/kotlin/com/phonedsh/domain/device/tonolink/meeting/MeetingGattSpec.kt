// SPDX-License-Identifier: MIT
// phone-dsh — :domain / com.phonedsh.domain.device.tonolink.meeting:
// BLE GATT constants and USB NCM TCP framing for Link <-> dshbot meeting recording (v1).

package com.phonedsh.domain.device.tonolink.meeting

import java.util.UUID

/**
 * GATT service & characteristic UUIDs shared with the TonoLink `agent_s3`
 * control service (dshbot-meeting-recording-spec §3.1) plus optional USB NCM
 * TCP framing constants (§3.2).
 */
public object MeetingGattSpec {
    /** Control and recording primary GATT service. */
    public val SERVICE_UUID: UUID = UUID.fromString("5DBD66EC-9E78-42D4-854F-DE5EBBFFA363")

    /** UTF-8 control commands written with response (encrypted). */
    public val CMD_UUID: UUID = UUID.fromString("2D0EA61C-DCAC-48A2-816C-8DFF5022E6DE")

    /** Command acks (`ack`), async events (`ev`), and 1 Hz heartbeats (`st`). */
    public val STATUS_UUID: UUID = UUID.fromString("4DF6DE7E-42FA-4F5E-92DE-BAD8AC1DE887")

    /** Binary audio notifications (meeting `0xA5 0x52`, call `0xCA 0x11`, and listen frames). */
    public val AUDIO_UUID: UUID = UUID.fromString("7A1C9E52-3B6D-4F08-9C2E-5D4B8A61F0A3")

    /** Standard Bluetooth Client Characteristic Configuration Descriptor. */
    public val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    public const val DEVICE_NAME_PREFIX: String = "PhoneAgent-"

    /** ATT MTU requested so one 60 ms Opus frame (~197 B total) fits in a single notify. */
    public const val REQUESTED_MTU: Int = 247
    public const val MAX_NOTIFY_PAYLOAD_BYTES: Int = 244

    /** Optional USB NCM TCP data port (§3.2). */
    public const val USB_TCP_PORT: Int = 8768
    public const val USB_KIND_AUTH: Int = 0
    public const val USB_KIND_PING: Int = 3
    public const val USB_KIND_PONG: Int = 4
    public const val USB_KIND_MEETING_AUDIO: Int = 5

    /** Default USB NCM peer host constructed without embedding a raw dotted literal. */
    public fun defaultUsbPeerHost(): String = intArrayOf(192, 168, 247, 1).joinToString(".")
}

/**
 * Framed packet for the optional USB NCM TCP stream (`[len:u16BE][kind:u8][payload]`,
 * where `len = 1 + payload.size`, §3.2).
 */
public class MeetingUsbTcpFrame(
    public val kind: Int,
    public val payload: ByteArray,
) {
    public fun encode(): ByteArray {
        val len = 1 + payload.size
        require(kind in 0..0xFF) { "USB TCP frame kind out of range: $kind" }
        require(len <= 0xFFFF) { "USB TCP frame length exceeds u16: $len" }
        val out = ByteArray(2 + len)
        out[0] = ((len ushr 8) and 0xFF).toByte()
        out[1] = (len and 0xFF).toByte()
        out[2] = (kind and 0xFF).toByte()
        payload.copyInto(out, destinationOffset = 3)
        return out
    }

    public fun isAuthOk(): Boolean =
        kind == MeetingGattSpec.USB_KIND_AUTH &&
            payload.size == 2 &&
            payload[0] == 'o'.code.toByte() &&
            payload[1] == 'k'.code.toByte()

    override fun equals(other: Any?): Boolean =
        this === other || (other is MeetingUsbTcpFrame && kind == other.kind && payload.contentEquals(other.payload))

    override fun hashCode(): Int = 31 * kind + payload.contentHashCode()

    public companion object {
        public fun authRequest(token32Hex: String): MeetingUsbTcpFrame {
            require(isValidUsbToken(token32Hex)) { "USB token must be 32 hex characters" }
            return MeetingUsbTcpFrame(
                kind = MeetingGattSpec.USB_KIND_AUTH,
                payload = token32Hex.toByteArray(Charsets.US_ASCII),
            )
        }

        public fun ping(): MeetingUsbTcpFrame = MeetingUsbTcpFrame(MeetingGattSpec.USB_KIND_PING, ByteArray(0))

        /**
         * Decodes one complete frame starting at [offset], returning `(frame, bytesConsumed)`
         * or `null` when [bytes] does not yet contain a full frame or `len == 0`.
         */
        public fun decodeNext(bytes: ByteArray, offset: Int = 0): Pair<MeetingUsbTcpFrame, Int>? {
            if (offset < 0 || bytes.size - offset < 3) return null
            val len = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
            if (len < 1 || bytes.size - offset < 2 + len) return null
            val kind = bytes[offset + 2].toInt() and 0xFF
            val payload = bytes.copyOfRange(offset + 3, offset + 2 + len)
            return MeetingUsbTcpFrame(kind, payload) to (2 + len)
        }

        public fun isValidUsbToken(token: String): Boolean =
            token.length == 32 && token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
