// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import org.junit.Assert.assertEquals
import org.junit.Test

class BotMcpWorkerRecoveryTest {
    private val old = "http://127.0.0.1:18890"
    private val rebound = "http://127.0.0.1:18891"

    @Test
    fun reboundOriginOnALiveIdleEngineRestartsTheWorker() {
        assertEquals(
            BotMcpWorkerRecovery.RESTART_ENGINE,
            BotMcpWorkerRecovery.decide(old, rebound, engineLive = true, turnRunning = false),
        )
    }

    @Test
    fun workerBootedWithoutAnEndpointRecoversOnceTheListenerIsLive() {
        assertEquals(
            BotMcpWorkerRecovery.RESTART_ENGINE,
            BotMcpWorkerRecovery.decide("", rebound, engineLive = true, turnRunning = false),
        )
    }

    /**
     * `turnRunning` is the *any-turn* guard the view model feeds from
     * `isAnyTurnBusy()`: a live Bot session turn over `DshBotSessionTransport`
     * arrives here exactly like a main chat turn
     * (`AppBotRuntimeCompositionTest`
     * `anActiveBotTurnDefersThePortChangeRestartUntilTheTurnSettles`).
     */
    @Test
    fun reboundOriginDuringATurnWaitsForTheTurnToSettle() {
        assertEquals(
            BotMcpWorkerRecovery.RESTART_WHEN_IDLE,
            BotMcpWorkerRecovery.decide(old, rebound, engineLive = true, turnRunning = true),
        )
    }

    @Test
    fun unchangedOriginNeverRestarts() {
        assertEquals(
            BotMcpWorkerRecovery.NONE,
            BotMcpWorkerRecovery.decide(old, old, engineLive = true, turnRunning = false),
        )
    }

    @Test
    fun noRestartBeforeFirstBootOrWhenRecoveryFailedOrEngineIsDown() {
        assertEquals(BotMcpWorkerRecovery.NONE, BotMcpWorkerRecovery.decide(null, rebound, true, false))
        assertEquals(BotMcpWorkerRecovery.NONE, BotMcpWorkerRecovery.decide(old, null, true, false))
        assertEquals(BotMcpWorkerRecovery.NONE, BotMcpWorkerRecovery.decide(old, rebound, false, false))
    }
}
