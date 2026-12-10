// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.browser: NativeMcpServing wrapper for the 20 built-in browser_* tools.
package com.phonedsh.browser

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.loopback.NativeMcpRequest
import com.phonedsh.loopback.NativeMcpResponse
import com.phonedsh.loopback.NativeMcpServing
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public class BrowserMcpServer(
    private val fallback: NativeMcpServing,
    private val driver: BrowserDriving,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : NativeMcpServing {

    private class ActiveCall(
        val rpcId: JsonValue,
        val work: Deferred<JsonValue>,
    )

    private val mutex = Mutex()

    @Volatile
    private var active: ActiveCall? = null

    override suspend fun cancelPendingOperations() {
        val current = mutex.withLock { active }
        current?.work?.cancel()
        driver.cancelPendingUserHandoff()
        fallback.cancelPendingOperations()
    }

    override suspend fun handle(request: NativeMcpRequest): NativeMcpResponse {
        if (request.method != "POST" || request.body.size > MAX_REQUEST_BYTES) {
            return fallback.handle(request)
        }
        val message = try {
            JsonValue.parse(String(request.body, Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return fallback.handle(request)

        val method = (message["method"] as? JsonString)?.value
        if (message["jsonrpc"] != JsonString("2.0") || method == null) {
            return fallback.handle(request)
        }
        val params = message["params"] as? JsonObject

        if (method == "notifications/cancelled" && message["id"] == null) {
            val matched = mutex.withLock {
                val cur = active
                if (cur != null && params?.get("requestId") == cur.rpcId) {
                    cur.work.cancel()
                    true
                } else {
                    false
                }
            }
            if (matched) {
                driver.cancelPendingUserHandoff()
                return NativeMcpResponse(202)
            }
            return fallback.handle(request)
        }

        if (method == "initialize" || method == "tools/list") {
            val base = fallback.handle(request)
            val root = try {
                JsonValue.parse(String(base.body, Charsets.UTF_8)) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return base
            val result = root["result"] as? JsonObject ?: return base
            val updatedResult = LinkedHashMap(result.members)
            if (method == "tools/list") {
                val existing = (result["tools"] as? JsonArray)?.values ?: return base
                updatedResult["tools"] = JsonArray(existing + toolDescriptors)
            } else {
                val existing = (result["instructions"] as? JsonString)?.value.orEmpty()
                val joined = if (existing.isEmpty()) INSTRUCTIONS else "$existing $INSTRUCTIONS"
                updatedResult["instructions"] = JsonString(joined)
            }
            val updatedRoot = LinkedHashMap(root.members)
            updatedRoot["result"] = JsonObject(updatedResult)
            return NativeMcpResponse(base.status, JsonObject(updatedRoot).toJsonString().toByteArray(Charsets.UTF_8))
        }

        val toolName = (params?.get("name") as? JsonString)?.value
        if (method != "tools/call" || toolName == null || toolName !in toolNames) {
            return fallback.handle(request)
        }
        val id = message["id"] ?: return NativeMcpResponse(202)
        val arguments = (params["arguments"] as? JsonObject)?.members.orEmpty()

        val work = mutex.withLock {
            if (active != null) return jsonRpcResponse(id, errorResult("busy", "内置浏览器正在执行上一个操作，请稍后重试。"))
            val deferred = scope.async(start = CoroutineStart.LAZY) {
                dispatch(toolName, arguments)
            }
            active = ActiveCall(id, deferred)
            deferred
        }
        return try {
            val outcome = work.await()
            jsonRpcResponse(id, outcome)
        } finally {
            mutex.withLock {
                if (active?.work === work) active = null
            }
        }
    }

    private suspend fun dispatch(tool: String, args: Map<String, JsonValue>): JsonValue {
        return try {
            when (tool) {
                "browser_navigate" -> {
                    val rawUrl = args.str("url")
                        ?: return errorResult("invalid_arguments", "browser_navigate 需要字符串参数 url。")
                    val url = BrowserUrlPolicy.validate(rawUrl, allowAboutBlank = false)
                    val timeoutMs = (args.int("timeoutMs") ?: 25_000).coerceIn(1_000, 60_000)
                    jsonTextResult(driver.navigate(url, args.str("tabId"), timeoutMs).toJson())
                }
                "browser_back" -> jsonTextResult(driver.goBack(args.str("tabId")).toJson())
                "browser_forward" -> jsonTextResult(driver.goForward(args.str("tabId")).toJson())
                "browser_reload" -> jsonTextResult(driver.reload(args.str("tabId")).toJson())
                "browser_snapshot" -> {
                    val scopeVal = (args.str("scope") ?: "viewport").lowercase()
                    if (scopeVal != "viewport" && scopeVal != "full_page") {
                        return errorResult("invalid_arguments", "scope 必须是 viewport 或 full_page。")
                    }
                    val maxText = (args.int("maxTextChars") ?: 8_000).coerceIn(200, 32_000)
                    val maxEls = (args.int("maxElements") ?: 80).coerceIn(1, 200)
                    jsonTextResult(driver.snapshot(args.str("tabId"), scopeVal, maxText, maxEls).toJson())
                }
                "browser_click" -> {
                    val target = firstNonBlank(args.str("target"), args.str("ref"), args.str("selector"))
                        ?: return errorResult("invalid_arguments", "browser_click 需要 target（如 @3、text=登录 或 CSS selector）。")
                    jsonTextResult(driver.click(target, args.str("tabId")).toJson())
                }
                "browser_fill" -> {
                    val text = args.str("text")
                        ?: return errorResult("invalid_arguments", "browser_fill 需要字符串参数 text。")
                    val target = firstNonBlank(args.str("target"), args.str("ref"), args.str("selector"))
                    if (BrowserUrlPolicy.isPasswordTargetSelector(target)) {
                        return errorResult(
                            BrowserAutomationScripts.PASSWORD_BLOCKED_ERROR_CODE,
                            BrowserAutomationScripts.PASSWORD_BLOCKED_MESSAGE,
                        )
                    }
                    val clear = args.bool("clear") ?: true
                    val submit = args.bool("submit") ?: false
                    jsonTextResult(driver.fill(target, text, clear, submit, args.str("tabId")).toJson())
                }
                "browser_press" -> {
                    val key = args.str("key")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return errorResult("invalid_arguments", "browser_press 需要 key。")
                    val target = firstNonBlank(args.str("target"), args.str("ref"), args.str("selector"))
                    jsonTextResult(driver.press(key, target, args.str("tabId")).toJson())
                }
                "browser_select_option" -> {
                    val target = firstNonBlank(args.str("target"), args.str("ref"), args.str("selector"))
                        ?: return errorResult("invalid_arguments", "browser_select_option 需要 target。")
                    val value = args.str("value")
                    val label = args.str("label")
                    val index = args.int("index")
                    if (value == null && label == null && index == null) {
                        return errorResult("invalid_arguments", "browser_select_option 需要 value、label 或 index 之一。")
                    }
                    jsonTextResult(driver.selectOption(target, value, label, index, args.str("tabId")).toJson())
                }
                "browser_scroll" -> {
                    val dir = (args.str("direction") ?: "down").lowercase()
                    if (dir !in setOf("up", "down", "top", "bottom")) {
                        return errorResult("invalid_arguments", "direction 必须是 up / down / top / bottom。")
                    }
                    val amount = (args.int("amount") ?: 600).coerceIn(50, 5_000)
                    jsonTextResult(driver.scroll(dir, amount, args.str("selector"), args.str("tabId")).toJson())
                }
                "browser_wait_for" -> {
                    val sel = args.str("selector")?.trim()?.takeIf { it.isNotEmpty() }
                    val urlSub = args.str("urlContains")?.trim()?.takeIf { it.isNotEmpty() }
                    val expr = args.str("expression")?.trim()?.takeIf { it.isNotEmpty() }
                    val timeoutMs = (args.int("timeoutMs") ?: 10_000).coerceIn(200, 30_000)
                    jsonTextResult(driver.waitFor(sel, urlSub, expr, timeoutMs, args.str("tabId")).toJson())
                }
                "browser_fetch" -> {
                    val rawUrl = args.str("url")
                        ?: return errorResult("invalid_arguments", "browser_fetch 需要 url。")
                    val validUrl = BrowserUrlPolicy.validateFetchUrl(rawUrl)
                    val methodVal = (args.str("method") ?: "GET").uppercase()
                    val hdrs = LinkedHashMap<String, String>()
                    (args["headers"] as? JsonObject)?.members?.forEach { (k, v) ->
                        (v as? JsonString)?.value?.let { hdrs[k] = it }
                    }
                    val body = args.str("body")
                    val timeoutMs = (args.int("timeoutMs") ?: 15_000).coerceIn(1_000, 30_000)
                    jsonTextResult(driver.fetch(validUrl, methodVal, hdrs, body, timeoutMs, args.str("tabId")).toJson())
                }
                "browser_eval" -> {
                    val expr = args.str("expression")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return errorResult("invalid_arguments", "browser_eval 需要非空 expression。")
                    val out = driver.evaluate(expr, args.str("tabId"))
                    jsonTextResult(JsonObject(mapOf("ok" to JsonBool(true), "result" to JsonString(out))))
                }
                "browser_screenshot" -> {
                    val shot = driver.screenshot(args.str("tabId"))
                    val meta = JsonObject(
                        mapOf(
                            "tabId" to JsonString(shot.tabId),
                            "url" to JsonString(shot.url),
                            "title" to JsonString(shot.title),
                            "width" to JsonNumber(shot.width.toString()),
                            "height" to JsonNumber(shot.height.toString()),
                        ),
                    ).toJsonString()
                    JsonObject(
                        mapOf(
                            "isError" to JsonBool(false),
                            "content" to JsonArray(
                                listOf(
                                    JsonObject(
                                        mapOf(
                                            "type" to JsonString("image"),
                                            "mimeType" to JsonString(shot.mimeType),
                                            "data" to JsonString(Base64.getEncoder().encodeToString(shot.data)),
                                        ),
                                    ),
                                    JsonObject(
                                        mapOf(
                                            "type" to JsonString("text"),
                                            "text" to JsonString(meta),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                "browser_tabs" -> {
                    val tabs = driver.listTabs()
                    jsonTextResult(JsonObject(mapOf("tabs" to JsonArray(tabs.map { it.toJson() }))))
                }
                "browser_new_tab" -> {
                    val rawUrl = args.str("url")?.trim()?.takeIf { it.isNotEmpty() }
                    val validUrl = rawUrl?.let { BrowserUrlPolicy.validate(it, allowAboutBlank = true) }
                    val activate = args.bool("activate") ?: true
                    jsonTextResult(driver.newTab(validUrl, activate).toJson())
                }
                "browser_switch_tab" -> {
                    val tabId = args.str("tabId")?.takeIf { it.isNotEmpty() }
                        ?: return errorResult("invalid_arguments", "browser_switch_tab 需要 tabId。")
                    jsonTextResult(driver.switchTab(tabId).toJson())
                }
                "browser_close_tab" -> {
                    val tabId = args.str("tabId")?.takeIf { it.isNotEmpty() }
                        ?: return errorResult("invalid_arguments", "browser_close_tab 需要 tabId。")
                    val tabs = driver.closeTab(tabId)
                    jsonTextResult(JsonObject(mapOf("tabs" to JsonArray(tabs.map { it.toJson() }))))
                }
                "browser_clear_data" -> {
                    val scopeVal = (args.str("scope") ?: "all").lowercase()
                    if (scopeVal != "all" && scopeVal != "cookies") {
                        return errorResult("invalid_arguments", "scope 必须是 all 或 cookies。")
                    }
                    val detail = driver.clearData(scopeVal)
                    jsonTextResult(JsonObject(mapOf("ok" to JsonBool(true), "detail" to JsonString(detail))))
                }
                "browser_handoff" -> {
                    val reason = args.str("reason")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return errorResult("invalid_arguments", "browser_handoff 需要非空 reason。")
                    val rawUrl = args.str("url")?.trim()?.takeIf { it.isNotEmpty() }
                    val validUrl = rawUrl?.let { BrowserUrlPolicy.validate(it, allowAboutBlank = false) }
                    val timeoutSeconds = (args.int("timeoutSeconds") ?: 300).coerceIn(15, 600)
                    jsonTextResult(driver.handoffToUser(reason.take(300), validUrl, args.str("tabId"), timeoutSeconds).toJson())
                }
                else -> errorResult("unknown_tool", "未知的浏览器工具：$tool")
            }
        } catch (_: CancellationException) {
            errorResult("cancelled", "浏览器操作已取消。")
        } catch (err: BrowserUrlValidationException) {
            errorResult(err.code, err.message)
        } catch (err: BrowserDriverException) {
            errorResult(err.code, err.message)
        } catch (err: Exception) {
            errorResult("browser_error", err.message ?: "浏览器操作失败。")
        }
    }

    private fun Map<String, JsonValue>.str(key: String): String? = (this[key] as? JsonString)?.value
    private fun Map<String, JsonValue>.bool(key: String): Boolean? = (this[key] as? JsonBool)?.value
    private fun Map<String, JsonValue>.int(key: String): Int? {
        val raw = (this[key] as? JsonNumber)?.raw ?: return null
        val n = raw.toDoubleOrNull() ?: return null
        return if (n.isFinite()) n.toInt() else null
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun jsonRpcResponse(id: JsonValue, result: JsonValue): NativeMcpResponse {
        val payload = JsonObject(
            mapOf(
                "jsonrpc" to JsonString("2.0"),
                "id" to id,
                "result" to result,
            ),
        ).toJsonString()
        return NativeMcpResponse(200, payload.toByteArray(Charsets.UTF_8))
    }

    private fun jsonTextResult(payload: JsonValue, isError: Boolean = false): JsonValue = JsonObject(
        mapOf(
            "isError" to JsonBool(isError),
            "content" to JsonArray(
                listOf(
                    JsonObject(
                        mapOf(
                            "type" to JsonString("text"),
                            "text" to JsonString(payload.toJsonString()),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun errorResult(code: String, message: String): JsonValue = jsonTextResult(
        JsonObject(mapOf("status" to JsonString(code), "error" to JsonString(message))),
        isError = true,
    )

    public companion object {
        private const val MAX_REQUEST_BYTES: Int = 65_536
        public const val INSTRUCTIONS: String = BrowserToolCatalog.INSTRUCTIONS
        public val toolDescriptors: List<JsonObject> = BrowserToolCatalog.toolDescriptors
        public val toolNames: Set<String> = BrowserToolCatalog.toolNames
    }
}
