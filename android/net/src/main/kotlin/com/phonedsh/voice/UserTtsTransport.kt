// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 模型服务 › 语音合成 with the user's own OpenAI-compatible
// endpoint (iOS parity: VoiceTTSRouter). A host-local option outside the shared
// cloud-voice contract: Tono cloud (§3) stays the default and the fallback.

package com.phonedsh.voice

import com.phonedsh.gateway.GatewayJson
import com.phonedsh.gateway.JsonValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.flow.map

/** The user's own `/audio/speech` service; null fields mean "use Tono cloud". */
data class UserTtsEndpoint(val baseUrl: String, val apiKey: String, val model: String, val voice: String) {
    /** `{base}/audio/speech`, or null when [baseUrl] is not an http(s) URL. */
    val speechUrl: String?
        get() {
            val base = baseUrl.trim().trimEnd('/')
            if (!(base.startsWith("https://") || base.startsWith("http://")) || base.length < 10) return null
            return "$base/audio/speech"
        }

    override fun toString(): String = "UserTtsEndpoint(baseUrl=$baseUrl, model=$model, voice=$voice)"
}

/**
 * A [CloudTtsTransport] that sends the text to [endpoint] when it returns one and
 * to Tono cloud otherwise. OpenAI-compatible `pcm` is 24 kHz s16le; it is
 * resampled to the 16 kHz the players take, so [CloudTTSClient] chunks as usual.
 */
class UserTtsTransport(
    private val endpoint: suspend () -> UserTtsEndpoint?,
    private val delegate: CloudTtsTransport = KtorCloudTtsTransport(),
) : CloudTtsTransport {
    override fun stream(request: CloudTtsRequest): Flow<ByteArray> = flow {
        val custom = endpoint()
        val url = custom?.speechUrl
        val text = (GatewayJson.parseOrNull(request.body) as? JsonValue.Obj)?.string("input")
        if (custom == null || url == null || custom.apiKey.isBlank() || text == null) {
            emitAll(delegate.stream(request))
            return@flow
        }
        emitAll(customStream(delegate, url, custom, text))
    }

    companion object {
        fun requestBody(text: String, model: String, voice: String): ByteArray = GatewayJson.canonicalBytes(
            JsonValue.obj(
                "model" to JsonValue.Str(model),
                "input" to JsonValue.Str(text),
                "voice" to JsonValue.Str(voice),
                "response_format" to JsonValue.Str("pcm"),
            ),
        )

        /** 测试连接: bytes of 16 kHz audio the endpoint returns for [text]. */
        suspend fun probeBytes(url: String, endpoint: UserTtsEndpoint, text: String): Int =
            KtorCloudTtsTransport().use { transport ->
                customStream(transport, url, endpoint, text).fold(0) { n, c -> n + c.size }
            }

        /** The custom endpoint's audio as 16 kHz s16le (also used by 测试连接). */
        fun customStream(transport: CloudTtsTransport, url: String, endpoint: UserTtsEndpoint, text: String): Flow<ByteArray> {
            val resampler = Pcm24kTo16kResampler()
            return transport.stream(
                CloudTtsRequest(url = url, body = requestBody(text, endpoint.model, endpoint.voice), credential = endpoint.apiKey),
            ).map { resampler.push(it) }
        }
    }
}

/** 24 kHz → 16 kHz mono s16le by linear interpolation, carrying state across chunks. */
class Pcm24kTo16kResampler {
    private var carry: Int = -1
    private var previous: Int = 0
    private var position: Double = 0.0

    fun push(chunk: ByteArray): ByteArray {
        var bytes = chunk
        if (carry >= 0) {
            bytes = byteArrayOf(carry.toByte()) + chunk
            carry = -1
        }
        if (bytes.size % 2 == 1) {
            carry = bytes.last().toInt() and 0xFF
            bytes = bytes.copyOf(bytes.size - 1)
        }
        val input = IntArray(bytes.size / 2 + 1)
        input[0] = previous
        for (i in 0 until bytes.size / 2) {
            input[i + 1] = ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort().toInt()
        }
        val out = java.io.ByteArrayOutputStream(bytes.size * 2 / 3 + 2)
        while (position + 1 < input.size) {
            val base = position.toInt()
            val fraction = position - base
            val value = Math.round(input[base] + (input[base + 1] - input[base]) * fraction).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
            position += 1.5
        }
        position -= (input.size - 1)
        previous = input.last()
        return out.toByteArray()
    }
}
