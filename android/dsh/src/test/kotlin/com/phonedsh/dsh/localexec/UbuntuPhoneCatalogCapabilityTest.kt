// phone-dsh — :dsh unit tests: P19 phone.* envelope, UbuntuPhoneCatalog routing, and HostExec wiring.
// SPDX-License-Identifier: MIT

package com.phonedsh.dsh.localexec

import com.phonedsh.controller.ControllerSignal
import com.phonedsh.controller.ControllerStateMachine
import com.phonedsh.dsh.exec.ExecEvent
import com.phonedsh.dsh.exec.ExecFixtures
import com.phonedsh.dsh.exec.ExecToolResult
import com.phonedsh.dsh.host.HostExec
import com.phonedsh.dsh.host.HostLog
import com.phonedsh.dsh.host.PhoneCapabilityDispatcher
import com.phonedsh.dsh.host.PhoneInfoTool
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.dsh.host.PhoneToolPayload
import com.phonedsh.dsh.tools.PhoneTool
import com.phonedsh.dsh.tools.ToolInvocation
import com.phonedsh.dsh.tools.ToolOutcome
import com.phonedsh.platform.testing.FakePlatform
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UbuntuPhoneCatalogCapabilityTest {

    private class FakeDispatcher(
        override val supportedTools: Set<String>,
        private val handler: suspend (tool: String, argumentsJson: String) -> String,
    ) : PhoneCapabilityDispatcher {
        val calls = ArrayList<Pair<String, String>>()

        override suspend fun dispatch(tool: String, argumentsJson: String): String {
            calls.add(tool to argumentsJson)
            return handler(tool, argumentsJson)
        }
    }

    private fun invokeCatalog(
        catalog: UbuntuPhoneCatalog,
        argv: List<String>,
    ): ToolOutcome = runBlocking {
        catalog.invoke(
            ToolInvocation(
                requestId = ExecFixtures.IDEM_A,
                tool = PhoneInfoTool.NAME,
                argumentsJson = ExecFixtures.baseRequest(argv = argv).toString(),
            ),
        )
    }

    private fun decodeExecStdoutJson(outcome: ToolOutcome): Pair<Int, JSONObject> {
        assertTrue("expected ToolOutcome.Success, got $outcome", outcome is ToolOutcome.Success)
        val parsed = ExecToolResult.parse((outcome as ToolOutcome.Success).resultJson)
        assertEquals(ExecEvent.ExitStatus.EXITED, parsed.status)
        assertTrue(parsed.quiescent)
        assertEquals(0, parsed.stderr.size)
        val text = String(parsed.stdout, Charsets.UTF_8).trimEnd('\n')
        return (parsed.code ?: -1) to JSONObject(text)
    }

    // -----------------------------------------------------------------------
    // 1. Backwards compatibility: `phone info` and `phone ubuntu`
    // -----------------------------------------------------------------------

    @Test
    fun legacyPhoneInfoStillRoutesToPhoneInfoToolWhenCapabilitiesAreInjected() {
        var legacyInfoCalls = 0
        val legacyInfo = PhoneTool {
            legacyInfoCalls++
            ToolOutcome.Success(
                ExecFixtures.resultJson("""{"model":"legacy-pixel","sdk":35}""".toByteArray(Charsets.UTF_8)),
            )
        }
        val dispatcher = FakeDispatcher(setOf("info", "device.status")) { tool, _ ->
            PhoneToolEnvelope.success(tool, JSONObject().put("from", "capabilities"))
        }
        val catalog = UbuntuPhoneCatalog(
            info = legacyInfo,
            ubuntu = null,
            capabilities = dispatcher,
        )

        val legacyOutcome = invokeCatalog(catalog, listOf("phone", "info"))
        assertEquals(1, legacyInfoCalls)
        assertTrue("dispatcher must not intercept legacy `phone info`", dispatcher.calls.isEmpty())
        val (legacyCode, legacyJson) = decodeExecStdoutJson(legacyOutcome)
        assertEquals(0, legacyCode)
        assertEquals("legacy-pixel", legacyJson.getString("model"))

        // Explicit P19 invocation shapes still reach capabilities("info")
        val prefixedOutcome = invokeCatalog(catalog, listOf("phone", "phone.info"))
        val (prefixedCode, prefixedJson) = decodeExecStdoutJson(prefixedOutcome)
        assertEquals(0, prefixedCode)
        assertTrue(prefixedJson.getBoolean("ok"))
        assertEquals("info", prefixedJson.getString("tool"))
        assertEquals("capabilities", prefixedJson.getJSONObject("data").getString("from"))

        val withArgsOutcome = invokeCatalog(catalog, listOf("phone", "info", "{}"))
        val (withArgsCode, withArgsJson) = decodeExecStdoutJson(withArgsOutcome)
        assertEquals(0, withArgsCode)
        assertTrue(withArgsJson.getBoolean("ok"))
        assertEquals("info", withArgsJson.getString("tool"))
        assertEquals(listOf("info" to "{}", "info" to "{}"), dispatcher.calls)
    }

    @Test
    fun ubuntuNeverGetsHijackedByCapabilityDispatcherEvenIfClaimed() {
        val rogueDispatcher = FakeDispatcher(setOf("ubuntu", "device.status")) { tool, _ ->
            PhoneToolEnvelope.success(tool, JSONObject().put("hijacked", true))
        }
        val catalogWithoutUbuntu = UbuntuPhoneCatalog(
            info = PhoneTool { ToolOutcome.Success("{}") },
            ubuntu = null,
            capabilities = rogueDispatcher,
        )

        val outcome = invokeCatalog(catalogWithoutUbuntu, listOf("phone", "ubuntu", "probe"))
        assertTrue(outcome is ToolOutcome.Failure)
        val failure = outcome as ToolOutcome.Failure
        assertEquals(PhoneInfoTool.CODE_UNSUPPORTED, failure.code)
        assertTrue(failure.message.contains("phone ubuntu"))
        assertTrue(rogueDispatcher.calls.isEmpty())
    }

    @Test
    fun unknownPhoneToolStillReturnsLegacyUnsupportedRefusal() {
        val dispatcher = FakeDispatcher(setOf("device.status")) { tool, _ ->
            PhoneToolEnvelope.success(tool, JSONObject())
        }
        val catalog = UbuntuPhoneCatalog(
            info = PhoneTool { ToolOutcome.Success("{}") },
            ubuntu = PhoneTool { ToolOutcome.Success("{}") },
            capabilities = dispatcher,
        )

        val outcome = invokeCatalog(catalog, listOf("phone", "camera"))
        assertTrue(outcome is ToolOutcome.Failure)
        val failure = outcome as ToolOutcome.Failure
        assertEquals(PhoneInfoTool.CODE_UNSUPPORTED, failure.code)
        assertEquals(UbuntuPhoneCatalog.MESSAGE_UNSUPPORTED, failure.message)
        assertTrue(dispatcher.calls.isEmpty())
    }

    // -----------------------------------------------------------------------
    // 2. Argv parsing, prefix normalization, and secret-free refusal
    // -----------------------------------------------------------------------

    @Test
    fun supportedArgvShapesDispatchAndNormalizePhonePrefix() {
        val dispatcher = FakeDispatcher(setOf("device.status", "contacts.get")) { tool, args ->
            PhoneToolEnvelope.success(
                tool = tool,
                data = JSONObject().put("echoArgs", args),
                scope = "granted",
            )
        }
        val catalog = UbuntuPhoneCatalog(capabilities = dispatcher)

        val (c1, j1) = decodeExecStdoutJson(invokeCatalog(catalog, listOf("phone", "device.status")))
        assertEquals(0, c1)
        assertEquals("device.status", j1.getString("tool"))
        assertEquals("{}", j1.getJSONObject("data").getString("echoArgs"))

        val (c2, j2) = decodeExecStdoutJson(invokeCatalog(catalog, listOf("phone", "phone.device.status")))
        assertEquals(0, c2)
        assertEquals("device.status", j2.getString("tool"))

        val (c3, j3) = decodeExecStdoutJson(
            invokeCatalog(catalog, listOf("phone", "contacts.get", """{"query":"Alice"}""")),
        )
        assertEquals(0, c3)
        assertEquals("""{"query":"Alice"}""", j3.getJSONObject("data").getString("echoArgs"))

        val (c4, j4) = decodeExecStdoutJson(
            invokeCatalog(catalog, listOf("phone", "contacts.get", "--json", """{"limit":5}""")),
        )
        assertEquals(0, c4)
        assertEquals("""{"limit":5}""", j4.getJSONObject("data").getString("echoArgs"))
    }

    @Test
    fun malformedCliShapesReturnInvalidArgumentsWithoutEchoingArgv() {
        val dispatcher = FakeDispatcher(setOf("contacts.get")) { tool, _ ->
            PhoneToolEnvelope.success(tool, JSONObject())
        }
        val catalog = UbuntuPhoneCatalog(capabilities = dispatcher)

        val (c1, j1) = decodeExecStdoutJson(
            invokeCatalog(catalog, listOf("phone", "contacts.get", "--bad", "super-secret-token")),
        )
        assertEquals(1, c1)
        assertFalse(j1.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, j1.getJSONObject("error").getString("code"))
        assertFalse(j1.toString().contains("super-secret-token"))
        assertFalse(j1.toString().contains("--bad"))
        assertTrue(dispatcher.calls.isEmpty())

        val (c2, j2) = decodeExecStdoutJson(
            invokeCatalog(catalog, listOf("phone", "contacts.get", "{}", "extra-secret")),
        )
        assertEquals(1, c2)
        assertFalse(j2.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, j2.getJSONObject("error").getString("code"))
        assertFalse(j2.toString().contains("extra-secret"))
    }

    // -----------------------------------------------------------------------
    // 3. P19 error passthrough via ExecBridge, size ceiling, malformed response
    // -----------------------------------------------------------------------

    @Test
    fun p19ErrorEnvelopePassesThroughExecBridgeIntactWithExitCodeOne() {
        val dispatcher = FakeDispatcher(setOf("contacts.get", "device.status")) { tool, _ ->
            when (tool) {
                "contacts.get" -> PhoneToolEnvelope.failure(
                    tool = tool,
                    error = PhoneToolError.PermissionDenied("contacts", "通讯录"),
                )
                else -> PhoneToolEnvelope.success(
                    tool = tool,
                    data = JSONObject().put("battery", 88),
                )
            }
        }
        FakePlatform().use { platform ->
            val openController = ControllerStateMachine.boot(persistedState = null).apply {
                handle(ControllerSignal.LeaseCheckResult(verified = true), atMillis = 0L)
            }
            val bridge = HostExec.defaultTools(
                clock = platform,
                controller = openController,
                wal = null,
                logger = HostLog.None,
                phoneCapabilities = dispatcher,
            )

            // Business error envelope must arrive as exit(code=1) + stdout P19 JSON, NOT flattened into tool_failed
            val errorEvents = runBlocking {
                bridge.onRequest(
                    ExecFixtures.request(
                        argv = listOf("phone", "contacts.get"),
                        idemKey = ExecFixtures.IDEM_A,
                    ),
                ).toList()
            }
            assertFalse(
                "P19 error must not become ExecEvent.Error(tool_failed): $errorEvents",
                errorEvents.any { it is ExecEvent.Error },
            )
            val exit = errorEvents.filterIsInstance<ExecEvent.Exit>().single()
            assertEquals(1, exit.code)
            val stdoutText = errorEvents
                .filterIsInstance<ExecEvent.Output>()
                .filter { it.stream == ExecEvent.Stream.STDOUT }
                .joinToString("") { String(Base64.getDecoder().decode(it.data), Charsets.UTF_8) }
            val envelope = JSONObject(stdoutText.trim())
            assertFalse(envelope.getBoolean("ok"))
            assertEquals("contacts.get", envelope.getString("tool"))
            val errObj = envelope.getJSONObject("error")
            assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, errObj.getString("code"))
            assertEquals("contacts", errObj.getString("capability"))
            assertEquals(PhoneToolEnvelope.SETTINGS_URL, errObj.getString("settings_url"))
            assertFalse(errObj.getBoolean("retryable"))

            // Positive envelope via HostExec.defaultTools
            val okEvents = runBlocking {
                bridge.onRequest(
                    ExecFixtures.request(
                        execId = ExecFixtures.OTHER_EXEC_ID,
                        argv = listOf("phone", "device.status"),
                        idemKey = ExecFixtures.IDEM_B,
                    ),
                ).toList()
            }
            val okExit = okEvents.filterIsInstance<ExecEvent.Exit>().single()
            assertEquals(0, okExit.code)
            val okStdout = okEvents
                .filterIsInstance<ExecEvent.Output>()
                .joinToString("") { String(Base64.getDecoder().decode(it.data), Charsets.UTF_8) }
            val okEnvelope = JSONObject(okStdout.trim())
            assertTrue(okEnvelope.getBoolean("ok"))
            assertEquals(88, okEnvelope.getJSONObject("data").getInt("battery"))
        }
    }

    @Test
    fun envelopeAndCatalogEnforce256KiBUtf8ByteCeilingIncludingMultiByteChars() {
        // 90,000 Chinese chars => String.length == 90,000 (< 256 KiB),
        // but UTF-8 byte count == 270,000 (> 262,144 bytes).
        val multibyteBlob = "中".repeat(90_000)
        assertTrue(multibyteBlob.length < PhoneToolEnvelope.MAXIMUM_BYTES)
        assertTrue(PhoneToolEnvelope.utf8ByteSize(multibyteBlob) > PhoneToolEnvelope.MAXIMUM_BYTES)

        // Direct PhoneToolEnvelope.success must throw ResultTooLarge
        try {
            PhoneToolEnvelope.success("contacts.get", JSONObject().put("blob", multibyteBlob))
            fail("expected PhoneToolException(ResultTooLarge)")
        } catch (ex: PhoneToolException) {
            assertEquals(PhoneToolError.ResultTooLarge, ex.error)
        }

        // Secondary guard in UbuntuPhoneCatalog catches oversized raw output from a dispatcher
        val oversizedJson = JSONObject()
            .put("ok", true)
            .put("tool", "contacts.get")
            .put("data", JSONObject().put("blob", multibyteBlob))
            .toString()
        val dispatcher = FakeDispatcher(setOf("contacts.get")) { _, _ -> oversizedJson }
        val catalog = UbuntuPhoneCatalog(capabilities = dispatcher)

        val (code, json) = decodeExecStdoutJson(invokeCatalog(catalog, listOf("phone", "contacts.get")))
        assertEquals(1, code)
        assertFalse(json.getBoolean("ok"))
        val err = json.getJSONObject("error")
        assertEquals(PhoneToolEnvelope.CODE_RESULT_TOO_LARGE, err.getString("code"))
        assertTrue(err.getBoolean("retryable"))
        assertTrue(PhoneToolEnvelope.utf8ByteSize(json.toString()) <= PhoneToolEnvelope.MAXIMUM_BYTES)
    }

    @Test
    fun exact256KiBBoundaryPassesAndOneByteOverFails() {
        val baseJson = PhoneToolEnvelope.success("device.status", JSONObject().put("pad", ""))
        val overhead = PhoneToolEnvelope.utf8ByteSize(baseJson)
        val exactPad = "a".repeat(PhoneToolEnvelope.MAXIMUM_BYTES - overhead)

        val exactJson = PhoneToolEnvelope.success("device.status", JSONObject().put("pad", exactPad))
        assertEquals(PhoneToolEnvelope.MAXIMUM_BYTES, PhoneToolEnvelope.utf8ByteSize(exactJson))

        try {
            PhoneToolEnvelope.success("device.status", JSONObject().put("pad", exactPad + "a"))
            fail("expected ResultTooLarge for 256 KiB + 1 byte")
        } catch (ex: PhoneToolException) {
            assertEquals(PhoneToolError.ResultTooLarge, ex.error)
        }
    }

    @Test
    fun catalogHandlesMalformedResponseRuntimeExceptionAndPropagatesCancellation() {
        val malformedDispatcher = FakeDispatcher(setOf("device.status")) { _, _ -> "not-json" }
        val (c1, j1) = decodeExecStdoutJson(
            invokeCatalog(UbuntuPhoneCatalog(capabilities = malformedDispatcher), listOf("phone", "device.status")),
        )
        assertEquals(1, c1)
        assertFalse(j1.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_UNAVAILABLE, j1.getJSONObject("error").getString("code"))

        val missingOkDispatcher = FakeDispatcher(setOf("device.status")) { _, _ -> """{"tool":"device.status"}""" }
        val (c2, j2) = decodeExecStdoutJson(
            invokeCatalog(UbuntuPhoneCatalog(capabilities = missingOkDispatcher), listOf("phone", "device.status")),
        )
        assertEquals(1, c2)
        assertEquals(PhoneToolEnvelope.CODE_UNAVAILABLE, j2.getJSONObject("error").getString("code"))

        val throwingDispatcher = FakeDispatcher(setOf("device.status")) { _, _ ->
            throw IllegalStateException("sensitive internal path")
        }
        val (c3, j3) = decodeExecStdoutJson(
            invokeCatalog(UbuntuPhoneCatalog(capabilities = throwingDispatcher), listOf("phone", "device.status")),
        )
        assertEquals(1, c3)
        assertEquals(PhoneToolEnvelope.CODE_UNAVAILABLE, j3.getJSONObject("error").getString("code"))
        assertEquals("IllegalStateException", j3.getJSONObject("error").getString("message"))
        assertFalse(j3.toString().contains("sensitive internal path"))

        val cancellingDispatcher = FakeDispatcher(setOf("device.status")) { _, _ ->
            throw CancellationException("caller cancelled")
        }
        try {
            invokeCatalog(UbuntuPhoneCatalog(capabilities = cancellingDispatcher), listOf("phone", "device.status"))
            fail("CancellationException must propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    // -----------------------------------------------------------------------
    // 4. PhoneToolEnvelope strict parsers, error bounding, and UTF-8 truncation
    // -----------------------------------------------------------------------

    @Test
    fun failureEnvelopeBoundsGiantToolAndMessageFields() {
        val giantTool = "t".repeat(1_000)
        val giantDetail = "详情".repeat(2_000)
        val failureJson = PhoneToolEnvelope.failure(giantTool, PhoneToolError.InvalidArguments(giantDetail))
        val parsed = JSONObject(failureJson)
        assertFalse(parsed.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.MAX_ERROR_TOOL_CHARS, parsed.getString("tool").length)
        assertTrue(parsed.getJSONObject("error").getString("message").length <= PhoneToolEnvelope.MAX_ERROR_MESSAGE_CHARS)
        assertTrue(PhoneToolEnvelope.utf8ByteSize(failureJson) < 4096)
    }

    @Test
    fun strictArgumentParsersRejectWrongTypesAndOutOfBoundsValues() {
        val obj = PhoneToolEnvelope.parseArguments(
            """{"intOk":42,"doubleInt":10.0,"doubleFrac":1.5,"boolVal":true,"strNum":"5","strBool":"true","neg":-1,"big":101}""",
        )
        assertEquals(42, PhoneToolEnvelope.integer(obj, "intOk", minimum = 0, maximum = 100))
        assertEquals(10, PhoneToolEnvelope.integer(obj, "doubleInt", minimum = 0, maximum = 100))
        assertTrue(PhoneToolEnvelope.flag(obj, "boolVal"))
        assertFalse(PhoneToolEnvelope.flag(obj, "missingBool", default = false))

        for (badKey in listOf("doubleFrac", "boolVal", "strNum", "neg", "big")) {
            try {
                PhoneToolEnvelope.integer(obj, badKey, minimum = 0, maximum = 100)
                fail("expected InvalidArguments for key=$badKey")
            } catch (ex: PhoneToolException) {
                assertTrue(ex.error is PhoneToolError.InvalidArguments)
            }
        }

        try {
            PhoneToolEnvelope.flag(obj, "strBool")
            fail("expected InvalidArguments for string boolean")
        } catch (ex: PhoneToolException) {
            assertTrue(ex.error is PhoneToolError.InvalidArguments)
        }

        try {
            PhoneToolEnvelope.requireConfirmation(JSONObject())
            fail("expected InvalidArguments when confirmed is absent")
        } catch (ex: PhoneToolException) {
            assertTrue(ex.error is PhoneToolError.InvalidArguments)
        }

        try {
            PhoneToolEnvelope.parseArguments("[1,2,3]")
            fail("expected InvalidArguments for non-object JSON")
        } catch (ex: PhoneToolException) {
            assertTrue(ex.error is PhoneToolError.InvalidArguments)
        }

        val payload = PhoneToolPayload(data = JSONObject().put("k", "v"), nextCursor = null, truncated = false)
        val successObj = JSONObject(PhoneToolEnvelope.success("device.status", payload))
        assertTrue(successObj.isNull("nextCursor"))
        assertEquals("model", successObj.getString("egress"))
        assertEquals("granted", successObj.getString("scope"))
        assertNotNull(PhoneToolEnvelope.parseDateEpochMillis(JSONObject().put("from", "2026-11-25T10:00:00Z"), "from"))
        assertNull(PhoneToolEnvelope.text(JSONObject(), "optional", required = false))
    }

    @Test
    fun truncateUtf8ByCodePointPreservesMultiByteChineseAndEmojiSurrogatePairs() {
        val sample = "A中😀B文🚀C"
        val fullBytes = PhoneToolEnvelope.utf8ByteSize(sample)
        val noTrunc = PhoneToolEnvelope.truncateUtf8ByCodePoint(sample, fullBytes)
        assertFalse(noTrunc.truncated)
        assertEquals(sample, noTrunc.text)
        assertEquals(fullBytes, noTrunc.originalBytes)
        assertEquals(fullBytes, noTrunc.returnedBytes)

        for (budget in 0..fullBytes) {
            val res = PhoneToolEnvelope.truncateUtf8ByCodePoint(sample, budget)
            assertTrue("returnedBytes=${res.returnedBytes} > budget=$budget", res.returnedBytes <= budget)
            assertEquals(PhoneToolEnvelope.utf8ByteSize(res.text), res.returnedBytes)
            assertEquals(fullBytes, res.originalBytes)
            assertEquals(budget < fullBytes, res.truncated)
            assertFalse("must not contain U+FFFD at budget=$budget", res.text.contains('\uFFFD'))
            // Verify no unpaired UTF-16 surrogates exist
            var i = 0
            while (i < res.text.length) {
                val ch = res.text[i]
                if (Character.isHighSurrogate(ch)) {
                    assertTrue("unpaired high surrogate at $i (budget=$budget)", i + 1 < res.text.length && Character.isLowSurrogate(res.text[i + 1]))
                    i += 2
                } else {
                    assertFalse("unpaired low surrogate at $i (budget=$budget)", Character.isLowSurrogate(ch))
                    i += 1
                }
            }
        }
    }
}
