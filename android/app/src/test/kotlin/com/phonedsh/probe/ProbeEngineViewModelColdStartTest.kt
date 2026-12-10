// Cold-start regression test for ProbeEngineViewModel + runtimeLaunchHooks (PR #248 §1).
// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.nio.file.Files
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProbeEngineViewModelColdStartTest {

    @Test
    fun `cold start constructs ProbeEngineViewModel and first reloadRuntimeConfig succeeds without NPE`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (app.applicationInfo.nativeLibraryDir.isNullOrEmpty()) {
            app.applicationInfo.nativeLibraryDir = Files.createTempDirectory("pdsh-native-libs").toFile().absolutePath
        }
        val vm = ProbeEngineViewModel.sharedHost(app)
        try {
            assertSame(vm, ProbeEngineViewModel.sharedHost(app))
            assertNotNull(vm.chat.value)
            // Previously crashed with NPE on cold start when `runtimeLaunchHooks` was initialized
            // after `init` and reached via the initial `reloadRuntimeConfig()` path.
            vm.reloadRuntimeConfig(forceReload = false)
        } finally {
            val clearMethod = ProbeEngineViewModel::class.java.getDeclaredMethod("onCleared")
            clearMethod.isAccessible = true
            clearMethod.invoke(vm)
        }
    }
}
