// phone-dsh — :loopback tests: BUG-AND-503 default-deny CSP on launch page and worker scripts.
// SPDX-License-Identifier: MIT
//
// Proves the server half of default-deny egress isolation: the launch page
// (`/`, `/index.html`) and served worker scripts (`/worker-entry.js`,
// `/worker-entry.mjs`) carry a `Content-Security-Policy` bound strictly to this
// start's `127.0.0.1:<port>` authority (`http://` + `ws://`), blocking direct
// `fetch("https://...")` to public hosts while preserving WebAssembly, `blob:`
// workers and the `/channel` WebSocket.

package com.phonedsh.loopback

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class LoopbackLaunchCspTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var assets: Path

    @Before
    fun setUp() {
        assets = Fixtures.write(temporary.newFolder("assets").toPath())
    }

    @Test
    fun launchPageAndWorkerScriptsCarryLoopbackOnlyContentSecurityPolicy() = runBlocking {
        LoopbackServer().use { server ->
            val endpoint = server.start(assets)
            val expectedAuthority = "127.0.0.1:${endpoint.port}"
            newClient().use { http ->
                for (path in listOf("/", "/index.html", "/worker-entry.js", "/worker-entry.mjs")) {
                    val response = http.getAsset(endpoint, path)
                    val csp = response.headers["Content-Security-Policy"]
                    assertNotNull("Content-Security-Policy must be set on $path", csp)
                    val policy = csp!!
                    assertTrue("default-src must be 'self' on $path: $policy", policy.contains("default-src 'self'"))
                    assertTrue(
                        "connect-src must bind to $expectedAuthority on $path: $policy",
                        policy.contains("connect-src 'self' http://$expectedAuthority ws://$expectedAuthority"),
                    )
                    assertTrue(
                        "worker-src must permit same-origin and blob workers on $path: $policy",
                        policy.contains("worker-src 'self' blob:"),
                    )
                    assertTrue(
                        "script-src must permit wasm compilation on $path: $policy",
                        policy.contains("'wasm-unsafe-eval'"),
                    )
                    assertTrue("object-src must be 'none' on $path: $policy", policy.contains("object-src 'none'"))
                    assertTrue("frame-src must be 'none' on $path: $policy", policy.contains("frame-src 'none'"))
                    assertFalse("CSP must never permit external https on $path: $policy", policy.contains("https:"))
                    assertFalse("CSP must never permit wildcard sources on $path: $policy", policy.contains("*"))
                    assertFalse("CSP must never echo the launch token on $path", policy.contains(endpoint.token))
                }
            }
        }
    }

    @Test
    fun directModelOriginIsIncludedInConnectSrcWhileOtherExternalOriginsStayBlocked() = runBlocking {
        LoopbackServer(directModelOrigin = "https://api.deepseek.com/anthropic").use { server ->
            val endpoint = server.start(assets)
            val expectedAuthority = "127.0.0.1:${endpoint.port}"
            newClient().use { http ->
                for (path in listOf("/", "/worker-entry.js")) {
                    val response = http.getAsset(endpoint, path)
                    val policy = requireNotNull(response.headers["Content-Security-Policy"])
                    assertTrue(
                        "connect-src must include normalized directModelOrigin on $path: $policy",
                        policy.contains("connect-src 'self' http://$expectedAuthority ws://$expectedAuthority https://api.deepseek.com blob: data:"),
                    )
                    assertFalse("CSP must never permit wildcard sources on $path: $policy", policy.contains("*"))
                    assertFalse("CSP must not include path segment in origin on $path: $policy", policy.contains("/anthropic"))
                }
            }
        }
    }
}
