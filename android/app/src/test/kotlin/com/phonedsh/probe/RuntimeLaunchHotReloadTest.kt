// Runtime hot-reload & dynamic RuntimeLaunchSnapshot tests (BUG-AND-712).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.view.View
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.dsh.host.ModelRoute
import com.phonedsh.engine.ChannelStatus
import com.phonedsh.engine.DemoEngine
import com.phonedsh.engine.EngineState
import com.phonedsh.engine.HandshakeSummary
import com.phonedsh.gateway.GatewayCredential
import com.phonedsh.gateway.GatewayCredentialProvider
import com.phonedsh.platform.EngineHostState
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeLaunchHotReloadTest {

    private class FakeDemoEngine(val id: String) : DemoEngine {
        val mutableState = MutableStateFlow<EngineState>(EngineHostState.Stopped)
        val mutableChannel = MutableStateFlow(ChannelStatus())
        val mutableHandshake = MutableStateFlow<HandshakeSummary?>(null)
        var starts: Int = 0
        var stops: Int = 0

        override val state: StateFlow<EngineState> = mutableState.asStateFlow()
        override val channel: StateFlow<ChannelStatus> = mutableChannel.asStateFlow()
        override val handshake: StateFlow<HandshakeSummary?> = mutableHandshake.asStateFlow()

        override fun start() {
            starts += 1
            mutableState.value = EngineHostState.Running(origin = "http://127.0.0.1:18080", port = 18080)
        }

        override fun stop() {
            stops += 1
            mutableState.value = EngineHostState.Stopped
        }

        override fun view(): View? = null
    }

    @Test
    fun `workerEnvironment emits PDSH_MODEL_PROVIDER_JSON with full model catalog and zero secrets`() {
        val primary = ProviderRecord(
            id = "anthropic-relay",
            name = "My Relay",
            model = "claude-sonnet-4",
            endpoint = "https://relay.example.test/anthropic",
            reasoningEffort = "high",
            models = listOf(
                ProviderModel(
                    id = "claude-sonnet-4",
                    name = "Claude Sonnet 4",
                    contextWindow = 200_000,
                    maxTokens = 8_192,
                    textInput = true,
                    imageInput = true,
                    reasoningEffort = "max",
                ),
                ProviderModel(
                    id = "claude-haiku-4",
                    name = null,
                    contextWindow = 128_000,
                    maxTokens = 4_096,
                    textInput = true,
                    imageInput = false,
                    reasoningEffort = null,
                ),
            ),
            credentialRef = "provider.anthropic-relay",
        )
        val secondary = ProviderRecord(
            id = "deepseek",
            name = "DeepSeek",
            model = "deepseek-flash",
            endpoint = "https://api.deepseek.com/anthropic",
            models = listOf(ProviderModel(id = "deepseek-flash")),
            credentialRef = "provider.deepseek",
        )
        val snapshot = ProviderSnapshot(profiles = listOf(primary, secondary), selectedId = primary.id)
        val launch = ProbeLaunchConfig.fromValues(
            extraBaseUrl = null,
            storedProfile = primary,
            storedSnapshot = snapshot,
        )

        val rawEnv = requireNotNull(launch.workerEnvironment(modelProxyMounted = true, singleFileLimitBytes = 16_777_216L))
        val env = JsonValue.parse(rawEnv) as JsonObject
        assertNull("mounted proxy omits DEEPSEEK_BASE_URL", env["DEEPSEEK_BASE_URL"])
        assertEquals("claude-sonnet-4", (env["PDSH_MODEL_NAME"] as JsonString).value)
        val providerJsonRaw = (env[ProbeLaunchConfig.MODEL_PROVIDER_JSON_ENV] as JsonString).value
        assertFalse("credentialRef must never leak into PDSH_MODEL_PROVIDER_JSON", providerJsonRaw.contains("credentialRef"))
        assertFalse("key account must never leak into PDSH_MODEL_PROVIDER_JSON", providerJsonRaw.contains("provider.anthropic-relay"))

        val doc = JsonValue.parse(providerJsonRaw) as JsonObject
        assertEquals(1L, (doc["version"] as JsonNumber).asLongOrNull())
        assertEquals("anthropic-relay", (doc["selectedId"] as JsonString).value)
        val providers = (doc["providers"] as JsonArray).values
        assertEquals(2, providers.size)

        val first = providers[0] as JsonObject
        assertEquals("anthropic-relay", (first["id"] as JsonString).value)
        assertEquals("My Relay", (first["displayName"] as JsonString).value)
        assertEquals("https://relay.example.test/anthropic", (first["baseURL"] as JsonString).value)
        assertEquals("claude-sonnet-4", (first["model"] as JsonString).value)
        assertEquals("high", (first["reasoningEffort"] as JsonString).value)
        val models = (first["models"] as JsonArray).values
        assertEquals(2, models.size)
        val m0 = models[0] as JsonObject
        assertEquals("claude-sonnet-4", (m0["id"] as JsonString).value)
        assertEquals("Claude Sonnet 4", (m0["name"] as JsonString).value)
        assertEquals(200_000L, (m0["contextWindow"] as JsonNumber).asLongOrNull())
        assertEquals(8_192L, (m0["maxTokens"] as JsonNumber).asLongOrNull())
        assertEquals(true, (m0["textInput"] as JsonBool).value)
        assertEquals(true, (m0["imageInput"] as JsonBool).value)
        assertEquals("max", (m0["reasoningEffort"] as JsonString).value)
        val m1 = models[1] as JsonObject
        assertNull("optional blank/null name must be omitted", m1["name"])
        assertNull("optional blank/null effort must be omitted", m1["reasoningEffort"])
    }

    @Test
    fun `refresh updates ProbeLaunchConfig and transitions RuntimeLaunchSnapshot from NONE to HOST_EDGE`() {
        val dir = Files.createTempDirectory("pdsh-hot-reload-store").toFile()
        val store = ProviderConfigStore(File(dir, ProviderConfigStore.FILE_NAME)) { }
        val dummyCredential = GatewayCredentialProvider { GatewayCredential.Bearer("sk-test-NOT-A-REAL-KEY-0000") }

        val cold = ProbeLaunchConfig.installExtras(extras = null, debuggable = false, storedSnapshot = null)
        val coldSnapshot = buildRuntimeLaunchSnapshot(
            config = cold,
            singleFileLimitBytes = 16_777_216L,
            credentialProvider = null,
            webSearchSettingsStore = null,
            accountCovers = { false },
            modelKeyState = { ApiKeyState.Absent },
        )
        assertEquals(ModelRoute.NONE, coldSnapshot.modelRoute.route)
        assertNull(coldSnapshot.modelProxy)

        val savedRecord = ProviderRecord(
            id = "custom-1",
            name = "Custom Provider",
            model = "custom-model",
            endpoint = "https://custom.example.test/anthropic",
            reasoningEffort = "low",
            models = listOf(ProviderModel(id = "custom-model", contextWindow = 64_000, maxTokens = 4_096, imageInput = true)),
            credentialRef = "provider.custom-1",
        )
        assertEquals(ProviderWriteOutcome.Saved, store.save(savedRecord, selectAsDefault = true))

        val refreshed = ProbeLaunchConfig.refresh(store)
        assertEquals("custom-1", refreshed.providerProfileId)
        assertEquals("https://custom.example.test/anthropic", refreshed.deepseekBaseUrl)
        assertEquals("custom-model", refreshed.modelName)
        assertEquals(refreshed, ProbeLaunchConfig.active())
        assertEquals(refreshed, ProbeLaunchConfig.state.value)

        val hotSnapshot = buildRuntimeLaunchSnapshot(
            config = refreshed,
            singleFileLimitBytes = 16_777_216L,
            credentialProvider = dummyCredential,
            webSearchSettingsStore = null,
            accountCovers = { false },
            modelKeyState = { ApiKeyState.Valid("sk-test-NOT-A-REAL-KEY-0000") },
        )
        assertEquals(ModelRoute.HOST_EDGE, hotSnapshot.modelRoute.route)
        assertNotNull("hot-reloaded snapshot mounts LoopbackModelProxy", hotSnapshot.modelProxy)
        assertNotEquals(coldSnapshot.workerFingerprint, hotSnapshot.workerFingerprint)

        val env = JsonValue.parse(requireNotNull(hotSnapshot.workerPageParams["env"])) as JsonObject
        assertEquals("host-edge", (env["PDSH_MODEL_ROUTE"] as JsonString).value)
        assertEquals("custom-model", (env["PDSH_MODEL_NAME"] as JsonString).value)
        assertNotNull(env[ProbeLaunchConfig.MODEL_PROVIDER_JSON_ENV])
    }

    @Test
    fun `SwitchableDemoEngine swaps only when stopped and forwards new engine state`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val created = mutableListOf<FakeDemoEngine>()
            val first = FakeDemoEngine("engine-1").also(created::add)
            val switchable = SwitchableDemoEngine(
                scope = scope,
                initial = first,
                rebuildEngine = { FakeDemoEngine("engine-${created.size + 1}").also(created::add) },
            )

            switchable.start()
            assertTrue(switchable.state.value is EngineHostState.Running)
            assertEquals(1, first.starts)

            // Must refuse to swap while running (protects single-WebView invariant).
            switchable.markRebuildPending()
            assertFalse("cannot swap while engine is running", switchable.swapWhenStopped())
            assertEquals(1, created.size)

            // After stop, swap succeeds and next start boots the rebuilt engine.
            switchable.stop()
            assertTrue(switchable.state.value is EngineHostState.Stopped)
            assertTrue(switchable.swapWhenStopped())
            assertEquals(2, created.size)

            switchable.start()
            assertTrue(switchable.state.value is EngineHostState.Running)
            assertEquals(1, created[1].starts)
            assertEquals(1, first.starts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `executeHotReloadTransition keeps pendingConfigRestart and skips start on stop timeout`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val first = FakeDemoEngine("engine-1")
            var rebuilds = 0
            val switchable = SwitchableDemoEngine(
                scope = scope,
                initial = first,
                rebuildEngine = {
                    rebuilds += 1
                    FakeDemoEngine("engine-${rebuilds + 1}")
                },
            )
            switchable.start()
            assertTrue(switchable.state.value is EngineHostState.Running)

            var pendingRestart = false
            var swapCommitted = false
            var startCalled = false
            var stopCalls = 0

            val swapped = executeHotReloadTransition(
                stopHost = { stopCalls += 1 }, // intentionally does NOT transition engine to Stopped
                engine = switchable,
                stopTimeoutMillis = 50L,
                onPendingRestart = { pendingRestart = true },
                onSwapCommitted = { swapCommitted = true },
                onStartAfterSwap = { startCalled = true },
            )

            assertFalse("must return false when stop times out", swapped)
            assertEquals(1, stopCalls)
            assertTrue("pendingConfigRestart must remain true", pendingRestart)
            assertFalse("must not commit swap on timeout", swapCommitted)
            assertFalse("must not fall through to host.start / onWorkerReloaded", startCalled)
            assertEquals("must not rebuild engine while still running", 0, rebuilds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `executeHotReloadTransition swaps and restarts cleanly when engine stops in time`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val created = mutableListOf<FakeDemoEngine>()
            val first = FakeDemoEngine("engine-1").also(created::add)
            val switchable = SwitchableDemoEngine(
                scope = scope,
                initial = first,
                rebuildEngine = { FakeDemoEngine("engine-${created.size + 1}").also(created::add) },
            )
            switchable.start()

            var pendingRestart = true
            var swapCommitted = false
            var startCalled = false

            val swapped = executeHotReloadTransition(
                stopHost = { switchable.stop() },
                engine = switchable,
                stopTimeoutMillis = 500L,
                onPendingRestart = { pendingRestart = true },
                onSwapCommitted = {
                    swapCommitted = true
                    pendingRestart = false
                },
                onStartAfterSwap = {
                    startCalled = true
                    switchable.start()
                },
            )

            assertTrue(swapped)
            assertFalse(pendingRestart)
            assertTrue(swapCommitted)
            assertTrue(startCalled)
            assertEquals(2, created.size)
            assertEquals(1, created[1].starts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `executeHotReloadTransition swaps engine without starting WebView while backgrounded`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val created = mutableListOf<FakeDemoEngine>()
            val first = FakeDemoEngine("engine-1").also(created::add)
            val switchable = SwitchableDemoEngine(
                scope = scope,
                initial = first,
                rebuildEngine = { FakeDemoEngine("engine-${created.size + 1}").also(created::add) },
            )
            switchable.start()
            assertEquals(1, first.starts)

            var swapCommitted = false
            var deferredToForeground = false
            var startCalled = false

            val swapped = executeHotReloadTransition(
                stopHost = { switchable.stop() },
                engine = switchable,
                stopTimeoutMillis = 500L,
                canStartAfterSwap = { false }, // appForeground == false
                onPendingRestart = { },
                onSwapCommitted = { swapCommitted = true },
                onDeferredToForeground = { deferredToForeground = true },
                onStartAfterSwap = {
                    startCalled = true
                    switchable.start()
                },
            )

            assertTrue("swap must commit while stopped in background", swapped)
            assertTrue(swapCommitted)
            assertTrue("background swap must defer start until foreground return", deferredToForeground)
            assertFalse("must never start WebView engine while backgrounded", startCalled)
            assertEquals(2, created.size)
            assertEquals("replacement engine must stay Stopped in background", 0, created[1].starts)
            assertTrue(switchable.state.value is EngineHostState.Stopped)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `buildRuntimeLaunchSnapshot derives directModelOrigin only when modelProxy is false`() {
        val directConfig = ProbeLaunchConfig.fromValues(
            extraBaseUrl = "https://api.deepseek.com/anthropic",
            modelProxy = false,
        )
        val directSnapshot = buildRuntimeLaunchSnapshot(
            config = directConfig,
            singleFileLimitBytes = 16_777_216L,
            credentialProvider = null,
            webSearchSettingsStore = null,
            accountCovers = { false },
            modelKeyState = { ApiKeyState.Absent },
        )
        assertNull(directSnapshot.modelProxy)
        assertEquals("https://api.deepseek.com", directSnapshot.directModelOrigin)

        val proxiedConfig = ProbeLaunchConfig.fromValues(
            extraBaseUrl = "https://api.deepseek.com/anthropic",
            modelProxy = true,
        )
        val proxiedSnapshot = buildRuntimeLaunchSnapshot(
            config = proxiedConfig,
            singleFileLimitBytes = 16_777_216L,
            credentialProvider = GatewayCredentialProvider { GatewayCredential.Bearer("sk-test-0000") },
            webSearchSettingsStore = null,
            accountCovers = { false },
            modelKeyState = { ApiKeyState.Valid("sk-test-0000") },
        )
        assertNotNull(proxiedSnapshot.modelProxy)
        assertNull("proxied mode must not expose directModelOrigin", proxiedSnapshot.directModelOrigin)
    }
}
