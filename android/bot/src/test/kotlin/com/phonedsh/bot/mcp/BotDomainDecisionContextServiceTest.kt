// SPDX-License-Identifier: MIT
package com.phonedsh.bot.mcp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.authz.BotArgumentsDigest
import com.phonedsh.bot.authz.BotExecutionAuthorizer
import com.phonedsh.bot.authz.BotExecutionPrincipal
import com.phonedsh.bot.authz.BotExecutionPrincipalKind
import com.phonedsh.bot.authz.BotGrantStore
import com.phonedsh.bot.authz.BotToolEffects
import com.phonedsh.bot.authz.BotToolMutability
import com.phonedsh.bot.authz.BotToolPolicy
import com.phonedsh.bot.gateway.BotAttributionRegistry
import com.phonedsh.bot.gateway.BotIdentityRegistrationRequest
import com.phonedsh.bot.gateway.BotIdentityRegistrationService
import com.phonedsh.bot.gateway.BotTokenRegistry
import com.phonedsh.bot.memory.BotMemoryAction
import com.phonedsh.bot.memory.BotMemoryAuthorKind
import com.phonedsh.bot.memory.BotMemorySource
import com.phonedsh.bot.memory.BotMemorySourceKind
import com.phonedsh.bot.memory.BotMemoryTrust
import com.phonedsh.bot.memory.BotMemoryWriteContext
import com.phonedsh.bot.memory.BotMemoryWriteRequest
import com.phonedsh.bot.memory.MemoryHarness
import com.phonedsh.bot.metalio.MetalioAuthoringGuide
import com.phonedsh.bot.session.BotSessionKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the two context-tool failures observed on Android devices:
 * 1. `BotVolatileContext` was unclassified in `BotToolEffects` (defaulting to WRITE/ASK)
 *    and rejected by `BotExecutionAuthorizer` with `missing-grant`, stripping every Bot's
 *    persona and Metalio guide.
 * 2. `BotDecisionContext` was missing from `BotToolNames.DEFAULT_KNOWN` (rejected at
 *    `/identity/register` with `unknown_tool`) and had no domain service implementation.
 */
class BotDomainDecisionContextServiceTest {
    private val t0 = 1_760_000_000_000L

    @Test
    fun identityRegistrationAcceptsBotDecisionContextAndRecordFeedback() {
        val tokens = BotTokenRegistry(now = { t0 })
        val identity = BotIdentityRegistrationService(
            tokens = tokens,
            attributions = BotAttributionRegistry(now = { t0 }),
            now = { t0 },
        )
        val issued = tokens.issueSession("bot-metalio", "gb-metalio", BotSessionKind.CHAT)
        val decisionArgs = BotJson.objectOf("session_id" to JsonString("gb-metalio"))
        val decisionReg = identity.register(
            BotIdentityRegistrationRequest(
                runtimeId = BotIdentityRegistrationService.DEFAULT_RUNTIME_ID,
                sessionId = "gb-metalio",
                callId = "dshbot-decision-1",
                name = "mcp__phone__BotDecisionContext",
                arguments = decisionArgs,
                argsDigest = BotArgumentsDigest.string(decisionArgs),
                sessionToken = issued.token,
            ),
        )
        assertTrue("expected ok=true, got error=${decisionReg.error}", decisionReg.ok)

        val feedbackArgs = BotJson.objectOf("action" to JsonString("adopt"))
        val feedbackReg = identity.register(
            BotIdentityRegistrationRequest(
                runtimeId = BotIdentityRegistrationService.DEFAULT_RUNTIME_ID,
                sessionId = "gb-metalio",
                callId = "feedback-1",
                name = "mcp__phone__RecordFeedback",
                arguments = feedbackArgs,
                argsDigest = BotArgumentsDigest.string(feedbackArgs),
                sessionToken = issued.token,
            ),
        )
        assertTrue("expected ok=true, got error=${feedbackReg.error}", feedbackReg.ok)
    }

    @Test
    fun volatileContextPassesRealExecutionAuthorizerAndReturnsMetalioPersona() = runBlocking {
        val grantStore = BotGrantStore(now = { t0 })
        val authorizer = BotExecutionAuthorizer(grantStore, now = { t0 })
        val realGrantPort = object : BotGrantPort {
            override suspend fun authorize(
                context: BotToolCallContext,
                name: String,
                arguments: com.phonedsh.agentcore.JsonValue,
            ): BotGrantDecision {
                val effect = BotToolEffects.effect(name, arguments)
                if (effect.mutability == BotToolMutability.READ || effect.policy == BotToolPolicy.AUTO || effect.ui) {
                    return BotGrantDecision(true, "read-only")
                }
                val principal = BotExecutionPrincipal(
                    botId = context.principal.botId,
                    kind = BotExecutionPrincipalKind.MODEL,
                    certain = true,
                    sessionId = context.sessionId,
                )
                val decision = authorizer.authorizeExecution(
                    principal = principal,
                    effects = listOf(effect),
                    argsDigest = BotArgumentsDigest.string(arguments),
                )
                return BotGrantDecision(decision.allowed, decision.reason)
            }
        }
        val attribution = FakeAttribution()
        val persona = MetalioAuthoringGuide.decorate(
            persona = { _, _, _ -> "你的名字是Metalio 墨水屏。" },
            isMetalioBot = { it == "bot-metalio" },
        )
        val volatile = BotVolatileContextProducer(
            BotDomainVolatileContextProvider(
                memory = FakeMemoryLookup(),
                routines = FakeRoutineLookup(),
                persona = persona,
                now = { t0 },
            ),
        )
        val runtime = BotMCPToolRuntime(
            catalogProvider = MCPTestSupport.catalog(),
            attribution = attribution,
            volatileContext = volatile,
            grants = realGrantPort,
            now = { t0 },
        )
        val args = BotJson.objectOf("sessionId" to JsonString("gb-metalio"))
        attribution.register(
            "v-1",
            BotToolCatalog.VOLATILE_CONTEXT_NAME,
            args,
            MCPTestSupport.principal(botId = "bot-metalio", sessionId = "gb-metalio"),
        )
        val result = runtime.execute(BotToolCatalog.VOLATILE_CONTEXT_NAME, args)
        assertFalse("BotVolatileContext must not fail: ${result.toJson()}", result.isError)
        val blocks = ((result.structuredContent as? JsonObject)?.members?.get("blocks") as? JsonObject)?.members
        val personaText = (blocks?.get("persona") as? JsonString)?.value.orEmpty()
        assertTrue("persona should include bot name", personaText.contains("你的名字是Metalio 墨水屏"))
        assertTrue("persona should include Metalio SDK guide", personaText.contains("imports/sdk"))
    }

    @Test
    fun decisionContextServiceBuildsSchemaCompliantBlockFromBotMemory() = runBlocking {
        MemoryHarness(botId = "bot-metalio").use { harness ->
            val memory = harness.memoryFor(botId = "bot-metalio")
            val writeRes = memory.write(
                BotMemoryWriteRequest(
                    action = BotMemoryAction.WRITE,
                    path = "user/eink.md",
                    content = "用户偏好墨水屏应用默认大字号中文界面。",
                    expectedVersion = 0,
                    evidence = listOf("record://session/gb-metalio#1"),
                ),
                BotMemoryWriteContext(
                    botId = "bot-metalio",
                    sessionId = "gb-metalio",
                    authorKind = BotMemoryAuthorKind.CHAT,
                    source = BotMemorySource(
                        kind = BotMemorySourceKind.USER_TURN,
                        sessionId = "gb-metalio",
                        role = "user",
                    ),
                    trust = BotMemoryTrust.USER,
                    isMainBot = false,
                ),
            )
            assertTrue("memory write failed: $writeRes", writeRes.ok)

            val service = BotDomainDecisionContextService(
                memoryForBot = { memory },
                permissionRevision = { _, _ -> "rev:test:1" },
                now = { t0 },
                nextRequestId = { "req123" },
            )
            val attribution = FakeAttribution()
            val runtime = BotMCPToolRuntime(
                catalogProvider = MCPTestSupport.catalog(),
                attribution = attribution,
                decisionContext = service,
                now = { t0 },
            )
            val args = BotJson.objectOf(
                "schema" to JsonString("bot-decision-context-request/v1"),
                "session_id" to JsonString("gb-metalio"),
                "turn_id" to JsonString("gb-metalio#2"),
                "step" to JsonNumber("1"),
                "stage" to JsonString("pre_step"),
                "query" to JsonString("墨水屏应用大字号"),
                "origin" to JsonString("user"),
                "scopes" to JsonArray(listOf(JsonString("user"), JsonString("agent"))),
                "limits" to BotJson.objectOf(
                    "max_materials" to JsonNumber("4"),
                    "max_characters" to JsonNumber("1600"),
                    "max_snippet_characters" to JsonNumber("240"),
                    "deadline_ms" to JsonNumber("1500"),
                ),
            )
            attribution.register(
                "d-1",
                BotToolCatalog.DECISION_CONTEXT_NAME,
                args,
                MCPTestSupport.principal(botId = "bot-metalio", sessionId = "gb-metalio"),
            )
            val result = runtime.execute(BotToolCatalog.DECISION_CONTEXT_NAME, args)
            assertFalse("BotDecisionContext must succeed: ${result.toJson()}", result.isError)
            val sc = result.structuredContent as JsonObject
            assertEquals(JsonString("bot-decision-context-result/v1"), sc.members["schema"])
            assertEquals(JsonBool(true), sc.members["ok"])
            val block = sc.members["block"] as JsonObject
            assertEquals(JsonString("dm:req123"), block.members["block_id"])
            assertEquals(JsonString("gb-metalio#2"), block.members["turn_id"])
            assertEquals(JsonString("gb-metalio"), block.members["session_id"])
            assertEquals(JsonString("bot-metalio"), block.members["bot_id"])
            assertEquals(JsonString("rev:test:1"), block.members["authorization_revision"])
            assertEquals(JsonBool(false), block.members["canceled"])
            val materials = (block.members["materials"] as JsonArray).values
            assertTrue("expected at least one recalled memory material", materials.isNotEmpty())
            val first = materials.first() as JsonObject
            assertEquals(JsonString("user/eink.md"), first.members["path"])
            assertEquals(JsonString("memory:user/eink.md@v1"), first.members["ref"])
            assertEquals(JsonString("current"), first.members["state"])
            assertNotNull(first.members["snippet"])
        }
    }
}
