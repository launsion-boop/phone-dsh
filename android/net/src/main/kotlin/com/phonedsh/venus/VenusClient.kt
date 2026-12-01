// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: UI-Venus vision HTTP client (OpenAI + Anthropic).
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** Known vision model IDs matching `Sources/PhoneDSHVenus/VenusClient.swift`. */
public object VisionModels {
    public val supported: List<String> = listOf(
        "qwen3.5-9b",
        "gui-owl-1.5-8b",
        "ui-venus-2-9b",
        "ui-tars-1.5-7b",
        "autoglm-phone-9b",
        "minicpm-ocr",
    )

    public fun isOcr(model: String): Boolean = model == "minicpm-ocr"
}

public enum class VisionSourceMode {
    MODEL_PROVIDER,
    CUSTOM_SERVICE,
}

public data class VenusConfiguration(
    public val baseUrl: String = "",
    public val model: String = DEFAULT_MODEL,
    public val sourceMode: VisionSourceMode = if (baseUrl.trim().isEmpty()) {
        VisionSourceMode.MODEL_PROVIDER
    } else {
        VisionSourceMode.CUSTOM_SERVICE
    },
    public val providerId: String? = null,
    public val providerModelId: String? = null,
) {
    /**
     * Validates HTTPS URL (no userInfo, query, fragment) and model name (1..200 UTF-8 bytes, no newlines).
     */
    public fun endpoint(path: String): URI {
        val trimmed = baseUrl.trim()
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw VenusFailure("venus_configuration", "请配置视觉服务的 HTTPS 接口和模型名称")
        }
        val cleanModel = model.trim()
        val modelBytes = cleanModel.toByteArray(Charsets.UTF_8)
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            uri.host.isNullOrBlank() ||
            uri.userInfo != null ||
            uri.rawUserInfo != null ||
            uri.query != null ||
            uri.fragment != null ||
            cleanModel.isEmpty() ||
            modelBytes.size > 200 ||
            cleanModel.any { it == '\n' || it == '\r' }
        ) {
            throw VenusFailure("venus_configuration", "请配置视觉服务的 HTTPS 接口和模型名称")
        }
        val base = trimmed.trimEnd('/')
        val cleanPath = path.trimStart('/')
        return URI("$base/$cleanPath")
    }

    public companion object {
        public const val DEFAULT_MODEL: String = "ui-venus-2-9b"
    }
}

public data class ResolvedVisionTarget(
    public val sourceMode: VisionSourceMode,
    public val baseUrl: URI,
    public val model: String,
    public val apiKey: String,
    public val providerId: String? = null,
    public val providerDisplayName: String? = null,
)

/** Supplies the active vision endpoint and credential. */
public fun interface VisionTargetResolver {
    public fun resolve(overrideModel: String?): ResolvedVisionTarget
}

/** Injectable chat seam used by [PhoneAgent] so tests can run without HTTP. */
public fun interface VenusChatClient {
    public suspend fun chat(
        model: String?,
        messages: List<JsonObject>,
        maxTokens: Int,
        timeoutMs: Long,
    ): String
}

public data class VenusHttpRequest(
    public val method: String,
    public val url: String,
    public val headers: Map<String, String>,
    public val body: ByteArray?,
    public val timeoutMs: Long,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is VenusHttpRequest &&
            method == other.method &&
            url == other.url &&
            headers == other.headers &&
            timeoutMs == other.timeoutMs &&
            ((body == null && other.body == null) || (body != null && other.body != null && body.contentEquals(other.body))))

    override fun hashCode(): Int {
        var result = method.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + (body?.contentHashCode() ?: 0)
        result = 31 * result + timeoutMs.hashCode()
        return result
    }
}

public data class VenusHttpResponse(
    public val statusCode: Int,
    public val contentType: String?,
    public val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is VenusHttpResponse &&
            statusCode == other.statusCode &&
            contentType == other.contentType &&
            body.contentEquals(other.body))

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + body.contentHashCode()
        return result
    }
}

/** Transport seam for [VenusClient]; tests substitute an in-memory recorder. */
public fun interface VenusHttpTransport {
    public suspend fun execute(request: VenusHttpRequest, maxResponseBytes: Int): VenusHttpResponse
}

/**
 * Production Ktor CIO transport:
 * - Disables HTTP redirects (`followRedirects = false`) to prevent credential leakage.
 * - Streams response bytes with cancellation checks and hard byte bounds (2 MiB for 200, 64 KiB for errors).
 */
public class KtorVenusHttpTransport(
    private val client: HttpClient = defaultClient(),
) : VenusHttpTransport, AutoCloseable {

    override suspend fun execute(request: VenusHttpRequest, maxResponseBytes: Int): VenusHttpResponse {
        return try {
            withTimeout(request.timeoutMs) {
                client.preparePost(request.url) {
                    for ((k, v) in request.headers) {
                        header(k, v)
                    }
                    request.body?.let { setBody(it) }
                }.execute { response ->
                    val status = response.status.value
                    val contentType = response.headers[HttpHeaders.ContentType]
                    val limit = if (status == 200) maxResponseBytes else ERROR_RESPONSE_LIMIT_BYTES
                    val channel = response.bodyAsChannel()
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        if (read > 0) {
                            if (out.size() + read > limit) {
                                throw VenusFailure("venus_response_limit", "视觉模型响应超过上限")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    VenusHttpResponse(statusCode = status, contentType = contentType, body = out.toByteArray())
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: VenusFailure) {
            throw failure
        } catch (failure: Throwable) {
            throw VenusFailure("venus_network", "视觉模型连接失败或超时；未自动重试", cause = failure)
        }
    }

    override fun close() {
        client.close()
    }

    public companion object {
        public const val ERROR_RESPONSE_LIMIT_BYTES: Int = 65_536

        public fun defaultClient(): HttpClient = HttpClient(CIO) {
            followRedirects = false
        }
    }
}

/**
 * Vision chat client mirroring `Sources/PhoneDSHVenus/VenusClient.swift`:
 * - Supports OpenAI `/v1/chat/completions` & `/chat/completions` and Anthropic `/v1/messages`.
 * - Automatic HTTP 404 protocol fallback.
 * - OpenAI `reasoning_content`-only reply jumps straight to Anthropic with `thinking: disabled`.
 * - Anthropic HTTP 400 retries once without `thinking`.
 * - Never exposes upstream bodies/URLs/credentials on error; redacts API key in output.
 */
public class VenusClient(
    private val targetResolver: VisionTargetResolver,
    private val transport: VenusHttpTransport = KtorVenusHttpTransport(),
) : VenusChatClient {

    public enum class ChatProtocol {
        OPENAI,
        ANTHROPIC,
    }

    public data class ChatAttempt(
        public val protocol: ChatProtocol,
        public val url: URI,
    )

    override suspend fun chat(
        model: String?,
        messages: List<JsonObject>,
        maxTokens: Int,
        timeoutMs: Long,
    ): String {
        val target = resolveTarget(model)
        val attempts = chatAttempts(target.baseUrl)
        var lastError: VenusFailure? = null
        var skipOpenAi = false

        for (index in attempts.indices) {
            val attempt = attempts[index]
            if (skipOpenAi && attempt.protocol == ChatProtocol.OPENAI) continue
            val hasFallback = attempts.subList(index + 1, attempts.size)
                .any { !skipOpenAi || it.protocol != ChatProtocol.OPENAI }
            try {
                val response = if (attempt.protocol == ChatProtocol.ANTHROPIC) {
                    val req = buildChatRequest(
                        target = target,
                        attempt = attempt,
                        messages = messages,
                        maxTokens = maxTokens,
                        timeoutMs = timeoutMs,
                        disableThinking = true,
                    )
                    try {
                        executeJson(req)
                    } catch (failure: VenusFailure) {
                        if (failure.code == "venus_http_400") {
                            val retryReq = buildChatRequest(
                                target = target,
                                attempt = attempt,
                                messages = messages,
                                maxTokens = maxTokens,
                                timeoutMs = timeoutMs,
                                disableThinking = false,
                            )
                            executeJson(retryReq)
                        } else {
                            throw failure
                        }
                    }
                } else {
                    val req = buildChatRequest(
                        target = target,
                        attempt = attempt,
                        messages = messages,
                        maxTokens = maxTokens,
                        timeoutMs = timeoutMs,
                        disableThinking = false,
                    )
                    executeJson(req)
                }

                val rawText = when (attempt.protocol) {
                    ChatProtocol.OPENAI -> {
                        val choices = (response["choices"] as? JsonArray)?.values
                        val firstChoice = choices?.firstOrNull() as? JsonObject
                        val message = firstChoice?.get("message") as? JsonObject
                            ?: throw VenusFailure("venus_incomplete", "模型没有返回内容")
                        val extracted = extractOpenAiContent(message)
                        if (!extracted.isNullOrBlank()) {
                            extracted
                        } else {
                            val reasoning = (message["reasoning_content"] as? JsonString)?.value?.trim().orEmpty()
                            val hasAnthropicFallback = attempts.subList(index + 1, attempts.size)
                                .any { it.protocol == ChatProtocol.ANTHROPIC }
                            if (reasoning.isNotEmpty() && hasAnthropicFallback) {
                                skipOpenAi = true
                                lastError = VenusFailure("venus_incomplete", "模型仅返回思考内容，未输出有效文本")
                                continue
                            }
                            throw VenusFailure("venus_incomplete", "模型没有返回内容")
                        }
                    }
                    ChatProtocol.ANTHROPIC -> {
                        extractAnthropicText(response)
                            ?: throw VenusFailure("venus_incomplete", "模型没有返回内容")
                    }
                }
                return if (target.apiKey.isEmpty()) {
                    rawText
                } else {
                    rawText.replace(target.apiKey, "[redacted]")
                }
            } catch (failure: VenusFailure) {
                if (failure.code == "venus_http_404" && hasFallback) {
                    lastError = failure
                    continue
                }
                throw failure
            }
        }
        throw lastError ?: VenusFailure("venus_http_404", "视觉模型请求失败（HTTP 404）；未自动重试")
    }

    private fun resolveTarget(overrideModel: String?): ResolvedVisionTarget {
        val explicit = overrideModel?.trim()?.takeIf { it.isNotEmpty() }
        val base = targetResolver.resolve(explicit)
        return if (explicit != null && explicit != base.model) {
            base.copy(model = explicit)
        } else {
            base
        }
    }

    private fun buildChatRequest(
        target: ResolvedVisionTarget,
        attempt: ChatAttempt,
        messages: List<JsonObject>,
        maxTokens: Int,
        timeoutMs: Long,
        disableThinking: Boolean,
    ): VenusHttpRequest {
        val headers = LinkedHashMap<String, String>()
        headers[HttpHeaders.ContentType] = ContentType.Application.Json.toString()
        val stop = listOf("</action>")
        val bodyObj: JsonObject = when (attempt.protocol) {
            ChatProtocol.OPENAI -> {
                headers[HttpHeaders.Authorization] = "Bearer ${target.apiKey}"
                JsonObject(
                    linkedMapOf(
                        "model" to JsonString(target.model),
                        "messages" to JsonArray(messages),
                        "max_tokens" to JsonNumber(maxTokens.toString()),
                        "temperature" to JsonNumber("0"),
                        "stream" to JsonBool(false),
                        "stop" to JsonArray(stop.map { JsonString(it) }),
                    ),
                )
            }
            ChatProtocol.ANTHROPIC -> {
                headers["x-api-key"] = target.apiKey
                headers["anthropic-version"] = "2023-06-01"
                headers[HttpHeaders.Authorization] = "Bearer ${target.apiKey}"
                anthropicRequestBody(
                    model = target.model,
                    messages = messages,
                    maxTokens = maxTokens,
                    stopSequences = stop,
                    disableThinking = disableThinking,
                )
            }
        }
        val bodyBytes = bodyObj.toJsonString().toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > MAX_REQUEST_BODY_BYTES) {
            throw VenusFailure("venus_body_limit", "截图请求超过服务的 16 MiB 上限")
        }
        return VenusHttpRequest(
            method = "POST",
            url = attempt.url.toString(),
            headers = headers,
            body = bodyBytes,
            timeoutMs = timeoutMs,
        )
    }

    private suspend fun executeJson(request: VenusHttpRequest): JsonObject {
        val response = try {
            transport.execute(request, MAX_RESPONSE_BODY_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: VenusFailure) {
            throw failure
        } catch (failure: Throwable) {
            throw VenusFailure("venus_network", "视觉模型连接失败或超时；未自动重试", cause = failure)
        }
        val limit = if (response.statusCode == 200) MAX_RESPONSE_BODY_BYTES else KtorVenusHttpTransport.ERROR_RESPONSE_LIMIT_BYTES
        if (response.body.size > limit) {
            throw VenusFailure("venus_response_limit", "视觉模型响应超过上限")
        }
        if (response.statusCode != 200) {
            // Never expose upstream response bodies, URLs, or credentials.
            throw VenusFailure(
                "venus_http_${response.statusCode}",
                "视觉模型请求失败（HTTP ${response.statusCode}）；未自动重试",
            )
        }
        val ct = response.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (ct != "application/json") {
            throw VenusFailure("venus_json", "视觉模型返回格式无效")
        }
        val parsed = try {
            JsonValue.parse(String(response.body, Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        }
        return parsed ?: throw VenusFailure("venus_json", "视觉模型返回格式无效")
    }

    public companion object {
        public const val MAX_REQUEST_BODY_BYTES: Int = 16 * 1024 * 1024
        public const val MAX_RESPONSE_BODY_BYTES: Int = 2 * 1024 * 1024

        public fun chatAttempts(baseUrl: URI): List<ChatAttempt> {
            val base = baseUrl.toString().trimEnd('/')
            fun makeUri(raw: String): URI = try {
                URI(raw)
            } catch (_: Exception) {
                throw VenusFailure("venus_configuration", "视觉服务接口地址无效")
            }

            val trimmedPath = (baseUrl.path ?: "").trim('/').lowercase()
            val anthropicRoot = if (base.endsWith("/v1")) base else "$base/v1"
            val anthropicUri = makeUri("$anthropicRoot/messages")

            if (trimmedPath.contains("anthropic")) {
                return listOf(
                    ChatAttempt(ChatProtocol.ANTHROPIC, anthropicUri),
                    ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/chat/completions")),
                )
            }
            if (trimmedPath.isEmpty()) {
                return listOf(
                    ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/v1/chat/completions")),
                    ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/chat/completions")),
                    ChatAttempt(ChatProtocol.ANTHROPIC, anthropicUri),
                )
            }
            if (trimmedPath == "v1" || trimmedPath.endsWith("/v1")) {
                return listOf(
                    ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/chat/completions")),
                    ChatAttempt(ChatProtocol.ANTHROPIC, anthropicUri),
                )
            }
            return listOf(
                ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/chat/completions")),
                ChatAttempt(ChatProtocol.OPENAI, makeUri("$base/v1/chat/completions")),
                ChatAttempt(ChatProtocol.ANTHROPIC, anthropicUri),
            )
        }

        public fun anthropicRequestBody(
            model: String,
            messages: List<JsonObject>,
            maxTokens: Int,
            stopSequences: List<String>,
            disableThinking: Boolean = true,
        ): JsonObject {
            val systemParts = ArrayList<String>()
            val convertedMessages = ArrayList<JsonValue>()

            for (message in messages) {
                val role = (message["role"] as? JsonString)?.value?.lowercase().orEmpty()
                val content = message["content"]
                if (role == "system") {
                    when (content) {
                        is JsonString -> systemParts.add(content.value)
                        is JsonArray -> {
                            val joined = content.values.mapNotNull { item ->
                                val obj = item as? JsonObject ?: return@mapNotNull null
                                if ((obj["type"] as? JsonString)?.value == "text") {
                                    (obj["text"] as? JsonString)?.value
                                } else {
                                    null
                                }
                            }.joinToString("\n")
                            if (joined.isNotEmpty()) systemParts.add(joined)
                        }
                        else -> Unit
                    }
                    continue
                }
                val outRole = if (role == "assistant") "assistant" else "user"
                when (content) {
                    is JsonString -> {
                        convertedMessages.add(
                            JsonObject(
                                linkedMapOf(
                                    "role" to JsonString(outRole),
                                    "content" to content,
                                ),
                            ),
                        )
                    }
                    is JsonArray -> {
                        val outBlocks = ArrayList<JsonValue>()
                        for (item in content.values) {
                            val block = item as? JsonObject ?: continue
                            val type = (block["type"] as? JsonString)?.value.orEmpty()
                            if (type == "text") {
                                val text = (block["text"] as? JsonString)?.value ?: continue
                                outBlocks.add(
                                    JsonObject(
                                        linkedMapOf(
                                            "type" to JsonString("text"),
                                            "text" to JsonString(text),
                                        ),
                                    ),
                                )
                            } else if (type == "image_url") {
                                val imageObj = block["image_url"] as? JsonObject ?: continue
                                val rawUrl = (imageObj["url"] as? JsonString)?.value ?: continue
                                if (rawUrl.startsWith("data:")) {
                                    val comma = rawUrl.indexOf(',')
                                    if (comma > 5) {
                                        val header = rawUrl.substring(5, comma)
                                        val payload = rawUrl.substring(comma + 1)
                                        val parts = header.split(';')
                                        val mediaType = parts.firstOrNull()?.takeIf { it.isNotEmpty() } ?: "image/jpeg"
                                        if ("base64" in parts) {
                                            outBlocks.add(
                                                JsonObject(
                                                    linkedMapOf(
                                                        "type" to JsonString("image"),
                                                        "source" to JsonObject(
                                                            linkedMapOf(
                                                                "type" to JsonString("base64"),
                                                                "media_type" to JsonString(mediaType),
                                                                "data" to JsonString(payload),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        convertedMessages.add(
                            JsonObject(
                                linkedMapOf(
                                    "role" to JsonString(outRole),
                                    "content" to JsonArray(outBlocks),
                                ),
                            ),
                        )
                    }
                    else -> Unit
                }
            }

            val body = LinkedHashMap<String, JsonValue>()
            body["model"] = JsonString(model)
            body["max_tokens"] = JsonNumber(maxTokens.toString())
            body["temperature"] = JsonNumber("0")
            body["messages"] = JsonArray(convertedMessages)
            if (disableThinking) {
                body["thinking"] = JsonObject(linkedMapOf("type" to JsonString("disabled")))
            }
            val systemText = systemParts.joinToString("\n\n")
            if (systemText.isNotEmpty()) {
                body["system"] = JsonString(systemText)
            }
            if (stopSequences.isNotEmpty()) {
                body["stop_sequences"] = JsonArray(stopSequences.map { JsonString(it) })
            }
            return JsonObject(body)
        }

        public fun extractAnthropicText(response: JsonObject): String? {
            val blocks = (response["content"] as? JsonArray)?.values ?: return null
            val texts = blocks.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                if ((obj["type"] as? JsonString)?.value != "text") return@mapNotNull null
                val text = (obj["text"] as? JsonString)?.value ?: return@mapNotNull null
                if (text.isBlank()) null else text
            }
            return if (texts.isEmpty()) null else texts.joinToString("")
        }

        private fun extractOpenAiContent(message: JsonObject): String? = when (val content = message["content"]) {
            is JsonString -> content.value
            is JsonArray -> content.values.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                if ((obj["type"] as? JsonString)?.value == "text") {
                    (obj["text"] as? JsonString)?.value
                } else {
                    null
                }
            }.joinToString("")
            else -> null
        }
    }
}
