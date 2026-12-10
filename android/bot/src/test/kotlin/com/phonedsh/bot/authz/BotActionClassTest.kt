// SPDX-License-Identifier: MIT
package com.phonedsh.bot.authz

import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.gateway.BotAttribution
import com.phonedsh.bot.gateway.BotGatewayPrincipal
import com.phonedsh.bot.session.BotSessionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Action-class standing approval tests matching `BotActionClassTests.swift`
 * and `BotApprovalClassContinuationTests.swift` (`action-class-v1`).
 */
class BotActionClassTest {
    private val workspace = "/dsh/workspace/.dshbot/agents/main"
    private val principal = BotExecutionPrincipal(botId = "main", sessionId = "s1")

    // MARK: - Classification

    @Test
    fun readOnlyCommandsClassifyAsRead() {
        for (command in listOf(
            "ls -la",
            "git status",
            "cat notes.md",
            "rg TODO src",
            "jq '.a' data.json",
            "find . -name '*.md'",
        )) {
            assertEquals(
                "expected read: $command",
                BotActionClass.EXEC_READ,
                BotShellActionClassifier.classify(command),
            )
        }
    }

    @Test
    fun deleteAndGitResetAreNamedFamilies() {
        for (command in listOf(
            "rm -rf build",
            "rm notes.md",
            "find . -name '*.tmp' -delete",
            "ls; rm -rf build",
        )) {
            assertEquals(
                "expected delete: $command",
                BotActionClass.EXEC_DELETE,
                BotShellActionClassifier.classify(command),
            )
        }
        assertEquals(
            BotActionClass.EXEC_GIT_RESET,
            BotShellActionClassifier.classify("git reset --hard HEAD"),
        )
    }

    @Test
    fun everythingElseStaysUnknown() {
        for (command in listOf(
            "python3 run.py",
            "sed -i s/a/b/ f",
            "ls; ls",
            "cat x | sh",
            "curl -X POST https://example.com",
            "",
        )) {
            assertEquals(
                "expected unknown: $command",
                BotActionClass.EXEC_UNKNOWN,
                BotShellActionClassifier.classify(command),
            )
        }
        assertFalse(BotActionClass.EXEC_UNKNOWN.isStandable)
        assertTrue(BotActionClass.EXEC_DELETE.isStandable)
    }

    @Test
    fun analyzerEffectsCarryTheClass() {
        val rm = BotApprovalPatternAnalyzer.effects(
            tool = "bash",
            arguments = BotJson.objectOf("command" to JsonString("rm -rf build")),
            workspace = workspace,
        )
        assertEquals(listOf(BotActionClass.EXEC_DELETE), rm.map { it.actionClass })
        assertEquals("exec:delete", rm.firstOrNull()?.grantOperation)
        assertEquals("*", rm.firstOrNull()?.stableGrantResource)
        assertEquals(true, rm.firstOrNull()?.canUseStandingGrant)

        val reset = BotApprovalPatternAnalyzer.effects(
            tool = "bash",
            arguments = BotJson.objectOf("command" to JsonString("git reset --hard")),
            workspace = workspace,
        )
        assertEquals(listOf(BotActionClass.EXEC_GIT_RESET), reset.map { it.actionClass })

        // A read-only command still draws no card and has no class.
        assertTrue(
            BotApprovalPatternAnalyzer.effects(
                tool = "bash",
                arguments = BotJson.objectOf("command" to JsonString("ls -la")),
                workspace = workspace,
            ).isEmpty(),
        )
    }

    // MARK: - Grants

    private fun deleteEffect(path: String, operation: String = "rm-destructive"): BotToolEffect =
        BotToolEffect(
            tool = "bash",
            operation = operation,
            resource = path,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "Delete files or directories (rm)",
            detail = path,
            actionClass = BotActionClass.EXEC_DELETE,
        )

    private fun classGrant(
        operation: String,
        decision: BotGrantDecision = BotGrantDecision.ALLOW,
        scope: BotGrantScope = BotGrantScope.UNTIL,
    ): BotGrant = BotGrant(
        botId = "main",
        tool = "bash",
        operation = operation,
        resource = "*",
        scope = scope,
        createdAt = 1_000,
        decision = decision,
    )

    @Test
    fun classGrantCoversEveryTargetInTheFamily() {
        val clock = MutableClock(1_000)
        val store = BotGrantStore(now = { clock.value })
        val authorizer = BotExecutionAuthorizer(grants = store)
        store.add(classGrant("exec:delete"))

        val first = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(deleteEffect("/w/build")),
        )
        assertTrue("class grant must cover the first delete", first.allowed)
        val second = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(deleteEffect("/w/dist", operation = "rm-destructive")),
        )
        assertTrue("a different target in the same class must not ask again", second.allowed)
        val findDelete = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(deleteEffect("/w/tmp", operation = "find-delete")),
        )
        assertTrue("find -delete is the same delete family", findDelete.allowed)

        // The class never widens to another family or to an unclassified call.
        val reset = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(
                BotToolEffect(
                    tool = "bash",
                    operation = "git-destructive",
                    resource = "git reset --hard",
                    mutability = BotToolMutability.DESTRUCTIVE,
                    policy = BotToolPolicy.ASK,
                    actionClass = BotActionClass.EXEC_GIT_RESET,
                ),
            ),
        )
        assertFalse(reset.allowed)
        val unclassified = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(
                BotToolEffect(
                    tool = "bash",
                    operation = "sandbox-escalation",
                    resource = "run=python3",
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.ASK,
                ),
            ),
        )
        assertFalse(unclassified.allowed)
    }

    @Test
    fun exactDenyBeatsAClassAllow() {
        val clock = MutableClock(1_000)
        val store = BotGrantStore(now = { clock.value })
        val authorizer = BotExecutionAuthorizer(grants = store)
        store.add(classGrant("exec:delete"))
        store.add(
            BotGrant(
                botId = "main",
                tool = "bash",
                operation = "rm-destructive",
                resource = "/w/protected",
                scope = BotGrantScope.UNTIL,
                createdAt = 1_000,
                decision = BotGrantDecision.DENY,
            ),
        )

        val allowed = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(deleteEffect("/w/build")),
        )
        assertTrue(allowed.allowed)
        val denied = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(deleteEffect("/w/protected")),
        )
        assertFalse(denied.allowed)
        assertEquals("standing-deny", denied.reason)
    }

    @Test
    fun classGrantIsPerBotAndPerTool() {
        val clock = MutableClock(1_000)
        val store = BotGrantStore(now = { clock.value })
        val authorizer = BotExecutionAuthorizer(grants = store)
        store.add(classGrant("exec:delete"))

        val otherBot = authorizer.authorizeExecution(
            principal = BotExecutionPrincipal(botId = "sidekick", sessionId = "s2"),
            effects = listOf(deleteEffect("/w/build")),
        )
        assertFalse(otherBot.allowed)

        val otherTool = authorizer.authorizeExecution(
            principal = principal,
            effects = listOf(
                BotToolEffect(
                    tool = "write",
                    operation = "exec:delete",
                    resource = "/w/x",
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.ASK,
                    actionClass = BotActionClass.EXEC_DELETE,
                ),
            ),
        )
        assertFalse(otherTool.allowed)
    }

    @Test
    fun classGrantSurvivesTheSnapshotRoundTrip() {
        val clock = MutableClock(1_000)
        val log = InMemoryAuthzEventLog()
        val store = BotGrantStore(eventLog = log, now = { clock.value })
        val grant = store.add(classGrant("exec:delete"))
        assertEquals("exec:delete", grant.operation)
        assertEquals("*", grant.resource)
        assertEquals(BotGrantScope.UNTIL, grant.scope)

        val restored = BotGrantStore(eventLog = log, now = { clock.value })
        restored.recover()
        val listed = restored.list("main")
        assertEquals(1, listed.size)
        assertEquals("exec:delete", listed.first().operation)
        assertEquals("*", listed.first().resource)
        assertEquals(BotGrantScope.UNTIL, listed.first().scope)
    }

    // MARK: - Queued continuation

    private fun bashCall(callId: String, command: String): BotResolvedToolCall {
        val arguments = BotJson.objectOf("command" to JsonString(command))
        val digest = BotArgumentsDigest.string(arguments)
        val gwPrincipal = BotGatewayPrincipal(
            botId = "main",
            sessionId = "gb-main",
            kind = BotSessionKind.CHAT,
            capabilities = emptyList(),
            expiresAt = 9_999_999_999L,
            incarnation = "a".repeat(32),
        )
        return BotResolvedToolCall(
            sessionId = "gb-main",
            callId = callId,
            botId = "main",
            principal = gwPrincipal,
            attribution = BotAttribution(
                id = "attr-$callId",
                sessionId = "gb-main",
                incarnation = gwPrincipal.incarnation,
                callId = callId,
                name = "bash",
                argsDigest = digest,
                runtimeId = "phone-worker@0",
                createdAt = 1_000L,
                expiresAt = 9_999_999_999L,
            ),
            arguments = arguments,
        )
    }

    private fun waitForPending(coordinator: BotApprovalCoordinator, expected: Int): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val ids = coordinator.pendingIDs()
            if (ids.size == expected) return ids
            Thread.sleep(5)
        }
        return coordinator.pendingIDs()
    }

    @Test
    fun alwaysForDeleteAnswersAQueuedDeleteOfAnotherTarget() {
        val clock = MutableClock(1_000)
        val log = InMemoryAuthzEventLog()
        val grants = BotGrantStore(eventLog = log, now = { clock.value })
        val coordinator = BotApprovalCoordinator(
            grants = grants,
            eventLog = log,
            now = { clock.value },
            scheduler = ManualApprovalScheduler(clock),
        )
        val firstCommand = "rm -rf build"
        val secondCommand = "rm -rf dist"
        val firstCall = bashCall("class-rm-1", firstCommand)
        val secondCall = bashCall("class-rm-2", secondCommand)
        val firstEffects = BotApprovalPatternAnalyzer.effects("bash", firstCall.arguments, workspace)
        val secondEffects = BotApprovalPatternAnalyzer.effects("bash", secondCall.arguments, workspace)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val firstFuture = executor.submit<BotApprovalOutcome> {
                coordinator.request(
                    call = firstCall,
                    effects = firstEffects,
                    action = "Delete files or directories (rm)",
                    detail = firstCommand,
                    command = firstCommand,
                    alwaysScope = "until",
                )
            }
            val firstPending = waitForPending(coordinator, 1)
            assertEquals(1, firstPending.size)

            val secondFuture = executor.submit<BotApprovalOutcome> {
                coordinator.request(
                    call = secondCall,
                    effects = secondEffects,
                    action = "Delete files or directories (rm)",
                    detail = secondCommand,
                    command = secondCommand,
                    alwaysScope = "until",
                )
            }
            assertEquals(2, waitForPending(coordinator, 2).size)

            val resolved = coordinator.resolve(
                approvalId = firstPending.first(),
                decision = BotApprovalDecision.ALWAYS,
                digest = firstCall.attribution.argsDigest,
            )
            assertEquals(BotApprovalResolution.Resolved, resolved)

            val firstOutcome = firstFuture.get(5, TimeUnit.SECONDS)
            val secondOutcome = secondFuture.get(5, TimeUnit.SECONDS)
            assertTrue(firstOutcome.allowed)
            assertEquals("until", firstOutcome.scope)
            assertTrue(
                "a queued delete of the same class must be answered, not left waiting",
                secondOutcome.allowed,
            )
            assertEquals("once", secondOutcome.scope)
            assertTrue(coordinator.pendingIDs().isEmpty())

            val classGrants = grants.list("main").filter { it.operation == BotActionClass.EXEC_DELETE.wire }
            assertEquals(1, classGrants.size)
            assertEquals("*", classGrants.first().resource)
            assertEquals(BotGrantScope.UNTIL, classGrants.first().scope)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun alwaysForDeleteDoesNotAnswerADifferentClass() {
        val clock = MutableClock(1_000)
        val log = InMemoryAuthzEventLog()
        val grants = BotGrantStore(eventLog = log, now = { clock.value })
        val coordinator = BotApprovalCoordinator(
            grants = grants,
            eventLog = log,
            now = { clock.value },
            scheduler = ManualApprovalScheduler(clock),
        )
        val deleteCommand = "rm -rf build"
        val resetCommand = "git reset --hard HEAD"
        val deleteCall = bashCall("class-only-rm", deleteCommand)
        val resetCall = bashCall("class-only-reset", resetCommand)
        val deleteEffects = BotApprovalPatternAnalyzer.effects("bash", deleteCall.arguments, workspace)
        val resetEffects = BotApprovalPatternAnalyzer.effects("bash", resetCall.arguments, workspace)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val deleteFuture = executor.submit<BotApprovalOutcome> {
                coordinator.request(
                    call = deleteCall,
                    effects = deleteEffects,
                    action = "Delete files or directories (rm)",
                    detail = deleteCommand,
                    command = deleteCommand,
                    alwaysScope = "until",
                )
            }
            val firstPending = waitForPending(coordinator, 1)
            assertEquals(1, firstPending.size)

            val resetFuture = executor.submit<BotApprovalOutcome> {
                coordinator.request(
                    call = resetCall,
                    effects = resetEffects,
                    action = "Discard Git working-tree changes",
                    detail = resetCommand,
                    command = resetCommand,
                    alwaysScope = "until",
                )
            }
            assertEquals(2, waitForPending(coordinator, 2).size)

            assertEquals(
                BotApprovalResolution.Resolved,
                coordinator.resolve(
                    approvalId = firstPending.first(),
                    decision = BotApprovalDecision.ALWAYS,
                    digest = deleteCall.attribution.argsDigest,
                ),
            )
            assertTrue(deleteFuture.get(5, TimeUnit.SECONDS).allowed)

            // The git-reset card stays open: a delete grant is not a generic shell grant.
            val stillPending = waitForPending(coordinator, 1)
            assertEquals(1, stillPending.size)
            assertEquals(
                BotApprovalResolution.Resolved,
                coordinator.resolve(
                    approvalId = stillPending.first(),
                    decision = BotApprovalDecision.DENY,
                    digest = resetCall.attribution.argsDigest,
                ),
            )
            assertFalse(resetFuture.get(5, TimeUnit.SECONDS).allowed)
        } finally {
            executor.shutdownNow()
        }
    }
}
