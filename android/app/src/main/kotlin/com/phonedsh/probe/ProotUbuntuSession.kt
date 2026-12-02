// phone-dsh — :app / com.phonedsh.probe: the real session's composition.
// SPDX-License-Identifier: MIT
//
// `HostUbuntuSession` owns the lane wiring; this class is the real backend's
// name and availability fact. It exists as its own type (rather than an inline
// factory) so no caller can accidentally pass the proot adapter while the
// answers still say `backend=mock`: [BACKEND] is the only name this session
// can produce.
//
// Construction opens no file, downloads nothing and starts no process: the
// rootfs is guaranteed inside `ProotUbuntuAdapter.start`, after the approval
// gate and after the lane sealed the workspace.

package com.phonedsh.probe

import com.phonedsh.controller.ControllerBudgets
import com.phonedsh.dsh.host.HostLog
import com.phonedsh.dsh.localexec.HostUbuntuSession
import com.phonedsh.dsh.localexec.UbuntuJobLane
import com.phonedsh.dsh.localexec.UbuntuSeal
import com.phonedsh.platform.Clock
import com.phonedsh.platform.Durability
import java.nio.file.Path

/** The real local environment's session. */
class ProotUbuntuSession(
    clock: Clock,
    adapter: ProotUbuntuAdapter,
    seal: UbuntuSeal,
    storeRoot: Path,
    durability: Durability,
    admissionOpen: () -> Boolean = { true },
    budgets: ControllerBudgets = ControllerBudgets.forTier(ControllerBudgets.DEFAULT_TIER),
    logger: HostLog = HostLog.None,
) : HostUbuntuSession(
    clock = clock,
    budgets = budgets,
    logger = logger,
    adapter = adapter,
    seal = seal,
    backend = BACKEND,
    admissionOpen = admissionOpen,
    storeRoot = storeRoot,
    durability = durability,
    available = adapter.available,
    unavailableReason = adapter.unavailableReason,
) {
    private val prootAdapter: ProotUbuntuAdapter = adapter
    private var orphanSweepDone: Boolean = false

    override suspend fun lane(): UbuntuJobLane {
        val lane = super.lane()
        if (!orphanSweepDone) {
            orphanSweepDone = true
            cleanupOrphanJobs(lane)
        }
        return lane
    }

    override suspend fun close(): List<String> {
        orphanSweepDone = false
        return super.close()
    }

    /** Returns the installed Ubuntu rootfs version, or `null` if not installed. */
    fun installedRootfsVersion(): String? = prootAdapter.installedRootfsVersion()

    /**
     * Sweeps orphan proot job directories while preserving every job that is
     * still active (non-terminal) or has fetchable artifacts.
     */
    suspend fun cleanupOrphanJobs(): Int = cleanupOrphanJobs(lane())

    /**
     * Safely removes the downloaded Ubuntu rootfs to reclaim storage.
     *
     * When [forceStopRunning] is true, closes active lane jobs first and stops
     * every live proot process before deleting the rootfs.
     */
    suspend fun purgeRootfs(forceStopRunning: Boolean = false): Boolean {
        if (forceStopRunning) {
            close()
        }
        return prootAdapter.purgeRootfs(forceStopRunning = forceStopRunning)
    }

    private suspend fun cleanupOrphanJobs(lane: UbuntuJobLane): Int {
        val keep = lane.jobs()
            .filter { !it.terminal || it.fetchable }
            .mapTo(HashSet()) { it.jobId }
        return prootAdapter.cleanupOrphanJobs(keepJobIds = keep)
    }

    companion object {
        /** The backend name every answer from this session carries. */
        const val BACKEND: String = "proot"
    }
}
