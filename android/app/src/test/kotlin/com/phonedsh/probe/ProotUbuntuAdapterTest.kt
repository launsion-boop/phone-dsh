// phone-dsh — :app JVM test: the real proot adapter over fakes.
// SPDX-License-Identifier: MIT
//
// What these tests pin, without a device: the exact proot argv and environment
// the adapter hands the launcher, the `Refused` answers that must never start a
// process (`cwd` outside /dsh/workspace, a rootfs failure, a missing binary),
// exit/tail reporting with the approved empty manifest, `stop`'s true/false
// answer, and `readArtifact`'s range and path-escape refusals. The launcher,
// process and rootfs provider are fakes; no Android class is called.

package com.phonedsh.probe

import com.phonedsh.controller.ControllerBudgets
import com.phonedsh.dsh.localexec.MockUbuntuSeal
import com.phonedsh.dsh.localexec.UbuntuAdapterStatus
import com.phonedsh.dsh.localexec.UbuntuArtifactLine
import com.phonedsh.dsh.localexec.UbuntuArtifactState
import com.phonedsh.dsh.localexec.UbuntuExecRequest
import com.phonedsh.dsh.localexec.UbuntuFetch
import com.phonedsh.dsh.localexec.UbuntuIngest
import com.phonedsh.dsh.localexec.UbuntuJobLimits
import com.phonedsh.dsh.localexec.UbuntuJobState
import com.phonedsh.dsh.localexec.UbuntuStartAck
import com.phonedsh.dsh.localexec.UbuntuSubmit
import com.phonedsh.dsh.localexec.UbuntuVfsRefusal
import com.phonedsh.platform.Clock
import com.phonedsh.platform.Durability
import com.phonedsh.platform.android.ProotLaunchPlan
import com.phonedsh.platform.android.ProotLauncher
import com.phonedsh.platform.android.ProotRuntime
import com.phonedsh.platform.android.UbuntuProcess
import com.phonedsh.platform.android.UbuntuRootfsProvider
import com.phonedsh.platform.android.UbuntuRootfsResult
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProotUbuntuAdapterTest {
    private val clock = object : Clock {
        override fun nowMillis(): Long = System.nanoTime() / 1_000_000L
        override fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L
    }

    private fun nativeLibraryDir(): Path {
        val dir = Files.createTempDirectory("pdsh-proot-native")
        for (name in listOf(
            ProotRuntime.PROOT,
            ProotRuntime.LOADER,
            ProotRuntime.TALLOC,
            ProotRuntime.SHMEM,
        )) {
            val file = dir.resolve(name)
            Files.write(file, byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        }
        Files.setPosixFilePermissions(
            dir.resolve(ProotRuntime.PROOT),
            PosixFilePermissions.fromString("rwxr-xr-x"),
        )
        return dir
    }

    private fun fixture(
        rootfs: UbuntuRootfsProvider = FakeRootfs(UbuntuRootfsResult.Ready(Files.createTempDirectory("pdsh-rootfs"), "24.04.5")),
        lib: Path = nativeLibraryDir(),
        launcher: RecordingLauncher = RecordingLauncher(),
        stopGraceMs: Long = 30L,
        killGraceMs: Long = 30L,
        fileLimitBytes: Long = com.phonedsh.dsh.localexec.UbuntuJobLimits.DEFAULT_FILE_LIMIT_BYTES,
        maxArtifactEntries: Int = com.phonedsh.dsh.localexec.UbuntuJobLane.MANIFEST_MAX_ENTRIES,
        maxTotalArtifactBytes: Long = ProotUbuntuAdapter.DEFAULT_MAX_TOTAL_ARTIFACT_BYTES,
    ): Fixture {
        val jobs = Files.createTempDirectory("pdsh-ubuntu-jobs")
        val workspace = Files.createTempDirectory("pdsh-ubuntu-workspace")
        val runtime = ProotRuntime(lib, Files.createTempDirectory("pdsh-proot-tmp"), launcher)
        return Fixture(
            adapter = ProotUbuntuAdapter(
                rootfs = rootfs,
                runtime = runtime,
                hostWorkspace = workspace,
                jobsRoot = jobs,
                clock = clock,
                fileLimitBytes = fileLimitBytes,
                stopGraceMs = stopGraceMs,
                killGraceMs = killGraceMs,
                maxArtifactEntries = maxArtifactEntries,
                maxTotalArtifactBytes = maxTotalArtifactBytes,
            ),
            launcher = launcher,
            jobs = jobs,
            workspace = workspace,
            lib = lib,
        )
    }

    private data class Fixture(
        val adapter: ProotUbuntuAdapter,
        val launcher: RecordingLauncher,
        val jobs: Path,
        val workspace: Path,
        val lib: Path,
    )

    @Test
    fun start_hands_the_launcher_the_pinned_command_and_environment() = runBlocking {
        val f = fixture()
        val ack = f.adapter.start("uj-abc", listOf("uname", "-a"), "/dsh/workspace")
        assertEquals(UbuntuStartAck.Accepted, ack)
        val plan = assertNotNullPlan(f.launcher.plan)
        assertEquals(f.lib.resolve("libproot.so").toString(), plan.command[0])
        assertEquals("--kill-on-exit", plan.command[1])
        assertEquals("-0", plan.command[2])
        assertEquals("-r", plan.command[3])
        assertTrue(plan.command[4].contains("pdsh-rootfs"))
        assertEquals("-b", plan.command[5])
        assertEquals("${f.workspace}:/dsh/workspace", plan.command[6])
        assertEquals("-w", plan.command[7])
        assertEquals("/dsh/workspace", plan.command[8])
        assertEquals(listOf("uname", "-a"), plan.command.takeLast(2))
        assertEquals(
            f.lib.resolve("libproot_loader.so").toString(),
            plan.environment["PROOT_LOADER"],
        )
        assertEquals(f.lib.toString(), plan.environment["LD_LIBRARY_PATH"])
        assertTrue(plan.environment.getValue("PROOT_TMP_DIR").contains("pdsh-proot-tmp"))
        assertEquals("1", plan.environment["PROOT_NO_SECCOMP"])
        assertEquals(f.jobs.resolve("uj-abc/stdout"), f.launcher.stdout)
        assertEquals(f.jobs.resolve("uj-abc/stderr"), f.launcher.stderr)
    }

    @Test
    fun start_refuses_a_cwd_outside_the_one_workspace_root() = runBlocking {
        val f = fixture()
        for (cwd in listOf("/", "/etc", "/dsh/workspacex", "/dsh/workspace/../etc", "/dsh/workspace/..")) {
            val ack = f.adapter.start("uj-abc", listOf("uname"), cwd)
            assertEquals(
                cwd,
                UbuntuStartAck.Refused("cwd_outside_workspace"),
                ack,
            )
        }
        assertNull(f.launcher.plan)
    }

    @Test
    fun start_refuses_when_the_rootfs_is_not_ready() = runBlocking {
        val f = fixture(rootfs = FakeRootfs(UbuntuRootfsResult.Failed("sha256_mismatch")))
        assertEquals(
            UbuntuStartAck.Refused("sha256_mismatch"),
            f.adapter.start("uj-abc", listOf("uname"), "/dsh/workspace"),
        )
        assertNull(f.launcher.plan)
    }

    @Test
    fun start_refuses_when_a_proot_binary_is_missing() = runBlocking {
        val empty = Files.createTempDirectory("pdsh-proot-empty")
        val f = fixture(lib = empty)
        assertEquals(
            UbuntuStartAck.Refused("proot_missing"),
            f.adapter.start("uj-abc", listOf("uname"), "/dsh/workspace"),
        )
        assertNull(f.launcher.plan)
    }

    @Test
    fun poll_reports_running_then_the_exit_and_an_empty_manifest() = runBlocking {
        val f = fixture()
        f.adapter.start("uj-abc", listOf("uname", "-a"), "/dsh/workspace")
        Files.write(f.jobs.resolve("uj-abc/stdout"), "Linux localhost aarch64\n".toByteArray(StandardCharsets.UTF_8))
        Files.write(f.jobs.resolve("uj-abc/stderr"), "warn\n".toByteArray(StandardCharsets.UTF_8))
        val running = f.adapter.poll("uj-abc")
        assertTrue(running is UbuntuAdapterStatus.Running)
        assertTrue((running as UbuntuAdapterStatus.Running).logTail.contains("Linux localhost aarch64"))
        assertTrue(running.logTail.contains("warn"))

        f.launcher.process.exit = 0
        val exited = f.adapter.poll("uj-abc")
        assertTrue("expected Exited, was $exited", exited is UbuntuAdapterStatus.Exited)
        val done = exited as UbuntuAdapterStatus.Exited
        assertEquals(0, done.exitCode)
        assertTrue(done.logTail.contains("Linux localhost aarch64"))
        assertTrue(done.artifacts.isEmpty())
        assertEquals(UbuntuAdapterStatus.Gone, f.adapter.poll("uj-abc"))
    }

    @Test
    fun stop_is_true_only_when_an_exit_will_be_reported() = runBlocking {
        val cooperative = fixture()
        cooperative.adapter.start("uj-abc", listOf("uname"), "/dsh/workspace")
        cooperative.launcher.process.onTerminate = { cooperative.launcher.process.exit = 143 }
        assertTrue(cooperative.adapter.stop("uj-abc"))

        val stubborn = fixture()
        stubborn.adapter.start("uj-abc", listOf("uname"), "/dsh/workspace")
        assertFalse(stubborn.adapter.stop("uj-abc"))
        assertEquals(1, stubborn.launcher.process.terminateCalls)
        assertEquals(1, stubborn.launcher.process.killCalls)
        // The handle is intentionally kept: a poll after `unknown` still reports
        // the truth the moment the process does end.
        stubborn.launcher.process.exit = 137
        val late = stubborn.adapter.poll("uj-abc")
        assertTrue(late is UbuntuAdapterStatus.Exited)
        assertEquals(137, (late as UbuntuAdapterStatus.Exited).exitCode)
    }

    @Test
    fun read_artifact_reads_ranges_and_refuses_escapes() = runBlocking {
        val f = fixture()
        val artifacts = f.jobs.resolve("uj-abc/artifacts")
        Files.createDirectories(artifacts)
        Files.write(artifacts.resolve("ok.bin"), "0123456789".toByteArray(StandardCharsets.UTF_8))

        val middle = f.adapter.readArtifact("uj-abc", "ok.bin", 2, 3)
        assertNotNull(middle)
        assertEquals("234", String(middle!!.bytes, StandardCharsets.UTF_8))
        assertFalse(middle.eof)

        val tail = f.adapter.readArtifact("uj-abc", "ok.bin", 8, 16)
        assertNotNull(tail)
        assertEquals("89", String(tail!!.bytes, StandardCharsets.UTF_8))
        assertTrue(tail.eof)

        assertNull(f.adapter.readArtifact("uj-abc", "ok.bin", 99, 1))
        assertNull(f.adapter.readArtifact("uj-abc", "ok.bin", -1, 1))
        assertNull(f.adapter.readArtifact("uj-abc", "../stdout", 0, 1))
        assertNull(f.adapter.readArtifact("uj-abc", "missing.bin", 0, 1))

        // A symlink inside artifacts/ must not be followed to an outside file.
        val outside = Files.createTempFile("pdsh-proot-outside", ".txt")
        Files.write(outside, "secret".toByteArray(StandardCharsets.UTF_8))
        Files.createSymbolicLink(artifacts.resolve("link.bin"), outside)
        assertNull(f.adapter.readArtifact("uj-abc", "link.bin", 0, 10))
    }

    @Test
    fun poll_scans_regular_artifacts_with_real_size_and_sha256_and_supports_fetch() = runBlocking {
        val f = fixture()
        assertEquals(UbuntuStartAck.Accepted, f.adapter.start("uj-art1", listOf("make"), "/dsh/workspace"))
        val artifacts = f.jobs.resolve("uj-art1/artifacts")
        val alphaBytes = "alpha-payload".toByteArray(StandardCharsets.UTF_8)
        val betaBytes = ByteArray(1024) { (it % 251).toByte() }
        Files.write(artifacts.resolve("z-beta.bin"), betaBytes)
        Files.write(artifacts.resolve("a-alpha.txt"), alphaBytes)

        f.launcher.process.exit = 0
        val exited = f.adapter.poll("uj-art1") as UbuntuAdapterStatus.Exited
        assertEquals(0, exited.exitCode)
        assertEquals(listOf("a-alpha.txt", "z-beta.bin"), exited.artifacts.map { it.name })
        assertEquals(alphaBytes.size.toLong(), exited.artifacts[0].bytes)
        assertEquals(sha256Hex(alphaBytes), exited.artifacts[0].sha256)
        assertEquals(betaBytes.size.toLong(), exited.artifacts[1].bytes)
        assertEquals(sha256Hex(betaBytes), exited.artifacts[1].sha256)

        val fetched = f.adapter.readArtifact("uj-art1", "a-alpha.txt", 0, 64)
        assertNotNull(fetched)
        assertEquals("alpha-payload", String(fetched!!.bytes, StandardCharsets.UTF_8))
        assertTrue(fetched.eof)
    }

    @Test
    fun poll_and_read_artifact_reject_symlinks_subdirectories_and_bad_names() = runBlocking {
        val f = fixture()
        assertEquals(UbuntuStartAck.Accepted, f.adapter.start("uj-sec1", listOf("sh"), "/dsh/workspace"))
        val artifacts = f.jobs.resolve("uj-sec1/artifacts")
        val hostSecret = Files.createTempFile("pdsh-host-secret", ".txt")
        Files.write(hostSecret, "TOP_SECRET".toByteArray(StandardCharsets.UTF_8))

        Files.write(artifacts.resolve("safe.txt"), "ok".toByteArray(StandardCharsets.UTF_8))
        Files.createSymbolicLink(artifacts.resolve("steal.txt"), hostSecret)
        Files.createDirectories(artifacts.resolve("nested"))
        Files.write(artifacts.resolve("nested/inside.txt"), "nope".toByteArray(StandardCharsets.UTF_8))
        Files.write(artifacts.resolve("bad name.txt"), "illegal".toByteArray(StandardCharsets.UTF_8))

        f.launcher.process.exit = 0
        val exited = f.adapter.poll("uj-sec1") as UbuntuAdapterStatus.Exited
        assertEquals(listOf("safe.txt"), exited.artifacts.map { it.name })
        assertNull(f.adapter.readArtifact("uj-sec1", "steal.txt", 0, 16))
        assertNull(f.adapter.readArtifact("uj-sec1", "nested", 0, 16))

        // Replacing `artifacts/` itself with a symlink must fail poll and refuse readArtifact.
        val f2 = fixture()
        assertEquals(UbuntuStartAck.Accepted, f2.adapter.start("uj-sec2", listOf("sh"), "/dsh/workspace"))
        val outsideDir = Files.createTempDirectory("pdsh-outside-dir")
        Files.write(outsideDir.resolve("leak.txt"), "secret".toByteArray(StandardCharsets.UTF_8))
        val artifactsDir2 = f2.jobs.resolve("uj-sec2/artifacts")
        Files.delete(artifactsDir2)
        Files.createSymbolicLink(artifactsDir2, outsideDir)

        f2.launcher.process.exit = 0
        val failed = f2.adapter.poll("uj-sec2")
        assertTrue("expected Failed for symlinked artifacts dir, got $failed", failed is UbuntuAdapterStatus.Failed)
        assertEquals("invalid_artifacts_dir", (failed as UbuntuAdapterStatus.Failed).reason)
        assertNull(f2.adapter.readArtifact("uj-sec2", "leak.txt", 0, 16))
    }

    @Test
    fun poll_reports_oversized_file_without_hashing_and_read_artifact_enforces_file_limit() = runBlocking {
        val f = fixture(fileLimitBytes = 16L)
        assertEquals(UbuntuStartAck.Accepted, f.adapter.start("uj-lim1", listOf("sh"), "/dsh/workspace"))
        val artifacts = f.jobs.resolve("uj-lim1/artifacts")
        val smallBytes = ByteArray(16) { 1 }
        Files.write(artifacts.resolve("small.bin"), smallBytes)
        Files.write(artifacts.resolve("huge.bin"), ByteArray(17) { 2 })

        f.launcher.process.exit = 0
        val exited = f.adapter.poll("uj-lim1") as UbuntuAdapterStatus.Exited
        assertEquals(
            listOf(
                UbuntuArtifactLine(name = "huge.bin", bytes = 17L, sha256 = null),
                UbuntuArtifactLine(name = "small.bin", bytes = 16L, sha256 = sha256Hex(smallBytes)),
            ),
            exited.artifacts,
        )
        assertNotNull(f.adapter.readArtifact("uj-lim1", "small.bin", 0, 32))
        assertNull(f.adapter.readArtifact("uj-lim1", "huge.bin", 0, 32))
    }

    @Test
    fun poll_fails_on_entry_count_overflow_and_reports_over_budget_entries_without_hashing() = runBlocking {
        val countFixture = fixture(maxArtifactEntries = 2)
        assertEquals(UbuntuStartAck.Accepted, countFixture.adapter.start("uj-cnt1", listOf("sh"), "/dsh/workspace"))
        val dir1 = countFixture.jobs.resolve("uj-cnt1/artifacts")
        Files.write(dir1.resolve("a.txt"), "1".toByteArray())
        Files.write(dir1.resolve("b.txt"), "2".toByteArray())
        Files.write(dir1.resolve("c.txt"), "3".toByteArray())
        countFixture.launcher.process.exit = 0
        val tooMany = countFixture.adapter.poll("uj-cnt1")
        assertEquals(UbuntuAdapterStatus.Failed("too_many_artifacts"), tooMany)

        val budgetFixture = fixture(fileLimitBytes = 64L, maxTotalArtifactBytes = 50L)
        assertEquals(UbuntuStartAck.Accepted, budgetFixture.adapter.start("uj-bud1", listOf("sh"), "/dsh/workspace"))
        val dir2 = budgetFixture.jobs.resolve("uj-bud1/artifacts")
        val firstBytes = ByteArray(30) { 1 }
        Files.write(dir2.resolve("a.bin"), firstBytes)
        Files.write(dir2.resolve("b.bin"), ByteArray(25) { 2 })
        budgetFixture.launcher.process.exit = 0
        val exited = budgetFixture.adapter.poll("uj-bud1") as UbuntuAdapterStatus.Exited
        assertEquals(
            listOf(
                UbuntuArtifactLine(name = "a.bin", bytes = 30L, sha256 = sha256Hex(firstBytes)),
                UbuntuArtifactLine(name = "b.bin", bytes = 25L, sha256 = null),
            ),
            exited.artifacts,
        )
    }

    @Test
    fun lane_over_proot_adapter_transitions_oversized_artifact_to_ingest_refused_with_vfs_refused() = runBlocking {
        val f = fixture(fileLimitBytes = UbuntuJobLimits.DEFAULT_FILE_LIMIT_BYTES)
        val storeRoot = Files.createTempDirectory("pdsh-proot-lane-store")
        val durability = object : Durability {
            override suspend fun fsyncPath(path: Path) = Unit
            override suspend fun atomicReplace(target: Path, write: (Path) -> Unit) {
                Files.createDirectories(target.parent)
                val temp = target.resolveSibling("${target.fileName}.tmp")
                write(temp)
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            override fun level(): com.phonedsh.platform.DurabilityLevel =
                com.phonedsh.platform.DurabilityLevel.LEVEL_1_PROCESS_KILL
        }
        val session = ProotUbuntuSession(
            clock = clock,
            adapter = f.adapter,
            seal = MockUbuntuSeal(),
            storeRoot = storeRoot,
            durability = durability,
            budgets = ControllerBudgets.forTier(ControllerBudgets.DEFAULT_TIER),
        )
        try {
            val lane = session.lane()
            val oversizedBytes = UbuntuJobLimits.DEFAULT_FILE_LIMIT_BYTES + 1L
            val smallBytes = "ok-artifact".toByteArray(StandardCharsets.UTF_8)
            f.launcher.onLaunched = { stdout ->
                val artifactsDir = stdout.parent.resolve("artifacts")
                Files.createDirectories(artifactsDir)
                Files.write(artifactsDir.resolve("a-ok.txt"), smallBytes)
                FileChannel.open(
                    artifactsDir.resolve("z-oversized.bin"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                ).use { channel ->
                    channel.position(oversizedBytes - 1L)
                    channel.write(java.nio.ByteBuffer.wrap(byteArrayOf(1)))
                }
                f.launcher.process.exit = 0
            }

            val submitted = lane.submit(
                UbuntuExecRequest(
                    env = ProotUbuntuAdapter.DEFAULT_ENV,
                    argv = listOf("build-artifacts"),
                    cwd = "/dsh/workspace",
                ),
            )
            assertTrue("expected Accepted, got $submitted", submitted is UbuntuSubmit.Accepted)
            val jobId = (submitted as UbuntuSubmit.Accepted).job.jobId

            val terminal = withTimeout(5_000L) {
                while (true) {
                    val status = lane.status(jobId)
                    if (status != null && status.terminal) break
                    delay(10L)
                }
                lane.status(jobId)!!
            }

            assertEquals("ingestRefused", terminal.state.wire)
            assertEquals(UbuntuJobState.INGEST_REFUSED, terminal.state)
            assertEquals(0, terminal.exitCode)
            assertNull("ingestRefused is not a job failure", terminal.failure)
            assertEquals(2, terminal.artifacts.size)

            val okArtifact = terminal.artifact("a-ok.txt")!!
            assertEquals(UbuntuArtifactState.AVAILABLE, okArtifact.state)
            assertEquals(smallBytes.size.toLong(), okArtifact.bytes)
            assertEquals(sha256Hex(smallBytes), okArtifact.sha256)
            assertNull(okArtifact.refusal)

            val refusedArtifact = terminal.artifact("z-oversized.bin")!!
            assertEquals(UbuntuArtifactState.REFUSED, refusedArtifact.state)
            assertEquals(oversizedBytes, refusedArtifact.bytes)
            assertNull("oversized artifact must not be hashed", refusedArtifact.sha256)
            val refusal = assertNotNullRefusal(refusedArtifact.refusal)
            assertEquals(UbuntuVfsRefusal.CODE, refusal.code)
            assertEquals("VFS_REFUSED", refusal.code)
            assertEquals(UbuntuVfsRefusal.FILE_TOO_LARGE, refusal.reason)
            assertEquals(UbuntuJobLimits.DEFAULT_FILE_LIMIT_BYTES, refusal.limit)
            assertEquals(oversizedBytes, refusal.bytes)

            val fetchOutcome = lane.fetchChunk(jobId, "z-oversized.bin", 0L)
            assertTrue("expected UbuntuFetch.Refused, got $fetchOutcome", fetchOutcome is UbuntuFetch.Refused)
            assertEquals("VFS_REFUSED", (fetchOutcome as UbuntuFetch.Refused).refusal.code)

            val ingestOutcome = lane.ingest(jobId, "z-oversized.bin")
            assertTrue("expected UbuntuIngest.Refused, got $ingestOutcome", ingestOutcome is UbuntuIngest.Refused)
            assertEquals("VFS_REFUSED", (ingestOutcome as UbuntuIngest.Refused).refusal.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun cleanup_orphan_jobs_preserves_live_kept_json_and_never_follows_symlinks() = runBlocking {
        val f = fixture()
        assertEquals(UbuntuStartAck.Accepted, f.adapter.start("uj-live", listOf("sleep"), "/dsh/workspace"))

        val orphan = f.jobs.resolve("uj-orphan")
        Files.createDirectories(orphan.resolve("artifacts"))
        Files.write(orphan.resolve("stdout"), "old".toByteArray())
        val externalTarget = Files.createTempFile("pdsh-external-keep", ".txt")
        Files.write(externalTarget, "must-survive".toByteArray())
        Files.createSymbolicLink(orphan.resolve("artifacts/ext-link"), externalTarget)

        val kept = f.jobs.resolve("uj-kept")
        Files.createDirectories(kept.resolve("artifacts"))
        val jsonRecord = f.jobs.resolve("uj-orphan.json")
        Files.write(jsonRecord, """{"jobId":"uj-orphan"}""".toByteArray())

        val externalDir = Files.createTempDirectory("pdsh-external-dir")
        val externalMarker = externalDir.resolve("marker.txt")
        Files.write(externalMarker, "keep".toByteArray())
        Files.createSymbolicLink(f.jobs.resolve("uj-symlink-dir"), externalDir)

        val removed = f.adapter.cleanupOrphanJobs(keepJobIds = setOf("uj-kept"))
        assertEquals(1, removed)
        assertFalse(Files.exists(orphan, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(f.jobs.resolve("uj-live")))
        assertTrue(Files.exists(kept))
        assertTrue("must never delete sibling job JSON store files", Files.exists(jsonRecord))
        assertTrue("must never follow symlink inside orphan dir", Files.exists(externalTarget))
        assertTrue("must never follow symlinked job dir", Files.exists(externalMarker))
    }

    @Test
    fun purge_rootfs_refuses_while_running_and_deletes_when_idle_or_forced() = runBlocking {
        val rootfs = FakeRootfs(
            result = UbuntuRootfsResult.Ready(Files.createTempDirectory("pdsh-rootfs"), "24.04.5"),
            version = "24.04.5",
        )
        val f = fixture(rootfs = rootfs)
        assertEquals("24.04.5", f.adapter.installedRootfsVersion())

        // Start a cooperative job: non-forced purge must refuse.
        assertEquals(UbuntuStartAck.Accepted, f.adapter.start("uj-run1", listOf("sh"), "/dsh/workspace"))
        val orphan = f.jobs.resolve("uj-stale")
        Files.createDirectories(orphan)
        assertFalse(f.adapter.purgeRootfs(forceStopRunning = false))
        assertEquals(0, rootfs.deleteCalls)

        // Forced purge stops cooperative job, sweeps orphan dir, and deletes rootfs.
        f.launcher.process.onTerminate = { f.launcher.process.exit = 143 }
        assertTrue(f.adapter.purgeRootfs(forceStopRunning = true))
        assertEquals(1, rootfs.deleteCalls)
        assertFalse(Files.exists(orphan))

        // Forced purge with stubborn process that refuses to exit must fail without deleting rootfs.
        val rootfs2 = FakeRootfs(
            result = UbuntuRootfsResult.Ready(Files.createTempDirectory("pdsh-rootfs2"), "24.04.5"),
            version = "24.04.5",
        )
        val stubborn = fixture(rootfs = rootfs2)
        assertEquals(UbuntuStartAck.Accepted, stubborn.adapter.start("uj-stuck", listOf("sh"), "/dsh/workspace"))
        assertFalse(stubborn.adapter.purgeRootfs(forceStopRunning = true))
        assertEquals(0, rootfs2.deleteCalls)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun assertNotNullPlan(plan: ProotLaunchPlan?): ProotLaunchPlan {
        assertNotNull(plan)
        return plan!!
    }

    private fun assertNotNullRefusal(refusal: UbuntuVfsRefusal?): UbuntuVfsRefusal {
        assertNotNull(refusal)
        return refusal!!
    }

    // ------------------------------------------------------------- fakes

    private class FakeRootfs(
        private val result: UbuntuRootfsResult,
        private val version: String? = null,
    ) : UbuntuRootfsProvider {
        var deleteCalls: Int = 0
            private set

        override suspend fun ensureInstalled(): UbuntuRootfsResult = result
        override fun installedVersion(): String? = version
        override suspend fun delete() {
            deleteCalls += 1
        }
    }

    private class RecordingLauncher : ProotLauncher {
        var plan: ProotLaunchPlan? = null
        var stdout: Path? = null
        var stderr: Path? = null
        var onLaunched: ((Path) -> Unit)? = null
        val process = FakeProcess()

        override suspend fun launch(plan: ProotLaunchPlan, stdout: Path, stderr: Path): UbuntuProcess {
            this.plan = plan
            this.stdout = stdout
            this.stderr = stderr
            Files.createDirectories(stdout.parent)
            Files.createFile(stdout)
            Files.createFile(stderr)
            onLaunched?.invoke(stdout)
            return process
        }
    }

    private class FakeProcess : UbuntuProcess {
        override val pid: Long = 4242L
        var exit: Int? = null
        var terminateCalls: Int = 0
        var killCalls: Int = 0
        var onTerminate: (() -> Unit)? = null
        var onKill: (() -> Unit)? = null

        override fun exitCodeOrNull(): Int? = exit
        override suspend fun awaitExit(): Int = exit ?: 0
        override fun terminate() {
            terminateCalls += 1
            onTerminate?.invoke()
        }

        override fun kill() {
            killCalls += 1
            onKill?.invoke()
        }
    }
}
