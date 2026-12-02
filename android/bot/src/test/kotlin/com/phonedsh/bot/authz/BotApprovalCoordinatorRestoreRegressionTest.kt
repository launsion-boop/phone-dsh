// SPDX-License-Identifier: MIT
package com.phonedsh.bot.authz

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.bot.gateway.BotAttribution
import com.phonedsh.bot.gateway.BotGatewayPrincipal
import com.phonedsh.bot.session.BotSessionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Regression tests for BUG-AND-204:
 * - Restoring from the authz event log must rebuild `decisions` so restart
 *   reconciliation (`durableStatus`) and duplicate `resolve()` calls observe
 *   ALLOWED / DENIED / EXPIRED / CANCELLED rather than UNKNOWN.
 * - Concurrent callers during initial restore must block until restore finishes
 *   instead of racing past an unsynchronized `restoring` flag.
 */
class BotApprovalCoordinatorRestoreRegressionTest {
    private val t0 = 1_760_000_000_000L
    private val arguments = JsonObject(emptyMap())
    private val digest = BotArgumentsDigest.string(arguments)
    private val principal = BotGatewayPrincipal(
        botId = "main",
        sessionId = "gb-task",
        kind = BotSessionKind.TASK,
        expiresAt = t0 + 12 * 60 * 60 * 1_000,
        incarnation = "b".repeat(32),
    )
    private val effect = BotToolEffect(
        tool = "memory",
        operation = "memory.write",
        resource = "memory:agent&tier=log&fact=restore",
        mutability = BotToolMutability.WRITE,
        policy = BotToolPolicy.ASK,
        execution = "memory",
    )

    private fun toolCall(callId: String): BotResolvedToolCall = BotResolvedToolCall(
        sessionId = "gb-task",
        callId = callId,
        botId = "main",
        principal = principal,
        attribution = BotAttribution(
            id = "attr-$callId",
            sessionId = "gb-task",
            incarnation = principal.incarnation,
            callId = callId,
            name = "UpdateMemory",
            argsDigest = digest,
            runtimeId = "phone-worker@0",
            createdAt = t0,
            expiresAt = t0 + 330_000,
        ),
        arguments = arguments,
    )

    @Test
    fun restoreRebuildsAllDecidedDurableStatusesAndStaleReasons() {
        val clock = MutableClock(t0)
        val log = InMemoryAuthzEventLog()
        val scheduler = ManualApprovalScheduler(clock)
        val first = BotApprovalCoordinator(
            grants = BotGrantStore(log, { clock.value }),
            eventLog = log,
            now = { clock.value },
            durableExpiryMs = 60_000L,
            scheduler = scheduler,
        )

        val idAllowed = first.request(
            call = toolCall("call-allow"),
            effects = listOf(effect),
            action = "allow test",
            detail = "",
            command = "",
            alwaysScope = "until",
            persistence = BotApprovalPersistence.DURABLE,
        ).approvalId!!
        val idDenied = first.request(
            call = toolCall("call-deny"),
            effects = listOf(effect),
            action = "deny test",
            detail = "",
            command = "",
            alwaysScope = "until",
            persistence = BotApprovalPersistence.DURABLE,
        ).approvalId!!
        val idCancelled = first.request(
            call = toolCall("call-cancel"),
            effects = listOf(effect),
            action = "cancel test",
            detail = "",
            command = "",
            alwaysScope = "until",
            persistence = BotApprovalPersistence.DURABLE,
        ).approvalId!!
        val idExpired = first.request(
            call = toolCall("call-expire"),
            effects = listOf(effect),
            action = "expire test",
            detail = "",
            command = "",
            alwaysScope = "until",
            persistence = BotApprovalPersistence.DURABLE,
        ).approvalId!!

        assertEquals(
            BotApprovalResolution.Resolved,
            first.resolve(idAllowed, BotApprovalDecision.ALLOW_ONCE, digest),
        )
        assertEquals(
            BotApprovalResolution.Resolved,
            first.resolve(idDenied, BotApprovalDecision.DENY, digest),
        )
        assertTrue(first.cancelPersistent(idCancelled, "task_stopped"))
        scheduler.advanceBy(60_000L)
        assertEquals(BotApprovalDurableStatus.EXPIRED, first.durableStatus(idExpired))

        // Simulate full process restart with a fresh coordinator sharing only the log.
        val restored = BotApprovalCoordinator(
            grants = BotGrantStore(log, { clock.value }),
            eventLog = log,
            now = { clock.value },
            durableExpiryMs = 60_000L,
            scheduler = ManualApprovalScheduler(clock),
        )
        restored.restoreDurable()

        assertTrue("decided approvals must not re-appear as pending", restored.pendingIDs().isEmpty())
        assertEquals(BotApprovalDurableStatus.ALLOWED, restored.durableStatus(idAllowed))
        assertEquals(BotApprovalDurableStatus.DENIED, restored.durableStatus(idDenied))
        assertEquals(BotApprovalDurableStatus.CANCELLED, restored.durableStatus(idCancelled))
        assertEquals(BotApprovalDurableStatus.EXPIRED, restored.durableStatus(idExpired))

        assertEquals(
            BotApprovalResolution.Stale("already_decided"),
            restored.resolve(idAllowed, BotApprovalDecision.ALLOW_ONCE, digest),
        )
        assertEquals(
            BotApprovalResolution.Stale("already_decided"),
            restored.resolve(idDenied, BotApprovalDecision.DENY, digest),
        )
        assertEquals(
            BotApprovalResolution.Stale("cancelled"),
            restored.resolve(idCancelled, BotApprovalDecision.ALLOW_ONCE, digest),
        )
        assertEquals(
            BotApprovalResolution.Stale("expired"),
            restored.resolve(idExpired, BotApprovalDecision.ALLOW_ONCE, digest),
        )
    }

    @Test
    fun concurrentCallersWaitUntilRestoreFinishes() {
        val clock = MutableClock(t0)
        val backingLog = InMemoryAuthzEventLog()
        val first = BotApprovalCoordinator(
            grants = BotGrantStore(backingLog, { clock.value }),
            eventLog = backingLog,
            now = { clock.value },
            scheduler = ManualApprovalScheduler(clock),
        )
        val approvalId = first.request(
            call = toolCall("call-race"),
            effects = listOf(effect),
            action = "race test",
            detail = "",
            command = "",
            alwaysScope = "until",
            persistence = BotApprovalPersistence.DURABLE,
        ).approvalId!!
        assertEquals(
            BotApprovalResolution.Resolved,
            first.resolve(approvalId, BotApprovalDecision.ALLOW_ONCE, digest),
        )

        val scanEntered = CountDownLatch(1)
        val releaseScan = CountDownLatch(1)
        val blockingLog = object : BotAuthzEventLog {
            override fun append(event: BotAuthzEvent): Long = backingLog.append(event)
            override fun events(after: Long, limit: Int): List<BotAuthzEvent> {
                if (after == 0L) {
                    scanEntered.countDown()
                    releaseScan.await(5, TimeUnit.SECONDS)
                }
                return backingLog.events(after, limit)
            }
        }
        val restored = BotApprovalCoordinator(
            grants = BotGrantStore(backingLog, { clock.value }),
            eventLog = blockingLog,
            now = { clock.value },
            scheduler = ManualApprovalScheduler(clock),
        )

        val pool = Executors.newFixedThreadPool(2)
        try {
            val restoreFuture = pool.submit { restored.restoreDurable() }
            assertTrue("restore must enter log scan", scanEntered.await(5, TimeUnit.SECONDS))

            val readerFuture = pool.submit<Pair<BotApprovalDurableStatus, BotApprovalResolution>> {
                val status = restored.durableStatus(approvalId)
                val resolution = restored.resolve(approvalId, BotApprovalDecision.ALLOW_ONCE, digest)
                status to resolution
            }
            Thread.sleep(30)
            assertFalse(
                "concurrent reader must wait for restore instead of seeing empty state",
                readerFuture.isDone,
            )

            releaseScan.countDown()
            restoreFuture.get(5, TimeUnit.SECONDS)
            val (status, resolution) = readerFuture.get(5, TimeUnit.SECONDS)
            assertEquals(BotApprovalDurableStatus.ALLOWED, status)
            assertEquals(BotApprovalResolution.Stale("already_decided"), resolution)
        } finally {
            releaseScan.countDown()
            pool.shutdownNow()
        }
    }
}
