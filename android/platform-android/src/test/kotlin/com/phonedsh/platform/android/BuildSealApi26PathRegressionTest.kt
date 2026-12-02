// phone-dsh — :platform-android regression test for BUG-AND-302 (API 26 Paths.get).
// SPDX-License-Identifier: MIT

package com.phonedsh.platform.android

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuildSealApi26PathRegressionTest {

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun buildSealRecoverParsesMarkerWithApi26Paths() = runBlocking {
        val root = temporary.root.toPath()
        val home = Files.createDirectories(root.resolve("materialized/home"))
        val sessions = Files.createDirectories(home.resolve("sessions"))
        val marker = root.resolve(BuildSeal.MARKER_NAME)
        val originalMode = 0b111_000_000
        PosixModeControl.write(sessions, BuildSeal.SEALED_MODE)

        val markerText = buildString {
            append("pdsh-build-seal 1\n")
            append("sealed_at_ms 1700000000000\n")
            append("job crash-job\n")
            append("root ")
            append(originalMode)
            append(' ')
            append(SealTargets.SESSIONS)
            append(' ')
            append(sessions.toAbsolutePath().toString())
            append('\n')
        }
        Files.write(marker, markerText.toByteArray(Charsets.UTF_8))

        val durability = AndroidDurability(
            fileSync = FileSync { },
            directorySync = DirectorySync { },
        )
        val seal = BuildSeal(
            targets = SealTargets(
                home = home,
                roots = listOf(SealRoot(SealTargets.SESSIONS, sessions, required = true)),
            ),
            markerPath = marker,
            durability = durability,
            modes = PosixModeControl,
            nowMs = { 1_700_000_000_001L },
            log = { },
        )

        val recovery = seal.recoverIfNeeded()
        assertFalse("recovery should not fail: $recovery", recovery is SealRecovery.Failed)
        assertFalse("recovery should repair the marker", recovery is SealRecovery.NothingToDo)
        assertEquals(originalMode, PosixModeControl.read(sessions))
        assertFalse("marker must be removed after recovery", Files.exists(marker))
    }

    @Test
    fun procfsTableAndShellJobLauncherDefaultConstructorsUseApi26Paths() {
        val procTable = ProcfsTable()
        assertNotNull(procTable)

        val workingDir: Path = temporary.root.toPath()
        val launcher = ShellJobLauncher(workingDirectory = workingDir)
        assertNotNull(launcher)
    }
}
