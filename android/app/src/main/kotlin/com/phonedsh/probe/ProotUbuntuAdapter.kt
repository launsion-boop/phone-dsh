// phone-dsh — :app / com.phonedsh.probe: the real proot-backed Ubuntu adapter.
// SPDX-License-Identifier: MIT
//
// ---- what this adapter is --------------------------------------------------
// The `UbuntuAdapter` implementation the composition root injects into
// `HostUbuntuSession`. It owns exactly the four environment questions
// bridge.md §12.1 leaves to an adapter: start the command, report what happened,
// stop it, and read an artifact range. The lane still owns admission, the state
// machine, the seal, limits and the durable record.
//
// ---- artifact manifest & lifecycle governance ------------------------------
// `start` ensures the pinned rootfs (downloading on first use) and launches
// Termux proot with the plan `ProotRuntime` builds. `poll` observes the exit
// code, returns the log tails, and securely scans `jobDir/artifacts/` using
// `LinkOption.NOFOLLOW_LINKS` (single-level lexicographic regular files,
// verifying real-path containment, max entry count, bounded streaming SHA-256,
// and reporting oversized or over-budget entries with `sha256 = null` so
// `UbuntuJobLane` applies the normative bridge.md §12.7 `ingestRefused` /
// `VFS_REFUSED` precheck without truncating or failing the job). `stop` kills
// the process group. `readArtifact` reads bounded ranges with `O_NOFOLLOW` and
// `fileLimitBytes` enforcement. `cleanupOrphanJobs` and `purgeRootfs` govern
// leftover job trees and downloaded rootfs storage safely without following
// symlinks.
//
// `egress = false` and `authorityExited = "worker-vfs"` are bridge.md §12.5's
// local pair. The guest shares the device network, so a command that opens a
// socket *can* send bytes; the honest reading of that fact is a remaining risk
// in the receipt, not an `egress = true` that the contract reserves for a cloud
// adapter (and whose invariant requires `authorityExited = "device"`).
//
// ---- failure mapping -------------------------------------------------------
// Any failure before the process exists is `UbuntuStartAck.Refused`, never an
// exception: the lane then records `not_started` truthfully. A failure after
// the process started is `UbuntuAdapterStatus.Failed`; a vanished handle is
// `Gone`, which the lane reports as `adapter_gone` rather than inventing an
// exit code.

package com.phonedsh.probe

import com.phonedsh.dsh.localexec.UbuntuAdapter
import com.phonedsh.dsh.localexec.UbuntuAdapterStatus
import com.phonedsh.dsh.localexec.UbuntuArtifactChunk
import com.phonedsh.dsh.localexec.UbuntuArtifactLine
import com.phonedsh.dsh.localexec.UbuntuArtifactRecord
import com.phonedsh.dsh.localexec.UbuntuJobLane
import com.phonedsh.dsh.localexec.UbuntuJobLimits
import com.phonedsh.dsh.localexec.UbuntuJobRecord
import com.phonedsh.dsh.localexec.UbuntuStartAck
import com.phonedsh.platform.Clock
import com.phonedsh.platform.android.ProotRuntime
import com.phonedsh.platform.android.UbuntuProcess
import com.phonedsh.platform.android.UbuntuRootfsProvider
import com.phonedsh.platform.android.UbuntuRootfsResult
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * The real local environment (see the file header).
 *
 * @param rootfs the pinned Ubuntu Base store; `start` ensures it is installed.
 * @param runtime the process runtime over the four Termux binaries.
 * @param hostWorkspace the host directory bound at `/dsh/workspace`.
 * @param jobsRoot one directory per job (`stdout`, `stderr`, `artifacts/`).
 * @param clock wall time for the stop grace windows.
 */
class ProotUbuntuAdapter(
    override val env: String = DEFAULT_ENV,
    private val rootfs: UbuntuRootfsProvider,
    private val runtime: ProotRuntime,
    private val hostWorkspace: Path,
    private val jobsRoot: Path,
    private val clock: Clock,
    private val logger: (String) -> Unit = {},
    override val egress: Boolean = false,
    override val authorityExited: String = UbuntuJobRecord.AUTHORITY_WORKER_VFS,
    override val fileLimitBytes: Long = UbuntuJobLimits.DEFAULT_FILE_LIMIT_BYTES,
    override val rssLimitBytes: Long? = null,
    private val stopGraceMs: Long = STOP_GRACE_MS,
    private val killGraceMs: Long = KILL_GRACE_MS,
    private val maxArtifactEntries: Int = UbuntuJobLane.MANIFEST_MAX_ENTRIES,
    private val maxTotalArtifactBytes: Long = DEFAULT_MAX_TOTAL_ARTIFACT_BYTES,
) : UbuntuAdapter {

    /** True when every proot binary is present and executable. */
    val available: Boolean get() = runtime.isAvailable()

    /** The token the probe reports when [available] is false. */
    val unavailableReason: String? get() = runtime.unavailableReason()

    /** The currently installed Ubuntu rootfs version, or `null` when absent. */
    fun installedRootfsVersion(): String? = rootfs.installedVersion()

    private val processes = ConcurrentHashMap<String, RunningJob>()

    override suspend fun start(jobId: String, argv: List<String>, cwd: String): UbuntuStartAck {
        if (argv.isEmpty()) return UbuntuStartAck.Refused("empty_argv")
        if (!UbuntuJobRecord.JOB_ID.matches(jobId)) return UbuntuStartAck.Refused("invalid_job_id")
        if (!isGuestWorkspace(cwd)) return UbuntuStartAck.Refused("cwd_outside_workspace")
        if (!available) return UbuntuStartAck.Refused(runtime.unavailableReason() ?: "proot_unavailable")
        val installed = try {
            rootfs.ensureInstalled()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger("ubuntu proot: rootfs ensure failed (${failure.javaClass.simpleName})")
            return UbuntuStartAck.Refused("rootfs_unavailable")
        }
        val ready = when (installed) {
            is UbuntuRootfsResult.Failed -> {
                logger("ubuntu proot: rootfs refused (${installed.reason})")
                return UbuntuStartAck.Refused(installed.reason)
            }

            is UbuntuRootfsResult.Ready -> installed
        }
        val jobDir = jobsRoot.resolve(jobId)
        val stdout = jobDir.resolve("stdout")
        val stderr = jobDir.resolve("stderr")
        return try {
            Files.createDirectories(jobDir.resolve(ARTIFACTS))
            val process = runtime.launch(
                rootfs = ready.rootfs,
                hostWorkspace = hostWorkspace,
                cwd = cwd,
                argv = argv,
                stdout = stdout,
                stderr = stderr,
            )
            processes[jobId] = RunningJob(process, stdout, stderr)
            UbuntuStartAck.Accepted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Before the process exists nothing ran: a refusal, not a job
            // failure, so the lane can write `not_started`.
            logger("ubuntu proot: launch failed (${failure.javaClass.simpleName})")
            UbuntuStartAck.Refused("proot_launch_failed")
        }
    }

    override suspend fun poll(jobId: String): UbuntuAdapterStatus {
        val job = processes[jobId] ?: return UbuntuAdapterStatus.Gone
        val exitCode = job.process.exitCodeOrNull() ?: return UbuntuAdapterStatus.Running(tail(job))
        processes.remove(jobId, job)
        return when (val scan = scanArtifacts(jobId)) {
            is ArtifactScanResult.Ok -> UbuntuAdapterStatus.Exited(
                exitCode = exitCode,
                logTail = tail(job),
                artifacts = scan.artifacts,
            )

            is ArtifactScanResult.Failed -> UbuntuAdapterStatus.Failed(scan.reason)
        }
    }

    override suspend fun stop(jobId: String): Boolean {
        val job = processes[jobId] ?: return false
        job.process.terminate()
        val gracefulAt = clock.nowMillis() + stopGraceMs
        while (clock.nowMillis() < gracefulAt) {
            if (job.process.exitCodeOrNull() != null) return true
            delay(POLL_INTERVAL_MS)
        }
        // The lane's drain window is bounded; a second forceful attempt keeps
        // the answer honest ("will an exit be reported?") instead of claiming
        // success because a SIGTERM was sent.
        job.process.kill()
        val forcedAt = clock.nowMillis() + killGraceMs
        while (clock.nowMillis() < forcedAt) {
            if (job.process.exitCodeOrNull() != null) return true
            delay(POLL_INTERVAL_MS)
        }
        logger("ubuntu proot: $jobId did not report an exit after SIGKILL")
        return false
    }

    override suspend fun readArtifact(
        jobId: String,
        name: String,
        offset: Long,
        length: Int,
    ): UbuntuArtifactChunk? {
        if (!UbuntuJobRecord.JOB_ID.matches(jobId)) return null
        if (!UbuntuArtifactRecord.NAME.matches(name) || name == "." || name == "..") return null
        if (offset < 0 || length < 0 || length > UbuntuJobLimits.FETCH_CHUNK_BYTES) return null
        val dir = resolveSafeArtifactsDir(jobId) ?: return null
        val file = dir.resolve(name).normalize()
        if (file.parent != dir) return null
        // A guest-created symlink is not an artifact: refuse to follow it out
        // of the job directory.
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        val size = try {
            Files.size(file)
        } catch (_: IOException) {
            return null
        }
        if (size > fileLimitBytes || offset > size) return null
        val end = minOf(offset + length, size)
        if (end < offset) return null
        val count = (end - offset).toInt()
        val bytes = ByteArray(count)
        if (count > 0) {
            try {
                FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                    val actualSize = channel.size()
                    if (actualSize > fileLimitBytes || offset > actualSize) return null
                    var position = offset
                    var written = 0
                    while (written < count) {
                        val read = channel.read(java.nio.ByteBuffer.wrap(bytes, written, count - written), position)
                        if (read < 0) return null
                        written += read
                        position += read
                    }
                }
            } catch (_: IOException) {
                return null
            }
        }
        return UbuntuArtifactChunk(bytes, eof = end >= size)
    }

    /**
     * Deletes leftover job directories under [jobsRoot] whose name matches
     * [UbuntuJobRecord.JOB_ID], excluding live processes and [keepJobIds].
     *
     * Never follows symlinks and never touches sibling `<jobId>.json` store
     * files that may share [jobsRoot].
     */
    fun cleanupOrphanJobs(keepJobIds: Set<String> = emptySet()): Int {
        if (!Files.isDirectory(jobsRoot, LinkOption.NOFOLLOW_LINKS)) return 0
        val normalizedRoot = jobsRoot.normalize()
        val realRoot = try {
            jobsRoot.toRealPath()
        } catch (_: IOException) {
            return 0
        }
        var removed = 0
        try {
            Files.newDirectoryStream(jobsRoot).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName?.toString() ?: continue
                    if (name == "." || name == ".." || !UbuntuJobRecord.JOB_ID.matches(name)) continue
                    if (name in processes.keys || name in keepJobIds) continue
                    val normalized = entry.normalize()
                    if (normalized.parent != normalizedRoot) continue
                    // Only delete real job directories, never symlinks or `<jobId>.json` files.
                    if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) continue
                    val realEntry = try {
                        normalized.toRealPath()
                    } catch (_: IOException) {
                        continue
                    }
                    if (!realEntry.startsWith(realRoot) || realEntry == realRoot) continue
                    if (deleteTreeNoFollow(normalized)) {
                        removed += 1
                    }
                }
            }
        } catch (failure: IOException) {
            logger("ubuntu proot: orphan cleanup failed (${failure.javaClass.simpleName})")
        }
        return removed
    }

    /**
     * Safely removes the downloaded Ubuntu rootfs and cleans orphan job
     * directories. Refuses when any job is still active unless
     * [forceStopRunning] is true and every active process exits cleanly.
     */
    suspend fun purgeRootfs(forceStopRunning: Boolean = false): Boolean {
        val active = processes.entries.toList()
        if (active.isNotEmpty()) {
            if (!forceStopRunning) return false
            for ((jobId, job) in active) {
                if (!stop(jobId)) return false
                processes.remove(jobId, job)
            }
        }
        if (processes.isNotEmpty()) return false
        cleanupOrphanJobs()
        rootfs.delete()
        return true
    }

    /** The guest path the host workspace is mounted at (bridge.md §12.2). */
    internal fun isGuestWorkspace(cwd: String): Boolean {
        if (!cwd.startsWith(WORKSPACE)) return false
        if (cwd == WORKSPACE) return true
        if (!cwd.startsWith("$WORKSPACE/")) return false
        return cwd.removePrefix("$WORKSPACE/").split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    private sealed interface ArtifactScanResult {
        data class Ok(val artifacts: List<UbuntuArtifactLine>) : ArtifactScanResult
        data class Failed(val reason: String) : ArtifactScanResult
    }

    private fun scanArtifacts(jobId: String): ArtifactScanResult {
        if (!UbuntuJobRecord.JOB_ID.matches(jobId)) return ArtifactScanResult.Failed("invalid_job_id")
        val normalizedRoot = jobsRoot.normalize()
        val realRoot = try {
            jobsRoot.toRealPath()
        } catch (_: IOException) {
            return ArtifactScanResult.Ok(emptyList())
        }
        val jobDir = normalizedRoot.resolve(jobId).normalize()
        if (jobDir.parent != normalizedRoot ||
            Files.isSymbolicLink(jobDir) ||
            !Files.isDirectory(jobDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            logger("ubuntu proot: unsafe job dir for $jobId")
            return ArtifactScanResult.Failed("invalid_job_dir")
        }
        val realJobDir = try {
            jobDir.toRealPath()
        } catch (_: IOException) {
            return ArtifactScanResult.Failed("invalid_job_dir")
        }
        if (!realJobDir.startsWith(realRoot)) {
            logger("ubuntu proot: job dir escaped root for $jobId")
            return ArtifactScanResult.Failed("invalid_job_dir")
        }

        val artifactsDir = jobDir.resolve(ARTIFACTS).normalize()
        if (!Files.exists(artifactsDir, LinkOption.NOFOLLOW_LINKS)) {
            return ArtifactScanResult.Ok(emptyList())
        }
        if (artifactsDir.parent != jobDir ||
            Files.isSymbolicLink(artifactsDir) ||
            !Files.isDirectory(artifactsDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            logger("ubuntu proot: unsafe artifacts dir for $jobId")
            return ArtifactScanResult.Failed("invalid_artifacts_dir")
        }
        val realArtifactsDir = try {
            artifactsDir.toRealPath()
        } catch (_: IOException) {
            return ArtifactScanResult.Failed("invalid_artifacts_dir")
        }
        if (!realArtifactsDir.startsWith(realRoot)) {
            logger("ubuntu proot: artifacts dir escaped root for $jobId")
            return ArtifactScanResult.Failed("invalid_artifacts_dir")
        }

        val entries = try {
            Files.newDirectoryStream(artifactsDir).use { stream ->
                stream.toList().sortedBy { it.fileName?.toString().orEmpty() }
            }
        } catch (failure: IOException) {
            logger("ubuntu proot: artifact scan failed (${failure.javaClass.simpleName})")
            return ArtifactScanResult.Failed("artifact_scan_failed")
        }

        val artifacts = ArrayList<UbuntuArtifactLine>()
        var totalBytes = 0L
        val buffer = ByteArray(HASH_BUFFER_BYTES)

        for (entry in entries) {
            val name = entry.fileName?.toString() ?: continue
            if (name == "." || name == ".." || !UbuntuArtifactRecord.NAME.matches(name)) {
                logger("ubuntu proot: skipping illegal artifact name '$name'")
                continue
            }
            val normalized = artifactsDir.resolve(name).normalize()
            if (normalized.parent != artifactsDir) {
                logger("ubuntu proot: skipping out-of-bounds artifact '$name'")
                continue
            }
            val attrs = try {
                Files.readAttributes(normalized, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: IOException) {
                continue
            }
            if (!attrs.isRegularFile || attrs.isSymbolicLink) {
                logger("ubuntu proot: skipping non-regular artifact '$name'")
                continue
            }
            if (artifacts.size >= maxArtifactEntries) {
                logger("ubuntu proot: too many artifacts in $jobId (> $maxArtifactEntries)")
                return ArtifactScanResult.Failed("too_many_artifacts")
            }
            val declaredSize = attrs.size()
            if (declaredSize > fileLimitBytes) {
                logger("ubuntu proot: oversized artifact '$name' ($declaredSize > $fileLimitBytes); reporting for lane refusal")
                artifacts.add(UbuntuArtifactLine(name = name, bytes = declaredSize, sha256 = null))
                continue
            }
            if (declaredSize > maxTotalArtifactBytes - totalBytes) {
                logger("ubuntu proot: artifact '$name' exceeds remaining scan budget in $jobId; reporting without hashing")
                totalBytes = (totalBytes + declaredSize).coerceAtMost(maxTotalArtifactBytes)
                artifacts.add(UbuntuArtifactLine(name = name, bytes = declaredSize, sha256 = null))
                continue
            }

            val hashed = hashArtifactNoFollow(
                file = normalized,
                remainingTotalBudget = maxTotalArtifactBytes - totalBytes,
                buffer = buffer,
            )
            when (hashed) {
                is HashResult.Ok -> {
                    totalBytes += hashed.bytes
                    artifacts.add(UbuntuArtifactLine(name = name, bytes = hashed.bytes, sha256 = hashed.sha256))
                }

                is HashResult.Oversized -> {
                    val observed = regularFileSizeNoFollow(normalized)?.coerceAtLeast(hashed.observedBytes)
                    if (observed == null) {
                        logger("ubuntu proot: skipping unreadable or symlink-swapped artifact '$name'")
                    } else {
                        logger("ubuntu proot: artifact '$name' grew past $fileLimitBytes ($observed); reporting for lane refusal")
                        artifacts.add(UbuntuArtifactLine(name = name, bytes = observed, sha256 = null))
                    }
                }

                HashResult.SkippedUnreadable -> {
                    logger("ubuntu proot: skipping unreadable or symlink-swapped artifact '$name'")
                }

                is HashResult.TotalBudgetExceeded -> {
                    val observed = regularFileSizeNoFollow(normalized)?.coerceAtLeast(hashed.observedBytes)
                    if (observed == null) {
                        logger("ubuntu proot: skipping unreadable or symlink-swapped artifact '$name'")
                    } else {
                        logger("ubuntu proot: artifact '$name' exceeded scan budget while hashing ($observed); reporting without hash")
                        totalBytes = (totalBytes + observed).coerceAtMost(maxTotalArtifactBytes)
                        artifacts.add(UbuntuArtifactLine(name = name, bytes = observed, sha256 = null))
                    }
                }
            }
        }
        return ArtifactScanResult.Ok(artifacts)
    }

    private fun regularFileSizeNoFollow(file: Path): Long? {
        val attrs = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        return if (attrs.isRegularFile && !attrs.isSymbolicLink) attrs.size() else null
    }

    private sealed interface HashResult {
        data class Ok(val bytes: Long, val sha256: String) : HashResult
        data class Oversized(val observedBytes: Long) : HashResult
        data object SkippedUnreadable : HashResult
        data class TotalBudgetExceeded(val observedBytes: Long) : HashResult
    }

    private fun hashArtifactNoFollow(
        file: Path,
        remainingTotalBudget: Long,
        buffer: ByteArray,
    ): HashResult {
        val digest = MessageDigest.getInstance("SHA-256")
        var actualBytes = 0L
        return try {
            Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    actualBytes += read
                    if (actualBytes > fileLimitBytes) return HashResult.Oversized(actualBytes)
                    if (actualBytes > remainingTotalBudget) return HashResult.TotalBudgetExceeded(actualBytes)
                    digest.update(buffer, 0, read)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            HashResult.Ok(bytes = actualBytes, sha256 = hex)
        } catch (_: IOException) {
            HashResult.SkippedUnreadable
        }
    }

    private fun resolveSafeArtifactsDir(jobId: String): Path? {
        val normalizedRoot = jobsRoot.normalize()
        val realRoot = try {
            jobsRoot.toRealPath()
        } catch (_: IOException) {
            return null
        }
        val jobDir = normalizedRoot.resolve(jobId).normalize()
        if (jobDir.parent != normalizedRoot ||
            Files.isSymbolicLink(jobDir) ||
            !Files.isDirectory(jobDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            return null
        }
        val realJobDir = try {
            jobDir.toRealPath()
        } catch (_: IOException) {
            return null
        }
        if (!realJobDir.startsWith(realRoot)) return null

        val dir = jobDir.resolve(ARTIFACTS).normalize()
        if (dir.parent != jobDir ||
            Files.isSymbolicLink(dir) ||
            !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
        ) {
            return null
        }
        val realDir = try {
            dir.toRealPath()
        } catch (_: IOException) {
            return null
        }
        if (!realDir.startsWith(realRoot)) return null
        return dir
    }

    private fun deleteTreeNoFollow(root: Path): Boolean {
        return try {
            Files.walkFileTree(
                root,
                EnumSet.noneOf(FileVisitOption::class.java),
                Int.MAX_VALUE,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        // Never follow symlinks: deleting the symlink itself leaves host targets untouched.
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            true
        } catch (failure: IOException) {
            logger("ubuntu proot: failed deleting orphan dir (${failure.javaClass.simpleName})")
            false
        }
    }

    private fun tail(job: RunningJob): String =
        readTail(job.stdout) + readTail(job.stderr)

    private fun readTail(path: Path): String {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return ""
        return try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                val start = (size - TAIL_BYTES).coerceAtLeast(0L)
                val length = (size - start).toInt()
                val bytes = ByteArray(length)
                var position = start
                var written = 0
                while (written < length) {
                    val read = channel.read(java.nio.ByteBuffer.wrap(bytes, written, length - written), position)
                    if (read < 0) break
                    written += read
                    position += read
                }
                String(bytes, 0, written, Charsets.UTF_8)
            }
        } catch (_: IOException) {
            ""
        }
    }

    private class RunningJob(
        val process: UbuntuProcess,
        val stdout: Path,
        val stderr: Path,
    )

    companion object {
        /** The registry key and the guest environment id. */
        const val DEFAULT_ENV: String = "ubuntu-24.04"

        /** The one guest workspace root. */
        const val WORKSPACE: String = "/dsh/workspace"

        /** The per-job artifact directory name. */
        const val ARTIFACTS: String = "artifacts"

        /** How much of each stream a poll returns; the lane bounds it again. */
        const val TAIL_BYTES: Long = 256L * 1024L

        /** Default total artifact budget per job (288 MiB, aligned with default workspace bucket). */
        const val DEFAULT_MAX_TOTAL_ARTIFACT_BYTES: Long = 288L * UbuntuJobLimits.MIB

        /** How long a SIGTERM is given before the forced kill. */
        const val STOP_GRACE_MS: Long = 5_000L

        /** How long a SIGKILL is given before `stop` reports `false`. */
        const val KILL_GRACE_MS: Long = 2_000L

        private const val HASH_BUFFER_BYTES: Int = 64 * 1024
        private const val POLL_INTERVAL_MS: Long = 20L
    }
}
