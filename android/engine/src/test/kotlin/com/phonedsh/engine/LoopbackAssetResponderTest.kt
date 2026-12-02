// phone-dsh — :engine tests: the asset interceptor must not shadow the model edge.
// SPDX-License-Identifier: MIT
//
// Regression for the M2 wiring: the Worker's model client POSTs to `/v1/messages`
// on the same loopback origin, and `shouldInterceptRequest` sees that request
// before the network stack does. Before this rule the responder answered it with
// its own 405 and the `:net` model proxy was never reached (measured on
// emulator-5554: `bundle: POST /v1/messages -> 405`). The interceptor's own job
// is narrower: only a GET/HEAD that maps to a materialized bundle file.

package com.phonedsh.engine

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackAssetResponderTest {
    private val bundleDir = Files.createTempDirectory("pdsh-asset-responder-test").also { dir ->
        Files.write(dir.resolve("boot.js"), "console.log('boot')\n".toByteArray(Charsets.UTF_8))
    }
    private val responder = LoopbackAssetResponder(
        store = WorkerFileStore(bundleDir),
        port = 1234,
        logger = RecordingEngineLogger(),
    )

    @Test
    fun onlyFileReadsAreAnsweredByTheInterceptor() {
        assertTrue(responder.isStaticRead("GET"))
        assertTrue(responder.isStaticRead("HEAD"))
    }

    @Test
    fun theModelClientsPostFallsThroughToTheOrigin() {
        // The model edge is a Ktor route; a 405 produced here never reaches it.
        assertFalse(responder.isStaticRead("POST"))
        assertFalse(responder.isStaticRead("PUT"))
        assertFalse(responder.isStaticRead("OPTIONS"))
        assertFalse(responder.isStaticRead("get"))
        assertFalse(responder.isStaticRead(""))
    }

    /**
     * BUG-AND-503: external URLs (such as `https://api.deepseek.com/models`
     * when no model provider is configured) must be blocked with 403 rather
     * than falling through as `null` to direct public-internet egress.
     */
    @Test
    fun externalSubresourcesAreBlockedInsteadOfFallingThrough() {
        val blocked = listOf(
            "https://api.deepseek.com/models",
            "https://api.deepseek.com/v1/messages",
            "http://example.com/script.js",
            "http://127.0.0.1:9999/v1/models",
            "http://127.0.0.1:1234.evil.test/boot.js",
            "https://127.0.0.1:1234/boot.js",
            "file:///etc/passwd",
            "content://com.android.providers.media.documents/document/1",
            "data:text/javascript,alert(1)",
            "",
            null,
        )
        for (url in blocked) {
            assertFalse("$url must not be allowed", responder.isAllowedOrigin(url))
            assertEquals(
                "$url must be explicitly blocked (403), never fall through",
                LoopbackAssetResponder.SubresourceDecision.BLOCK_EXTERNAL,
                responder.classifyRequest(url, "GET"),
            )
            assertEquals(
                "$url POST must also be explicitly blocked",
                LoopbackAssetResponder.SubresourceDecision.BLOCK_EXTERNAL,
                responder.classifyRequest(url, "POST"),
            )
        }
    }

    @Test
    fun sameOriginStaticAssetsAreServedAndDynamicRoutesReachTheLocalOrigin() {
        assertEquals(
            LoopbackAssetResponder.SubresourceDecision.SERVE_STATIC,
            responder.classifyRequest("http://127.0.0.1:1234/boot.js", "GET"),
        )
        assertEquals(
            LoopbackAssetResponder.SubresourceDecision.SERVE_STATIC,
            responder.classifyRequest("http://127.0.0.1:1234/boot.js?v=1", "HEAD"),
        )
        for ((url, method) in listOf(
            "http://127.0.0.1:1234/" to "GET",
            "http://127.0.0.1:1234/index.html" to "GET",
            "http://127.0.0.1:1234/channel" to "GET",
            "http://127.0.0.1:1234/v1/messages" to "POST",
            "http://127.0.0.1:1234/v1/models" to "GET",
            "http://127.0.0.1:1234/v1/http" to "POST",
            "http://127.0.0.1:1234/mcp/native" to "POST",
            "blob:http://127.0.0.1:1234/9f1c2d3e-4a5b" to "GET",
        )) {
            assertTrue("$url must be allowed", responder.isAllowedOrigin(url))
            assertEquals(
                "$method $url must fall through to local origin",
                LoopbackAssetResponder.SubresourceDecision.ALLOW_TO_ORIGIN,
                responder.classifyRequest(url, method),
            )
        }
    }

    @Test
    fun workerScriptCspConstrainsConnectionsToTheBoundLoopbackOrigin() {
        val csp = LoopbackAssetResponder.contentSecurityPolicyForPort(1234)
        assertTrue(csp.contains("default-src 'self'"))
        assertTrue(csp.contains("connect-src 'self' http://127.0.0.1:1234 ws://127.0.0.1:1234"))
        assertTrue(csp.contains("worker-src 'self' blob:"))
        assertTrue(csp.contains("'wasm-unsafe-eval'"))
        assertFalse("CSP must never allow arbitrary https egress: $csp", csp.contains("https:"))
        assertFalse("CSP must never allow wildcard hosts: $csp", csp.contains("*"))
    }

    @Test
    fun directModelOriginAllowsConfiguredModelEndpointAndStillBlocksArbitraryExternalOrigins() {
        val directResponder = LoopbackAssetResponder(
            store = WorkerFileStore(bundleDir),
            port = 1234,
            logger = RecordingEngineLogger(),
            directModelOrigin = "https://api.deepseek.com",
        )
        assertTrue(directResponder.isAllowedOrigin("https://api.deepseek.com/anthropic/v1/messages", isForMainFrame = false))
        assertFalse(
            "main-frame request to directModelOrigin must never be allowed",
            directResponder.isAllowedOrigin("https://api.deepseek.com/anthropic/v1/messages", isForMainFrame = true),
        )
        assertEquals(
            LoopbackAssetResponder.SubresourceDecision.BLOCK_EXTERNAL,
            directResponder.classifyRequest("https://api.deepseek.com/anthropic/v1/messages", "GET", isForMainFrame = true),
        )
        assertEquals(
            LoopbackAssetResponder.SubresourceDecision.ALLOW_TO_ORIGIN,
            directResponder.classifyRequest("https://api.deepseek.com/anthropic/v1/messages", "POST"),
        )
        assertEquals(
            LoopbackAssetResponder.SubresourceDecision.ALLOW_TO_ORIGIN,
            directResponder.classifyRequest("https://api.deepseek.com/v1/models", "GET"),
        )

        val stillBlocked = listOf(
            "https://evil.example.com/exfil",
            "https://api.deepseek.com.evil.test/v1/messages",
            "http://api.deepseek.com/v1/messages",
            "https://api.deepseek.com:8443/v1/messages",
            "http://127.0.0.1:9999/v1/messages",
        )
        for (url in stillBlocked) {
            assertFalse("$url must remain blocked", directResponder.isAllowedOrigin(url))
            assertEquals(
                LoopbackAssetResponder.SubresourceDecision.BLOCK_EXTERNAL,
                directResponder.classifyRequest(url, "POST"),
            )
        }

        val csp = LoopbackAssetResponder.contentSecurityPolicyForPort(1234, "https://api.deepseek.com")
        assertTrue(
            "connect-src must include directModelOrigin: $csp",
            csp.contains("connect-src 'self' http://127.0.0.1:1234 ws://127.0.0.1:1234 https://api.deepseek.com blob: data:"),
        )
        assertFalse("CSP must never permit wildcard hosts: $csp", csp.contains("*"))
    }
}
