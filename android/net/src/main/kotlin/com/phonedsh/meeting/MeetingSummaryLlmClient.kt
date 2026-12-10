// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.meeting:
// OpenAI / Anthropic-compatible LLM client for generating structured meeting summaries (spec §6.3).

package com.phonedsh.meeting

import com.phonedsh.gateway.GatewayJson
import com.phonedsh.gateway.JsonValue
import java.nio.charset.StandardCharsets

public data class SummaryLlmConfig(
    public val endpointUrl: String,
    public val apiKey: String = "",
    public val model: String,
    public val maxTokens: Int = 2048,
)

/**
 * Generates structured Markdown meeting summaries via OpenAI-compatible (`/chat/completions`)
 * or Anthropic-compatible (`/messages`) endpoints over [MeetingHttpTransport].
 */
public class MeetingSummaryLlmClient(
    private val transport: MeetingHttpTransport = HttpUrlConnectionMeetingTransport(),
) {
    public suspend fun generateSummary(
        systemPrompt: String,
        userPrompt: String,
        config: SummaryLlmConfig,
    ): String {
        require(config.endpointUrl.isNotBlank()) { "summary endpointUrl must not be blank" }
        require(config.model.isNotBlank()) { "summary model must not be blank" }

        val isAnthropic = config.endpointUrl.trimEnd('/').endsWith("/messages")
        val headers = LinkedHashMap<String, String>()
        val bodyBytes = if (isAnthropic) {
            if (config.apiKey.isNotBlank()) {
                headers["x-api-key"] = config.apiKey.trim()
            }
            headers["anthropic-version"] = "2023-06-01"
            buildAnthropicBody(systemPrompt, userPrompt, config)
        } else {
            if (config.apiKey.isNotBlank()) {
                headers["Authorization"] = "Bearer ${config.apiKey.trim()}"
            }
            buildOpenAiBody(systemPrompt, userPrompt, config)
        }

        val response = transport.postJson(
            url = config.endpointUrl,
            headers = headers,
            jsonBody = bodyBytes,
        )
        if (response.statusCode !in 200..299) {
            val preview = String(response.body, StandardCharsets.UTF_8).take(240)
            throw MeetingHttpException(
                statusCode = response.statusCode,
                message = "Summary generation failed (HTTP ${response.statusCode})",
                bodyPreview = preview,
            )
        }
        return parseSummaryContent(response.body, isAnthropic = isAnthropic)
    }

    private fun buildOpenAiBody(
        systemPrompt: String,
        userPrompt: String,
        config: SummaryLlmConfig,
    ): ByteArray {
        val payload = JsonValue.obj(
            "model" to JsonValue.Str(config.model),
            "max_tokens" to JsonValue.num(config.maxTokens),
            "temperature" to JsonValue.Num("0.2"),
            "messages" to JsonValue.Arr(
                listOf(
                    JsonValue.obj(
                        "role" to JsonValue.Str("system"),
                        "content" to JsonValue.Str(systemPrompt),
                    ),
                    JsonValue.obj(
                        "role" to JsonValue.Str("user"),
                        "content" to JsonValue.Str(userPrompt),
                    ),
                ),
            ),
        )
        return GatewayJson.canonicalBytes(payload)
    }

    private fun buildAnthropicBody(
        systemPrompt: String,
        userPrompt: String,
        config: SummaryLlmConfig,
    ): ByteArray {
        val payload = JsonValue.obj(
            "model" to JsonValue.Str(config.model),
            "max_tokens" to JsonValue.num(config.maxTokens),
            "system" to JsonValue.Str(systemPrompt),
            "messages" to JsonValue.Arr(
                listOf(
                    JsonValue.obj(
                        "role" to JsonValue.Str("user"),
                        "content" to JsonValue.Str(userPrompt),
                    ),
                ),
            ),
        )
        return GatewayJson.canonicalBytes(payload)
    }

    public companion object {
        public fun parseSummaryContent(body: ByteArray, isAnthropic: Boolean): String {
            val root = GatewayJson.parseOrNull(body) as? JsonValue.Obj
                ?: throw MeetingHttpException(200, "Summary response is not a JSON object")

            if (isAnthropic) {
                val content = root.array("content").orEmpty()
                val text = content.mapNotNull { item ->
                    val obj = item as? JsonValue.Obj ?: return@mapNotNull null
                    if (obj.string("type") == "text") obj.string("text") else null
                }.joinToString("\n").trim()
                if (text.isNotEmpty()) return text
            }

            val choices = root.array("choices").orEmpty()
            val firstChoice = choices.firstOrNull() as? JsonValue.Obj
            val message = firstChoice?.obj("message")
            val content = message?.string("content")?.trim()
            if (!content.isNullOrEmpty()) return content

            throw MeetingHttpException(200, "Summary response contained no text content")
        }
    }
}
