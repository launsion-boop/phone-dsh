// SPDX-License-Identifier: MIT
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
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BrowserMcpServerTest {
    private class StubFallback : NativeMcpServing {
        val forwarded = mutableListOf<String>()

        override suspend fun handle(request: NativeMcpRequest): NativeMcpResponse {
            val msg = JsonValue.parse(String(request.body, Charsets.UTF_8)) as JsonObject
            val method = (msg["method"] as JsonString).value
            val id = msg["id"] ?: JsonNumber("1")
            val result: JsonObject = when (method) {
                "initialize" -> JsonObject(mapOf("instructions" to JsonString("Base.")))
                "tools/list" -> JsonObject(
                    mapOf("tools" to JsonArray(listOf(JsonObject(mapOf("name" to JsonString("android_screenshot")))))),
                )
                "tools/call" -> {
                    val name = ((msg["params"] as JsonObject)["name"] as JsonString).value
                    forwarded += name
                    JsonObject(
                        mapOf(
                            "isError" to JsonBool(false),
                            "content" to JsonArray(listOf(JsonObject(mapOf("type" to JsonString("text"), "text" to JsonString("fallback:$name"))))),
                        ),
                    )
                }
                else -> return NativeMcpResponse(202)
            }
            val body = JsonObject(mapOf("jsonrpc" to JsonString("2.0"), "id" to id, "result" to result)).toJsonString()
            return NativeMcpResponse(200, body.toByteArray(Charsets.UTF_8))
        }
    }

    private class FakeDriver : BrowserDriving {
        val navigated = mutableListOf<String>()
        val fetched = mutableListOf<String>()
        val clicked = mutableListOf<String>()
        var filledCount = 0
        val pressed = mutableListOf<String>()
        var selectedCount = 0
        val closedTabs = mutableListOf<String>()
        var activeTabUrl: String = "https://github.com"
        var handoffGate: CompletableDeferred<BrowserUserHandoffResult>? = null
        var cancelCount = 0

        override suspend fun navigate(url: String, tabId: String?, timeoutMs: Int): BrowserActionResult {
            navigated += url
            return BrowserActionResult(tabId ?: "tab-1", url, "Example")
        }

        override suspend fun goBack(tabId: String?) = BrowserActionResult(tabId ?: "tab-1", "https://example.com", "Back")
        override suspend fun goForward(tabId: String?) = BrowserActionResult(tabId ?: "tab-1", "https://example.com", "Fwd")
        override suspend fun reload(tabId: String?) = BrowserActionResult(tabId ?: "tab-1", "https://example.com", "Reload")
        override suspend fun snapshot(tabId: String?, scope: String, maxTextChars: Int, maxElements: Int) =
            BrowserSnapshotResult(
                tabId ?: "tab-1",
                "https://github.com/login",
                "Sign in",
                false,
                false,
                scope,
                true,
                listOf(BrowserElementInfo("@1", "input", "textbox", "text", "Username")),
                "Sign in",
            )

        override suspend fun click(target: String, tabId: String?): BrowserActionResult {
            clicked += target
            return BrowserActionResult(tabId ?: "tab-1", activeTabUrl, "GitHub", "clicked $target")
        }

        override suspend fun fill(target: String?, text: String, clear: Boolean, submit: Boolean, tabId: String?): BrowserActionResult {
            filledCount += 1
            return BrowserActionResult(tabId ?: "tab-1", activeTabUrl, "Sign in", "filled")
        }

        override suspend fun press(key: String, target: String?, tabId: String?): BrowserActionResult {
            pressed += key
            return BrowserActionResult(tabId ?: "tab-1", activeTabUrl, "GitHub", "pressed $key")
        }

        override suspend fun selectOption(target: String, value: String?, label: String?, index: Int?, tabId: String?): BrowserActionResult {
            selectedCount += 1
            return BrowserActionResult(tabId ?: "tab-1", activeTabUrl, "GitHub", "selected")
        }

        override suspend fun scroll(direction: String, amount: Int, selector: String?, tabId: String?) =
            BrowserActionResult(tabId ?: "tab-1", "https://github.com", "GitHub", "scrolled")

        override suspend fun waitFor(selector: String?, urlContains: String?, expression: String?, timeoutMs: Int, tabId: String?) =
            BrowserActionResult(tabId ?: "tab-1", "https://github.com/dashboard", "Dashboard", "ready")

        override suspend fun fetch(url: String, method: String, headers: Map<String, String>, body: String?, timeoutMs: Int, tabId: String?): BrowserFetchResult {
            fetched += url
            return BrowserFetchResult(true, 200, "OK", url, mapOf("content-type" to "application/json"), """{"ok":true}""")
        }

        override suspend fun evaluate(expression: String, tabId: String?) = "42"
        override suspend fun screenshot(tabId: String?) =
            BrowserScreenshotResult(tabId ?: "tab-1", "https://github.com", "GitHub", "image/jpeg", byteArrayOf(-1, -40, -1, -39), 390, 844)

        override suspend fun listTabs() = listOf(BrowserTabSummary("tab-1", activeTabUrl, "Active", true, false))
        override suspend fun newTab(url: String?, activate: Boolean) = BrowserTabSummary("tab-2", url ?: "about:blank", "New", activate, false)
        override suspend fun switchTab(tabId: String) = BrowserTabSummary(tabId, activeTabUrl, "Active", true, false)
        override suspend fun closeTab(tabId: String): List<BrowserTabSummary> {
            closedTabs += tabId
            return listOf(BrowserTabSummary("tab-1", "about:blank", "New", true, false))
        }
        override suspend fun clearData(scope: String) = "cleared $scope"

        override suspend fun handoffToUser(reason: String, url: String?, tabId: String?, timeoutSeconds: Int): BrowserUserHandoffResult {
            val gate = CompletableDeferred<BrowserUserHandoffResult>()
            handoffGate = gate
            return gate.await()
        }

        override suspend fun cancelPendingUserHandoff() {
            cancelCount += 1
            handoffGate?.complete(BrowserUserHandoffResult(BrowserUserHandoffStatus.CANCELLED, "tab-1", "https://github.com", "GitHub"))
        }
    }

    private fun loadUrlPolicyGolden(): JsonObject {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "spec/v1/golden/native-mcp/browser-url-policy.json")
            if (candidate.isFile) {
                return JsonValue.parse(candidate.readText(Charsets.UTF_8)) as JsonObject
            }
            dir = dir.parentFile
        }
        error("Unable to locate spec/v1/golden/native-mcp/browser-url-policy.json from ${System.getProperty("user.dir")}")
    }

    private fun resolveGoldenUrl(item: JsonObject): String {
        (item["url"] as? JsonString)?.value?.let { return it }
        val scheme = (item["scheme"] as JsonString).value
        val authority = (item["authority"] as JsonString).value
        val path = (item["path"] as JsonString).value
        return "$scheme://$authority$path"
    }

    @Test
    fun urlPolicySharedGoldenVectors() {
        val golden = loadUrlPolicyGolden()
        assertEquals("browser-url-policy", (golden["vector"] as JsonString).value)

        val hostCases = (golden["hostCases"] as JsonArray).values
        assertTrue(hostCases.isNotEmpty())
        for (entry in hostCases) {
            val obj = entry as JsonObject
            val name = (obj["name"] as JsonString).value
            val host = (obj["host"] as JsonString).value
            val blocked = (obj["blocked"] as JsonBool).value
            assertEquals("Host policy mismatch for $name ($host)", blocked, BrowserUrlPolicy.isBlockedHost(host))
        }

        val urlCases = (golden["urlCases"] as JsonArray).values
        assertTrue(urlCases.isNotEmpty())
        for (entry in urlCases) {
            val obj = entry as JsonObject
            val name = (obj["name"] as JsonString).value
            val raw = resolveGoldenUrl(obj)
            val allowBlank = (obj["allowAboutBlank"] as JsonBool).value
            val allowed = (obj["allowed"] as JsonBool).value
            if (allowed) {
                BrowserUrlPolicy.validate(raw, allowAboutBlank = allowBlank)
            } else {
                try {
                    BrowserUrlPolicy.validate(raw, allowAboutBlank = allowBlank)
                    fail("Expected blocked URL for $name: $raw")
                } catch (_: BrowserUrlValidationException) {
                    // expected
                }
            }
        }

        val fetchCases = (golden["fetchUrlCases"] as JsonArray).values
        assertTrue(fetchCases.isNotEmpty())
        for (entry in fetchCases) {
            val obj = entry as JsonObject
            val name = (obj["name"] as JsonString).value
            val raw = resolveGoldenUrl(obj)
            val allowed = (obj["allowed"] as JsonBool).value
            if (allowed) {
                BrowserUrlPolicy.validateFetchUrl(raw)
            } else {
                try {
                    BrowserUrlPolicy.validateFetchUrl(raw)
                    fail("Expected blocked fetch URL for $name: $raw")
                } catch (_: BrowserUrlValidationException) {
                    // expected
                }
            }
        }

        assertTrue(BrowserUrlPolicy.isBlockedAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(BrowserUrlPolicy.isBlockedAddress(InetAddress.getByName("[::1]")))
        assertFalse(BrowserUrlPolicy.isBlockedAddress(InetAddress.getByName("[2001:db8::1]")))
    }

    @Test
    fun omnibarSearchEngineAndPasswordFillRefusal() = runBlocking {
        assertEquals("https://github.com", BrowserUrlPolicy.normalizeUserInput("github.com"))
        assertTrue(BrowserUrlPolicy.normalizeUserInput("kotlin webview").startsWith("https://html.duckduckgo.com/html/?q="))
        assertTrue(
            BrowserUrlPolicy.normalizeUserInput("kotlin", BrowserSearchEngine.Wikipedia)
                .startsWith("https://en.wikipedia.org/w/index.php?search="),
        )
        assertEquals(
            "https://search.example.org/?q=hello+world",
            BrowserUrlPolicy.normalizeUserInput("hello world", BrowserSearchEngine.Custom("https://search.example.org/?q={query}")),
        )
        try {
            BrowserUrlPolicy.normalizeUserInput("secret", BrowserSearchEngine.Custom("http://127.0.0.1:8080/?q={query}"))
            fail("Loopback custom search template must be rejected")
        } catch (_: BrowserUrlValidationException) {
            // expected
        }

        val fallback = StubFallback()
        val driver = FakeDriver()
        val server = BrowserMcpServer(fallback, driver)
        for (selector in listOf("input[type=password]", "INPUT[TYPE=\"PASSWORD\"]", "form input[name='pw'][type='password']")) {
            assertTrue(BrowserUrlPolicy.isPasswordTargetSelector(selector))
            val resp = server.handle(
                rpc(
                    20,
                    "tools/call",
                    mapOf(
                        "name" to JsonString("browser_fill"),
                        "arguments" to JsonObject(
                            mapOf(
                                "target" to JsonString(selector),
                                "text" to JsonString("not-a-real-secret"),
                            ),
                        ),
                    ),
                ),
            )
            val json = JsonValue.parse(String(resp.body, Charsets.UTF_8)) as JsonObject
            val result = json["result"] as JsonObject
            assertEquals(JsonBool(true), result["isError"])
            val text = (((result["content"] as JsonArray).values.first() as JsonObject)["text"] as JsonString).value
            assertTrue(text.contains("password_field_blocked"))
            assertTrue(text.contains("browser_handoff"))
        }
        assertFalse(BrowserUrlPolicy.isPasswordTargetSelector("input[type=text]"))

        val script = BrowserAutomationScripts.fill("@1", "abc", clear = true, submit = false)
        assertTrue(script.contains("inputType === 'password'"))
        assertTrue(script.contains("password_field_blocked"))
        assertTrue(script.contains("browser_handoff"))
    }

    @Test
    fun toolsListFallbackFetchScreenshotAndHandoffWork() = runBlocking {
        val fallback = StubFallback()
        val driver = FakeDriver()
        val server = BrowserMcpServer(fallback, driver)

        val listResp = server.handle(rpc(1, "tools/list"))
        val listJson = JsonValue.parse(String(listResp.body, Charsets.UTF_8)) as JsonObject
        val tools = ((listJson["result"] as JsonObject)["tools"] as JsonArray).values
        val names = tools.mapNotNull { ((it as JsonObject)["name"] as? JsonString)?.value }.toSet()
        assertTrue("android_screenshot" in names)
        assertTrue("browser_navigate" in names)
        assertTrue("browser_fetch" in names)
        assertTrue("browser_handoff" in names)
        assertEquals(20, BrowserMcpServer.toolNames.size)

        // Non-browser tool delegates to fallback
        server.handle(rpc(2, "tools/call", mapOf("name" to JsonString("android_screenshot"), "arguments" to JsonObject(emptyMap()))))
        assertEquals(listOf("android_screenshot"), fallback.forwarded)

        // Blocked loopback URL never reaches driver
        val badResp = server.handle(
            rpc(
                3,
                "tools/call",
                mapOf(
                    "name" to JsonString("browser_navigate"),
                    "arguments" to JsonObject(mapOf("url" to JsonString("http://127.0.0.1:9999/mcp/native"))),
                ),
            ),
        )
        val badJson = JsonValue.parse(String(badResp.body, Charsets.UTF_8)) as JsonObject
        assertEquals(JsonBool(true), (badJson["result"] as JsonObject)["isError"])
        assertTrue(driver.navigated.isEmpty())

        // Screenshot returns MCP image block + metadata text
        val shotResp = server.handle(rpc(4, "tools/call", mapOf("name" to JsonString("browser_screenshot"), "arguments" to JsonObject(emptyMap()))))
        val shotJson = JsonValue.parse(String(shotResp.body, Charsets.UTF_8)) as JsonObject
        val content = ((shotJson["result"] as JsonObject)["content"] as JsonArray).values
        assertEquals(2, content.size)
        assertEquals(JsonString("image"), (content[0] as JsonObject)["type"])

        // Handoff blocks until resolved
        val handoffJob = async {
            server.handle(
                rpc(
                    5,
                    "tools/call",
                    mapOf(
                        "name" to JsonString("browser_handoff"),
                        "arguments" to JsonObject(mapOf("reason" to JsonString("请登录 GitHub"))),
                    ),
                ),
            )
        }
        delay(30)
        driver.handoffGate!!.complete(
            BrowserUserHandoffResult(BrowserUserHandoffStatus.COMPLETED, "tab-1", "https://github.com/dashboard", "Dashboard"),
        )
        val handoffResp = handoffJob.await()
        assertTrue(String(handoffResp.body, Charsets.UTF_8).contains("completed"))
    }

    private fun rpc(id: Int, method: String, params: Map<String, JsonValue>? = null): NativeMcpRequest {
        val m = LinkedHashMap<String, JsonValue>()
        m["jsonrpc"] = JsonString("2.0")
        m["id"] = JsonNumber(id.toString())
        m["method"] = JsonString(method)
        if (params != null) m["params"] = JsonObject(params)
        return NativeMcpRequest("POST", emptyMap(), JsonObject(m).toJsonString().toByteArray(Charsets.UTF_8))
    }
}
