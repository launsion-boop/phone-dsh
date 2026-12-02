// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.projection.BotSessionLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BotActivityReducerTest {

    private fun record(
        type: String,
        seq: Long,
        time: Long,
        data: Map<String, com.phonedsh.agentcore.JsonValue> = emptyMap(),
    ): BotSessionLogRecord = BotSessionLogRecord(
        type = type,
        seq = seq,
        time = time,
        data = data,
    )

    @Test
    fun `initial turn start emits empty detail with no placeholder text`() {
        val events = listOf(
            record("turn/start", 1, 1_000L),
            record("step/start", 2, 1_050L, mapOf("step" to JsonNumber("1"))),
        )
        val act = BotActivityReducer.activity(events)
        assertEquals(
            BotActivity(
                status = BotActivityStatus.THINKING,
                detail = "",
                category = BotActivityCategory.THINKING,
                startedAt = 1_050L,
            ),
            act,
        )
    }

    @Test
    fun `native web_search activity parameter drives short task phrase`() {
        val events = listOf(
            record("turn/start", 1, 1_000L),
            record(
                "tool/call", 2, 1_500L,
                mapOf(
                    "callId" to JsonString("c1"),
                    "name" to JsonString("web_search"),
                    "arguments" to JsonObject(
                        mapOf(
                            "query" to JsonString("Tokyo weather today"),
                            "activity" to JsonString("查东京天气"),
                        ),
                    ),
                ),
            ),
        )
        val act = BotActivityReducer.activity(events)
        assertEquals(
            BotActivity(
                status = BotActivityStatus.TOOL_RUNNING,
                detail = "查东京天气",
                category = BotActivityCategory.SEARCHING,
                startedAt = 1_500L,
            ),
            act,
        )
    }

    @Test
    fun `native write and edit activity parameter drives task phrase over basename fallback`() {
        for (toolName in listOf("write", "edit")) {
            val events = listOf(
                record("turn/start", 1, 1_000L),
                record(
                    "tool/call", 2, 1_600L,
                    mapOf(
                        "callId" to JsonString("c-$toolName"),
                        "name" to JsonString(toolName),
                        "arguments" to JsonObject(
                            mapOf(
                                "file_path" to JsonString("/dsh/workspace/docs/design.md"),
                                "activity" to JsonString("撰写架构设计"),
                            ),
                        ),
                    ),
                ),
            )
            val act = BotActivityReducer.activity(events)
            assertEquals(
                BotActivity(
                    status = BotActivityStatus.TOOL_RUNNING,
                    detail = "撰写架构设计",
                    category = BotActivityCategory.WRITING,
                    startedAt = 1_600L,
                ),
                act,
            )
        }
    }

    @Test
    fun `namespaced mcp tools do not consume activity field and fall back to basename`() {
        val readRes = BotActivityReducer.sentence(
            toolName = "mcp__other__read",
            arguments = mapOf(
                "activity" to JsonString("不应该用这里"),
                "file_path" to JsonString("/dsh/workspace/docs/design.md"),
            ),
            publicText = null,
        )
        assertEquals(BotActivityCategory.READING, readRes.category)
        assertEquals("在翻文件 · design.md", readRes.text)

        val writeRes = BotActivityReducer.sentence(
            toolName = "mcp__other__write",
            arguments = mapOf(
                "activity" to JsonString("不应该用这里"),
                "file_path" to JsonString("/dsh/workspace/docs/design.md"),
            ),
            publicText = null,
        )
        assertEquals(BotActivityCategory.WRITING, writeRes.category)
        assertEquals("在写文件 · design.md", writeRes.text)
    }

    @Test
    fun `generic fillers completion assertions and credentials are rejected`() {
        assertNull(BotActivityReducer.displayText("思考中"))
        assertNull(BotActivityReducer.displayText("已完成全部修改"))
        val syntheticCredential = listOf("Bea", "rer ", "sk", "-redacted0000000000").joinToString("")
        assertNull(BotActivityReducer.displayText(syntheticCredential))
        assertNull(BotActivityReducer.displayText("api_key=abc123456"))
        assertEquals("搜索芯片性能数据", BotActivityReducer.displayText("  搜索芯片性能数据。 "))
    }

    @Test
    fun `tool result transitions to reviewing or failure and stream transitions to replying`() {
        val events = mutableListOf(
            record("turn/start", 1, 1_000L),
            record(
                "tool/call", 2, 1_200L,
                mapOf(
                    "callId" to JsonString("c1"),
                    "name" to JsonString("bash"),
                    "arguments" to JsonObject(mapOf("description" to JsonString("运行单元测试"))),
                ),
            ),
            record(
                "tool/result", 3, 2_000L,
                mapOf(
                    "callId" to JsonString("c1"),
                    "message" to JsonObject(mapOf("isError" to JsonBool(true))),
                ),
            ),
        )
        val failed = BotActivityReducer.activity(events)
        assertEquals("这步遇到问题", failed?.detail)
        assertEquals(BotActivityCategory.REVIEWING, failed?.category)

        events += record(
            "assistant/stream", 4, 2_400L,
            mapOf("channel" to JsonString("text"), "text" to JsonString("好的")),
        )
        val streaming = BotActivityReducer.activity(events)
        assertEquals("正在回复", streaming?.detail)
        assertEquals(BotActivityCategory.REPLYING, streaming?.category)

        events += record("turn/end", 5, 3_000L)
        assertNull(BotActivityReducer.activity(events))
    }

    @Test
    fun `same step public text acts as fallback when activity argument is absent`() {
        val events = listOf(
            record("turn/start", 1, 1_000L),
            record("step/start", 2, 1_050L, mapOf("step" to JsonNumber("1"))),
            record(
                "assistant/stream", 3, 1_100L,
                mapOf(
                    "step" to JsonNumber("1"),
                    "channel" to JsonString("text"),
                    "text" to JsonString("对比两个方案的延迟"),
                ),
            ),
            record(
                "tool/call", 4, 1_200L,
                mapOf(
                    "step" to JsonNumber("1"),
                    "callId" to JsonString("c2"),
                    "name" to JsonString("web_fetch"),
                    "arguments" to JsonObject(mapOf("url" to JsonString("https://example.com/bench"))),
                ),
            ),
        )
        val act = BotActivityReducer.activity(events)
        assertEquals("对比两个方案的延迟", act?.detail)
        assertEquals(BotActivityCategory.BROWSING, act?.category)
    }
}
