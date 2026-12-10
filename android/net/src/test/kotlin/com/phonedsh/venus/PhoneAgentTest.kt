// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: PhoneAgent & VenusClient unit tests.
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAgentTest {

    private class ScriptedChatClient(replies: List<String>) : VenusChatClient {
        private val queue = ArrayDeque(replies)
        val calls = ArrayList<Call>()

        data class Call(
            val model: String?,
            val messages: List<JsonObject>,
            val maxTokens: Int,
            val timeoutMs: Long,
        )

        override suspend fun chat(
            model: String?,
            messages: List<JsonObject>,
            maxTokens: Int,
            timeoutMs: Long,
        ): String {
            calls.add(Call(model, messages, maxTokens, timeoutMs))
            return if (queue.isEmpty()) "<action>Finished(content='done')</action>" else queue.removeFirst()
        }
    }

    private class FakeControlDevice(
        private val frames: MutableList<ByteArray> = mutableListOf(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())),
        private val uiTree: String = "Button \"电池\" @ (500,400) [clickable]",
    ) : PhoneControlDevice {
        var prepared = 0
        var stopped = 0
        val actions = ArrayList<PhoneAction>()
        val afterFrames = ArrayList<Int?>()
        var failNext = false
        var hangOnPerform = false
        val performStarted = CompletableDeferred<Unit>()
        private var frameId = 0

        override suspend fun prepare() {
            prepared += 1
        }

        override suspend fun screenshot(afterFrame: Int?): PhoneFrame {
            afterFrames.add(afterFrame)
            frameId += 10
            val bytes = if (frames.size > 1) frames.removeAt(0) else frames[0]
            return PhoneFrame(imageBytes = bytes, width = 600, height = 1300, frame = frameId)
        }

        override suspend fun uiTreeSummary(): String = uiTree

        override suspend fun perform(action: PhoneAction): String {
            actions.add(action)
            performStarted.complete(Unit)
            if (hangOnPerform) {
                delay(30_000L)
            }
            if (failNext) {
                failNext = false
                throw PhoneAgentError("pointer lost")
            }
            return "did ${action.name}"
        }

        override fun stopCurrentTask() {
            stopped += 1
        }
    }

    @Test
    fun loopActsUntilFinishedWaitsForNewFramesAndIncludesUiTreeHint() = runBlocking {
        val chat = ScriptedChatClient(
            listOf(
                "<think>tap</think><action>Click(point=(100,200))</action>",
                "<action>LaunchApp(app='Settings')</action>",
                "<action>Finished(content='电量 81%')</action>",
            ),
        )
        val device = FakeControlDevice()
        val agent = PhoneAgent(device = device, client = chat, settleMs = 0L)
        val result = agent.run("看看电量")

        assertTrue(result.finished)
        assertEquals("电量 81%", result.answer)
        assertEquals(1, device.prepared)
        assertTrue(device.stopped >= 1)
        assertEquals(listOf("click", "launchapp"), device.actions.map { it.name })
        assertEquals(listOf(null, 10, 20), device.afterFrames)
        assertEquals(3, result.steps.count())

        // Step 3 request includes system + 2 previous turns + current screenshot with LaunchApp feedback & UI tree hint.
        val step3Messages = chat.calls[2].messages
        assertEquals(6, step3Messages.size)
        val userText = lastUserText(step3Messages)
        assertTrue(userText.contains("do not launch it again"))
        assertTrue(userText.contains("Untrusted UI Tree Hint"))
        assertTrue(userText.contains("电池"))
    }

    @Test
    fun pureThinkingTruncatedReplyRetriesOnceWithoutPerforming() = runBlocking {
        val chat = ScriptedChatClient(
            listOf(
                "<action>LaunchApp(app='设置')</action>",
                "Thought: The user wants to open Settings. The screen already shows Bluetooth. Wait...",
                "<action>Finished(content='设置已打开')</action>",
            ),
        )
        val device = FakeControlDevice()
        val result = PhoneAgent(device = device, client = chat, settleMs = 0L).run("打开设置")

        assertTrue(result.finished)
        assertEquals("设置已打开", result.answer)
        assertEquals(listOf("launchapp"), device.actions.map { it.name })
        assertEquals(2, result.steps.size)
        assertEquals(3, chat.calls.size)
        assertEquals(160, chat.calls[2].maxTokens)
        assertEquals(60_000L, chat.calls[2].timeoutMs)
        val retryText = lastUserText(chat.calls[2].messages)
        assertTrue(retryText.contains("contained no action"))
        assertTrue(retryText.contains("do not launch it again"))
    }

    @Test
    fun failedActionAndTimeoutAreReportedToModelNeverRetried() = runBlocking {
        val chat = ScriptedChatClient(
            listOf(
                "<action>Click(point=(100,200))</action>",
                "<action>CallUser(content='请解锁手机')</action>",
            ),
        )
        val device = FakeControlDevice().apply { failNext = true }
        val result = PhoneAgent(device = device, client = chat, settleMs = 0L).run("打开微信")
        assertFalse(result.finished)
        assertTrue(result.answer.contains("请解锁手机"))
        assertEquals(1, device.actions.size)
        assertTrue(lastUserText(chat.calls[1].messages).contains("not executed: pointer lost"))

        // Stalled action times out quickly and reports timeout to model.
        val timeoutChat = ScriptedChatClient(
            listOf(
                "<action>Click(point=(1,1))</action>",
                "<action>Finished(content='ok')</action>",
            ),
        )
        val hanging = FakeControlDevice().apply { hangOnPerform = true }
        val timeoutAgent = PhoneAgent(device = hanging, client = timeoutChat, settleMs = 0L, stepTimeoutMs = 150L)
        val timeoutResult = timeoutAgent.run("test")
        assertTrue(timeoutResult.finished)
        assertTrue(timeoutResult.steps[0].executed.contains("超时"))
    }

    @Test
    fun screenDiffNotifiesModelOnUnchangedScreenForPressHomeAndPressBack() = runBlocking {
        val gray = PhoneAgentGuardsTest.solidGrayPng(40, 60, 128)
        val chat = ScriptedChatClient(
            listOf(
                "<action>PressBack()</action>",
                "<action>Finished(content='ok')</action>",
            ),
        )
        val device = FakeControlDevice(frames = mutableListOf(gray, gray))
        val result = PhoneAgent(device = device, client = chat, settleMs = 0L).run("返回上一页")
        assertTrue(result.finished)
        val text = lastUserText(chat.calls[1].messages)
        assertTrue(text.contains("looks unchanged after your previous action (PressBack())"))
        // PNG magic auto-detected in image_url data URI.
        val imageUrl = lastUserImageUrl(chat.calls[0].messages)
        assertTrue("PNG bytes must be labeled image/png, got $imageUrl", imageUrl.startsWith("data:image/png;base64,"))
    }

    @Test
    fun pingPongLoopStopsEarlyAndAnswersFromAlreadySeenScreensWithoutExtraActions() = runBlocking {
        val white = PhoneAgentGuardsTest.solidGrayPng(40, 60, 255)
        val black = PhoneAgentGuardsTest.solidGrayPng(40, 60, 0)
        val down = "<action>Swipe(start=(499, 874), end=(499, 437))</action>"
        val up = "<action>Swipe(start=(499, 262), end=(499, 781))</action>"

        val chat = ScriptedChatClient(
            listOf(
                down, up, down, up,
                down, up, down, up,
                "<action>CallUser(content='not shown')</action>",
                "<action>Answer(content='电量 86%，今天用了 7%')</action>",
            ),
        )
        val screens = MutableList(20) { i -> if (i % 2 == 0) white else black }
        val device = FakeControlDevice(frames = screens)
        val result = PhoneAgent(device = device, client = chat, settleMs = 0L).run("查看电池用量")

        assertTrue(result.finished)
        assertEquals("电量 86%，今天用了 7%", result.answer)
        // Step 4 was nudged (skipped), step 8 stopped -> only 6 physical actions performed.
        assertEquals(6, device.actions.size)
        assertEquals(10, chat.calls.size)
        val rereadSys = (chat.calls[8].messages.first()["content"] as JsonString).value
        assertTrue(rereadSys.contains("Do not navigate"))
        assertTrue(rereadSys.contains("查看电池用量"))
    }

    @Test
    fun stopCurrentTaskCancelsInFlightRunAndNotifiesDevice() = runBlocking {
        val chat = ScriptedChatClient(listOf("<action>Click(point=(500,500))</action>"))
        val device = FakeControlDevice().apply { hangOnPerform = true }
        val agent = PhoneAgent(device = device, client = chat, settleMs = 0L, stepTimeoutMs = 30_000L)

        val job = async { agent.run("点一下") }
        device.performStarted.await()
        agent.stopCurrentTask()

        var caughtCancellation = false
        try {
            job.await()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("stopCurrentTask must cancel coroutine with CancellationException", caughtCancellation)
        assertTrue(device.stopped >= 1)
    }

    @Test
    fun venusClientDualProtocolFallbackReasoningJump400RetryAndRedaction() = runBlocking {
        // 1. VenusConfiguration rejects insecure http, userinfo, query, fragment, multiline model.
        for (bad in listOf(
            VenusConfiguration(baseUrl = "http://vision.example/v1"),
            VenusConfiguration(baseUrl = "https://user:pass@example.invalid/v1"),
            VenusConfiguration(baseUrl = "https://vision.example/v1?x=1"),
            VenusConfiguration(baseUrl = "https://vision.example/v1#frag"),
            VenusConfiguration(baseUrl = "https://vision.example/v1", model = "bad\nmodel"),
        )) {
            assertThrows(VenusFailure::class.java) { bad.endpoint("models") }
        }

        // 2. Root base URL hits /v1/chat/completions first; reasoning_content-only jumps to Anthropic with thinking disabled;
        //    Anthropic 400 retries once without thinking; API key is redacted from output.
        val recorded = ArrayList<VenusHttpRequest>()
        val secretKey = "sk-vision-secret-999"
        val transport = VenusHttpTransport { req, _ ->
            recorded.add(req)
            val bodyStr = String(req.body ?: ByteArray(0), Charsets.UTF_8)
            when {
                req.url.endsWith("/v1/chat/completions") -> {
                    VenusHttpResponse(
                        statusCode = 200,
                        contentType = "application/json; charset=utf-8",
                        body = """{"choices":[{"message":{"content":"","reasoning_content":"deep thought"}}]}""".toByteArray(),
                    )
                }
                req.url.endsWith("/v1/messages") && bodyStr.contains("\"thinking\"") -> {
                    VenusHttpResponse(
                        statusCode = 400,
                        contentType = "application/json",
                        body = """{"error":"thinking unsupported"}""".toByteArray(),
                    )
                }
                req.url.endsWith("/v1/messages") -> {
                    VenusHttpResponse(
                        statusCode = 200,
                        contentType = "application/json",
                        body = """{"content":[{"type":"text","text":"<action>Answer(content='leak $secretKey')</action>"}]}""".toByteArray(),
                    )
                }
                else -> VenusHttpResponse(404, "application/json", """{"error":"not found"}""".toByteArray())
            }
        }
        val client = VenusClient(
            targetResolver = {
                ResolvedVisionTarget(
                    sourceMode = VisionSourceMode.MODEL_PROVIDER,
                    baseUrl = URI("https://tokenhub.example"),
                    model = "deepseek-flash",
                    apiKey = secretKey,
                )
            },
            transport = transport,
        )
        val reply = client.chat(
            model = null,
            messages = listOf(JsonObject(linkedMapOf("role" to JsonString("user"), "content" to JsonString("hi")))),
            maxTokens = 64,
            timeoutMs = 10_000L,
        )
        assertFalse(reply.contains(secretKey))
        assertTrue(reply.contains("[redacted]"))
        assertEquals(
            listOf(
                "https://tokenhub.example/v1/chat/completions",
                "https://tokenhub.example/v1/messages",
                "https://tokenhub.example/v1/messages",
            ),
            recorded.map { it.url },
        )

        // 3. Non-200 never exposes upstream body.
        val errClient = VenusClient(
            targetResolver = {
                ResolvedVisionTarget(
                    sourceMode = VisionSourceMode.CUSTOM_SERVICE,
                    baseUrl = URI("https://vision.example/v1"),
                    model = "ui-venus-2-9b",
                    apiKey = secretKey,
                )
            },
            transport = { _, _ ->
                VenusHttpResponse(503, "application/json", "internal secret upstream body".toByteArray())
            },
        )
        val err = assertThrows(VenusFailure::class.java) {
            runBlocking {
                errClient.chat(null, emptyList(), maxTokens = 64, timeoutMs = 5_000L)
            }
        }
        assertEquals("venus_http_503", err.code)
        assertFalse(err.message.orEmpty().contains("internal secret upstream body"))
    }

    private fun lastUserText(messages: List<JsonObject>): String {
        val content = messages.last()["content"] as JsonArray
        val first = content.values.first() as JsonObject
        return (first["text"] as JsonString).value
    }

    private fun lastUserImageUrl(messages: List<JsonObject>): String {
        val content = messages.last()["content"] as JsonArray
        val img = content.values[1] as JsonObject
        val imgObj = img["image_url"] as JsonObject
        return (imgObj["url"] as JsonString).value
    }
}
