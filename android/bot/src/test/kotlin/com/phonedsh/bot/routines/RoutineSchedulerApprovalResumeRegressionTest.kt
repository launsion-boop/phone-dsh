// SPDX-License-Identifier: MIT
package com.phonedsh.bot.routines

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for BUG-AND-203:
 * When a routine resumes after waiting for a durable approval longer than
 * `runTimeoutMs`, the resumed execution's timeout budget must be measured from
 * the resume timestamp while keeping the original `startedAt` for history.
 */
class RoutineSchedulerApprovalResumeRegressionTest {
    private val t0 = 1_760_000_000_000L
    private val taipei = "Asia/Taipei"
    private val neverQuiet = RoutineQuietSettings(
        quietStart = "00:00",
        quietEnd = "00:00",
        timeZone = taipei,
    )

    @Test
    fun resumedRoutineAfterLongApprovalWaitIsNotImmediatelyTimedOut() {
        val clock = FakeClock(t0)
        RoutineTestHarness(clock).use { harness ->
            val runner = ScriptedRunner()
            runner.onStart = { handle ->
                if (runner.started.size == 1) {
                    handle.finish(RoutineExecutionResult.waiting("approval-long", "session-r1"))
                }
            }
            val sink = RecordingResultSink()
            harness.machine.create(
                botId = "main",
                title = "Long Wait Routine",
                prompt = "Do work",
                schedule = RoutineSchedule.interval(60, timezone = taipei),
                now = t0,
                id = "r-long",
            )
            val runTimeoutMs = 600_000L
            val scheduler = RoutineScheduler(
                botId = "main",
                machine = harness.machine,
                inbox = harness.inbox,
                sink = sink,
                runner = runner,
                settingsProvider = { neverQuiet },
                clock = { harness.clock.now },
                runTimeoutMs = runTimeoutMs,
                cancelGraceMs = 5_000L,
            )

            // Trigger initial run at t1; it parks waiting for durable approval.
            val t1 = t0 + 3_600_000L
            clock.set(t1)
            scheduler.tick()
            assertEquals(1, runner.started.size)
            assertEquals(
                RoutineRunStatus.WAITING_APPROVAL,
                harness.machine.get("main", "r-long")!!.runState!!.status,
            )

            // User approves 15 minutes later (> 10 minute runTimeoutMs).
            val t2 = t1 + 900_000L
            clock.set(t2)
            scheduler.approvalResolved(
                approvalId = "approval-long",
                sessionId = "session-r1",
                allowed = true,
            )

            assertEquals(2, runner.started.size)
            val resumed = runner.started[1]
            assertEquals("approval-long", resumed.request.resumeApprovalId)
            assertEquals("session-r1", resumed.request.resumeSessionId)
            assertEquals("resumed run must not be killed immediately on launch", 0, resumed.cancelCalls)
            assertEquals(
                RoutineRunStatus.STARTED,
                harness.machine.get("main", "r-long")!!.runState!!.status,
            )

            // 5 minutes after resume is still inside the fresh 10 minute budget.
            clock.set(t2 + 300_000L)
            scheduler.tick()
            assertEquals(0, resumed.cancelCalls)

            // Resumed attempt completes normally and preserves original startedAt.
            resumed.finish(RoutineExecutionResult.success("completed after long approval"))
            scheduler.tick()

            val delivery = harness.machine.delivery("r-long:1", "main")
            assertNotNull(delivery)
            assertEquals(RoutineRunStatus.SUCCEEDED, delivery!!.resultStatus)
            assertEquals("completed after long approval", delivery.text)
            assertEquals("audit startedAt must keep original attempt start", t1, delivery.startedAt)
            assertEquals(1, sink.delivered.size)
        }
    }

    @Test
    fun resumedRoutineStillEnforcesTimeoutFromResumeTimestamp() {
        val clock = FakeClock(t0)
        RoutineTestHarness(clock).use { harness ->
            val runner = ScriptedRunner()
            runner.onStart = { handle ->
                if (runner.started.size == 1) {
                    handle.finish(RoutineExecutionResult.waiting("approval-timeout", "session-r2"))
                }
            }
            harness.machine.create(
                botId = "main",
                title = "Resumed Timeout Routine",
                prompt = "Do slow work",
                schedule = RoutineSchedule.interval(60, timezone = taipei),
                now = t0,
                id = "r-timeout",
            )
            val runTimeoutMs = 600_000L
            val scheduler = RoutineScheduler(
                botId = "main",
                machine = harness.machine,
                inbox = harness.inbox,
                sink = RecordingResultSink(),
                runner = runner,
                settingsProvider = { neverQuiet },
                clock = { harness.clock.now },
                runTimeoutMs = runTimeoutMs,
                cancelGraceMs = 5_000L,
            )

            val t1 = t0 + 3_600_000L
            clock.set(t1)
            scheduler.tick()

            val t2 = t1 + 900_000L
            clock.set(t2)
            scheduler.approvalResolved(
                approvalId = "approval-timeout",
                sessionId = "session-r2",
                allowed = true,
            )
            val resumed = runner.started[1]
            assertEquals(0, resumed.cancelCalls)

            // Once runTimeoutMs elapses after t2, the resumed run must time out.
            clock.set(t2 + runTimeoutMs)
            scheduler.tick()
            assertEquals(1, resumed.cancelCalls)

            clock.set(t2 + runTimeoutMs + 5_000L)
            scheduler.tick()
            val delivery = harness.machine.delivery("r-timeout:1", "main")!!
            assertEquals(RoutineRunStatus.TIMED_OUT, delivery.resultStatus)
            assertEquals(t1, delivery.startedAt)
            assertTrue(delivery.error!!.contains("timed out"))
        }
    }
}
