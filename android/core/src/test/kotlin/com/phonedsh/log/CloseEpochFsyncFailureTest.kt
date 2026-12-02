// Regression test for BUG-AND-402: closeEpoch fsync IOException must seal the log.
// SPDX-License-Identifier: MIT

package com.phonedsh.log

import com.phonedsh.platform.Durability
import com.phonedsh.platform.DurabilityLevel
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloseEpochFsyncFailureTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun fsyncFailureDuringCloseEpochSealsLogAndPreservesRecoverableWal() = runBlocking {
        val scenarios = listOf(
            "step1-materialized" to { paths: WalPaths ->
                { path: Path -> path == paths.materialized("/dsh/workspace/notes.txt").toAbsolutePath().normalize() }
            },
            "step3-segment" to { paths: WalPaths ->
                { path: Path -> path == paths.segment(WalSegmentName(1, 0)).toAbsolutePath().normalize() }
            },
            "step4-wal-dir" to { paths: WalPaths ->
                { path: Path -> path == paths.walDirectory.toAbsolutePath().normalize() }
            },
            "step5-root-dir" to { paths: WalPaths ->
                { path: Path -> path == paths.root.toAbsolutePath().normalize() }
            },
        )

        for ((label, matchTarget) in scenarios) {
            val root = temporary.newFolder(label).toPath()
            val paths = WalPaths(root)
            val failOnPath = matchTarget(paths)
            var armed = false
            val durability = InjectingDurability(
                delegate = RecordingDurability(root),
                shouldFailFsync = { path -> armed && failOnPath(path.toAbsolutePath().normalize()) },
                shouldFailAtomicReplace = { false },
            )
            val log = newLog(root, durability)
            assertTrue("$label: initial recover", log.recover() is RecoveryOutcome.Recovered)
            assertEquals(1L, log.appendMutation(writeMutation("/dsh/workspace/notes.txt", "before")).mseq)

            armed = true
            val closeError = assertThrowsLogException("$label: closeEpoch") {
                log.closeEpoch()
            }
            assertEquals("$label: closeEpoch failure code", LogFailure.SEGMENT_IO, closeError.failure)
            assertTrue("$label: cause is IOException", closeError.cause is IOException)

            val segmentPath = paths.segment(WalSegmentName(1, 0))
            val sizeAfterFailedClose = Files.size(segmentPath)

            // Subsequent writes and closes must be rejected immediately so no
            // mutation can ever be appended after an EpochClose record.
            val appendError = assertThrowsLogException("$label: follow-up appendMutation") {
                log.appendMutation(writeMutation("/dsh/workspace/after.txt", "must-not-write"))
            }
            assertEquals("$label: follow-up append failure code", LogFailure.SEGMENT_IO, appendError.failure)
            assertEquals(
                "$label: segment bytes must not grow after failed closeEpoch",
                sizeAfterFailedClose,
                Files.size(segmentPath),
            )

            val secondCloseError = assertThrowsLogException("$label: follow-up closeEpoch") {
                log.closeEpoch()
            }
            assertEquals("$label: follow-up close failure code", LogFailure.SEGMENT_IO, secondCloseError.failure)

            // Cold recovery with healthy durability must succeed cleanly (never WAL_CORRUPT).
            val reopened = newLog(root, RecordingDurability(root), bootId = BootId.random())
            val outcome = reopened.recover()
            assertTrue("$label: reopened recovery failed with $outcome", outcome is RecoveryOutcome.Recovered)
            assertEquals("$label: prior write preserved", "before", materializedText(paths, "/dsh/workspace/notes.txt"))
            assertNull("$label: rejected follow-up write absent", materializedText(paths, "/dsh/workspace/after.txt"))
        }
    }

    @Test
    fun atomicReplaceFailureDoesNotAdvanceManifestOrAllowFollowUpWrites() = runBlocking {
        val root = temporary.newFolder("step5-atomic-replace").toPath()
        val paths = WalPaths(root)
        var failReplace = false
        val durability = InjectingDurability(
            delegate = RecordingDurability(root),
            shouldFailFsync = { false },
            shouldFailAtomicReplace = { target ->
                failReplace && target.toAbsolutePath().normalize() == paths.manifestFile.toAbsolutePath().normalize()
            },
        )
        val log = newLog(root, durability)
        assertTrue(log.recover() is RecoveryOutcome.Recovered)
        assertEquals(1L, log.appendMutation(writeMutation("/dsh/workspace/a.txt", "v1")).mseq)
        log.closeEpoch()
        assertEquals(1, readManifest(paths).lastDurableEpoch)

        assertEquals(2L, log.appendMutation(writeMutation("/dsh/workspace/b.txt", "v2")).mseq)
        failReplace = true
        val closeError = assertThrowsLogException("atomicReplace failure") {
            log.closeEpoch()
        }
        assertEquals(LogFailure.SEGMENT_IO, closeError.failure)
        assertEquals(1, readManifest(paths).lastDurableEpoch)

        val appendError = assertThrowsLogException("follow-up append after atomicReplace failure") {
            log.appendMutation(writeMutation("/dsh/workspace/c.txt", "v3"))
        }
        assertEquals(LogFailure.SEGMENT_IO, appendError.failure)

        val reopened = newLog(root, RecordingDurability(root), bootId = BootId.random())
        val outcome = reopened.recover()
        assertTrue("reopened recovery failed with $outcome", outcome is RecoveryOutcome.Recovered)
        assertEquals("v2", materializedText(paths, "/dsh/workspace/b.txt"))
        assertNull(materializedText(paths, "/dsh/workspace/c.txt"))
    }

    private suspend fun assertThrowsLogException(label: String, block: suspend () -> Unit): LogException {
        try {
            block()
        } catch (error: LogException) {
            return error
        }
        fail("$label: expected LogException")
        throw AssertionError("unreachable")
    }

    private class InjectingDurability(
        private val delegate: RecordingDurability,
        private val shouldFailFsync: (Path) -> Boolean,
        private val shouldFailAtomicReplace: (Path) -> Boolean,
    ) : Durability {
        override fun level(): DurabilityLevel = delegate.level()

        override suspend fun fsyncPath(path: Path) {
            if (shouldFailFsync(path)) {
                throw IOException("injected fsync failure for $path")
            }
            delegate.fsyncPath(path)
        }

        override suspend fun atomicReplace(target: Path, write: (Path) -> Unit) {
            if (shouldFailAtomicReplace(target)) {
                throw IOException("injected atomicReplace failure for $target")
            }
            delegate.atomicReplace(target, write)
        }
    }
}
