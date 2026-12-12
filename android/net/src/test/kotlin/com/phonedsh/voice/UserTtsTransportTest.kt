// SPDX-License-Identifier: MIT
package com.phonedsh.voice

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UserTtsTransportTest {
    private fun pcm(vararg samples: Int): ByteArray =
        ByteArray(samples.size * 2).also { b -> samples.forEachIndexed { i, s -> b[2 * i] = s.toByte(); b[2 * i + 1] = (s shr 8).toByte() } }

    @Test
    fun resamplesThreeInToTwoOutAcrossOddChunkBoundaries() {
        val source = pcm(*IntArray(2400) { (it % 100) * 10 })   // 100 ms at 24 kHz
        val r = Pcm24kTo16kResampler()
        val out = r.push(source.copyOfRange(0, 1001)) + r.push(source.copyOfRange(1001, source.size))
        assertEquals(0, out.size % 2)
        assertTrue("got ${out.size / 2} samples", out.size / 2 in 1598..1600)
    }

    @Test
    fun fallsBackToTonoWithoutAnEndpoint() = runBlocking {
        val seen = mutableListOf<String>()
        val delegate = CloudTtsTransport { req -> seen += req.url; flowOf(pcm(1, 2)) }
        val t = UserTtsTransport(endpoint = { null }, delegate = delegate)
        t.stream(CloudTtsRequest(CloudVoice.TTS_URL, CloudVoice.speechRequest("你好"), "tono")).toList()
        assertEquals(listOf(CloudVoice.TTS_URL), seen)
    }

    @Test
    fun sendsTheTextToTheUsersEndpointWithTheirKey() = runBlocking {
        val seen = mutableListOf<CloudTtsRequest>()
        val delegate = CloudTtsTransport { req -> seen += req; flowOf(pcm(0, 300, 600)) }
        val t = UserTtsTransport(endpoint = { UserTtsEndpoint("https://tts.example.com/v1/", "sk-user", "m", "alloy") }, delegate = delegate)
        val audio = t.stream(CloudTtsRequest(CloudVoice.TTS_URL, CloudVoice.speechRequest("你好"), "tono")).toList()
        assertEquals("https://tts.example.com/v1/audio/speech", seen.single().url)
        assertEquals("sk-user", seen.single().credential)
        assertTrue(String(seen.single().body).contains("\"input\":\"你好\""))
        assertTrue(audio.sumOf { it.size } > 0)
    }
}
