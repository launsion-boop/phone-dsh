// SPDX-License-Identifier: MIT
package com.phonedsh.domain.connector

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for BUG-AND-207:
 * - `stop()` must not pollute `snapshot.failure` with a `CancellationException`
 *   read failure, and a subsequent `start(scope)` must resume the live pump.
 * - A failed initial `readHistory()` must allow retrying via `start(scope)`.
 * - Cancelling `loadEarlier()` mid-flight must clear `loadingEarlier` without
 *   publishing a fake read failure.
 */
class DeviceSessionSourceReentryRegressionTest {
    @Test
    fun stopDoesNotPublishCancellationFailureAndRestartResumesLiveStream() = runBlocking {
        val stream = MutableSharedFlow<DeviceLiveEvent>(extraBufferCapacity = 16)
        val liveSubscriptions = ArrayList<Long?>()
        var readCount = 0
        val transport = object : ReadOnlyDeviceSessionTransport {
            override suspend fun readHistory(
                sessionId: String,
                request: DeviceHistoryRequest,
            ): DeviceHistoryPage {
                readCount += 1
                return DeviceHistoryPage(
                    records = listOf(
                        DeviceTranscriptRecord.AssistantMessage(
                            seq = 1,
                            blocks = listOf(DeviceContentBlock.Text("durable row")),
                            turn = 1,
                        ),
                    ),
                    hasMore = false,
                )
            }

            override fun liveEvents(sessionId: String, afterSeq: Long?): Flow<DeviceLiveEvent> = flow {
                liveSubscriptions += afterSeq
                stream.collect { event ->
                    val seq = event.seq
                    if (seq == null || afterSeq == null || seq > afterSeq) {
                        emit(event)
                    }
                }
            }
        }

        val source = DeviceSessionSource("dev-1", "s-1", "Living Room", transport)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            source.start(scope1)
            assertEquals(1, readCount)
            assertEquals(DeviceSessionStatus.READY, source.snapshot.value.status)
            assertNull(source.snapshot.value.failure)

            assertTrue(stream.tryEmit(DeviceLiveEvent.AssistantMessage("first live", seq = 2)))
            assertEquals(listOf("first live"), source.snapshot.value.live.map { it.text })

            // Leaving the page stops the live pump; cancellation must not become a failure.
            source.stop()
            val afterStop = source.snapshot.value
            assertEquals(DeviceSessionStatus.READY, afterStop.status)
            assertNull("stop() must not record a fake read failure", afterStop.failure)
            assertEquals(listOf("durable row"), afterStop.durable.map { it.text })
            assertEquals(listOf("first live"), afterStop.live.map { it.text })

            // Re-entering the page restarts only the live pump and keeps existing transcript.
            source.start(scope2)
            assertEquals("re-entry must not re-read history", 1, readCount)
            assertEquals(listOf<Long?>(1L, 2L), liveSubscriptions)

            assertTrue(stream.tryEmit(DeviceLiveEvent.AssistantMessage("second live", seq = 3)))
            val afterRestart = source.snapshot.value
            assertNull(afterRestart.failure)
            assertEquals(listOf("first live", "second live"), afterRestart.live.map { it.text })
            assertEquals(3, afterRestart.items.size)
        } finally {
            source.stop()
            scope1.cancel()
            scope2.cancel()
        }
    }

    @Test
    fun failedInitialHistoryReadCanBeRetriedOnNextStart() = runBlocking {
        var readCount = 0
        val transport = object : ReadOnlyDeviceSessionTransport {
            override suspend fun readHistory(
                sessionId: String,
                request: DeviceHistoryRequest,
            ): DeviceHistoryPage {
                readCount += 1
                if (readCount == 1) throw IllegalStateException("network offline")
                return DeviceHistoryPage(
                    records = listOf(
                        DeviceTranscriptRecord.AssistantMessage(
                            seq = 1,
                            blocks = listOf(DeviceContentBlock.Text("loaded on retry")),
                            turn = 1,
                        ),
                    ),
                    hasMore = false,
                )
            }

            override fun liveEvents(sessionId: String, afterSeq: Long?): Flow<DeviceLiveEvent> = flow {
                emit(DeviceLiveEvent.AssistantMessage("live after retry", seq = 2))
                kotlinx.coroutines.awaitCancellation()
            }
        }

        val source = DeviceSessionSource("dev-2", "s-2", "Gateway", transport)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            source.start(scope)
            assertEquals(1, readCount)
            assertEquals(DeviceSessionStatus.FAILED, source.snapshot.value.status)
            assertEquals(DeviceSessionFailure.Read("network offline"), source.snapshot.value.failure)

            source.start(scope)
            val recovered = source.snapshot.value
            assertEquals(2, readCount)
            assertEquals(DeviceSessionStatus.READY, recovered.status)
            assertNull(recovered.failure)
            assertEquals(listOf("loaded on retry"), recovered.durable.map { it.text })
            assertEquals(listOf("live after retry"), recovered.live.map { it.text })
        } finally {
            source.stop()
            scope.cancel()
        }
    }

    @Test
    fun cancellingLoadEarlierClearsLoadingFlagWithoutFakeFailure() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var readCount = 0
        val transport = object : ReadOnlyDeviceSessionTransport {
            override suspend fun readHistory(
                sessionId: String,
                request: DeviceHistoryRequest,
            ): DeviceHistoryPage {
                readCount += 1
                if (readCount == 1) {
                    return DeviceHistoryPage(
                        records = listOf(
                            DeviceTranscriptRecord.AssistantMessage(
                                seq = 5,
                                blocks = listOf(DeviceContentBlock.Text("row 5")),
                                turn = 5,
                            ),
                        ),
                        hasMore = true,
                    )
                }
                gate.await()
                return DeviceHistoryPage(records = emptyList(), hasMore = false)
            }

            override fun liveEvents(sessionId: String, afterSeq: Long?): Flow<DeviceLiveEvent> =
                flow { }
        }

        val source = DeviceSessionSource("dev-3", "s-3", "Gateway", transport)
        source.start()
        assertTrue(source.snapshot.value.hasMore)

        val loader = launch(Dispatchers.Unconfined) {
            source.loadEarlier()
        }
        assertTrue(source.snapshot.value.loadingEarlier)
        loader.cancel()
        loader.join()

        assertFalse("loadingEarlier must reset on cancellation", source.snapshot.value.loadingEarlier)
        assertNull("cancellation must not surface as a read failure", source.snapshot.value.failure)
    }
}
