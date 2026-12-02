// phone-dsh — :platform-android regression test for BUG-AND-306 (network handover).
// SPDX-License-Identifier: MIT

package com.phonedsh.platform.android

import com.phonedsh.platform.NetworkPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLifecycleSignalsHandoverRegressionTest {

    private val wifiPath = NetworkPath(available = true, expensive = false)
    private val cellPath = NetworkPath(available = true, expensive = true)
    private val captivePath = NetworkPath(available = false, expensive = false)
    private val offlinePath = NetworkPath(available = false, expensive = false)

    @Test
    fun cellularToWifiHandoverDoesNotEmitFalseOfflineWhenOldNetworkIsLost() {
        var active: String? = "cell"
        val paths = mapOf("wifi" to wifiPath, "cell" to cellPath)
        val recorded = mutableListOf<NetworkPath>()
        val tracker = DefaultNetworkTracker<String>(
            activeNetwork = { active },
            pathOfNetwork = { id -> paths[id] ?: offlinePath },
            onPath = { path -> if (recorded.lastOrNull() != path) recorded.add(path) },
        )

        tracker.onInitial()
        active = "wifi"
        tracker.onAvailable("wifi")
        // System tears down idle cellular after Wi-Fi is already the default.
        tracker.onLost("cell")

        assertEquals(listOf(cellPath, wifiPath), recorded)
        assertTrue("handover must never report available=false", recorded.all { it.available })
    }

    @Test
    fun wifiToCellularHandoverSwitchesToExpensiveOnlineInsteadOfOffline() {
        var active: String? = "wifi"
        val paths = mapOf("wifi" to wifiPath, "cell" to cellPath)
        val recorded = mutableListOf<NetworkPath>()
        val tracker = DefaultNetworkTracker<String>(
            activeNetwork = { active },
            pathOfNetwork = { id -> paths[id] ?: offlinePath },
            onPath = { path -> if (recorded.lastOrNull() != path) recorded.add(path) },
        )

        tracker.onInitial()
        active = "cell"
        tracker.onLost("wifi")

        assertEquals(listOf(wifiPath, cellPath), recorded)
        assertTrue(recorded.last().available)
        assertTrue(recorded.last().expensive)
    }

    @Test
    fun losingLastActiveNetworkReportsOfflineWhetherActiveIsNullOrStale() {
        var active: String? = "wifi"
        val paths = mapOf("wifi" to wifiPath)
        val recorded = mutableListOf<NetworkPath>()
        val tracker = DefaultNetworkTracker<String>(
            activeNetwork = { active },
            pathOfNetwork = { id -> paths[id] ?: offlinePath },
            onPath = { path -> if (recorded.lastOrNull() != path) recorded.add(path) },
        )

        tracker.onInitial()
        // Case 1: ConnectivityManager already cleared activeNetwork.
        active = null
        tracker.onLost("wifi")
        assertEquals(listOf(wifiPath, offlinePath), recorded)

        // Case 2: ConnectivityManager briefly still reports the lost network as active.
        active = "wifi"
        tracker.onAvailable("wifi")
        tracker.onLost("wifi")
        assertEquals(listOf(wifiPath, offlinePath, wifiPath, offlinePath), recorded)
    }

    @Test
    fun handoverToNetworkWithoutInternetReportsUnavailable() {
        var active: String? = "wifi"
        val paths = mapOf("wifi" to wifiPath, "captive" to captivePath)
        val recorded = mutableListOf<NetworkPath>()
        val tracker = DefaultNetworkTracker<String>(
            activeNetwork = { active },
            pathOfNetwork = { id -> paths[id] ?: offlinePath },
            onPath = { path -> if (recorded.lastOrNull() != path) recorded.add(path) },
        )

        tracker.onInitial()
        active = "captive"
        tracker.onLost("wifi")

        assertEquals(listOf(wifiPath, offlinePath), recorded)
    }
}
