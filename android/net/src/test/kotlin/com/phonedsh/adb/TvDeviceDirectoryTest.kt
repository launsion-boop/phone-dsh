// phone-dsh — :net tests: serial-keyed Android TV directory (LRU, DHCP update, forget).
// SPDX-License-Identifier: MIT

package com.phonedsh.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDeviceDirectoryTest {
    private val storage = InMemoryAdbSettingsStorage()
    private val directory = TvDeviceDirectory(storage)

    @Test
    fun remembersNewestFirstAndUpdatesDhcpAddressBySerial() {
        directory.remember(TvDeviceRecord("SER-1", "Living Room TV", "192.168.1.10", 5555, "AA:BB:CC:DD:EE:01", 100))
        directory.remember(TvDeviceRecord("SER-2", "Bedroom TV", "192.168.1.20", 5555, null, 200))

        assertEquals(listOf("SER-2", "SER-1"), directory.records().map { it.serial })
        assertEquals(AdbEndpoint("192.168.1.20", 5555), directory.lastEndpoint())

        // DHCP assigns SER-1 a new IP; serial stays stable and no duplicate is created.
        directory.remember(TvDeviceRecord("SER-1", "Living Room TV", "192.168.1.99", 5555, "AA:BB:CC:DD:EE:01", 300))
        assertEquals(2, directory.records().size)
        assertEquals(listOf("SER-1", "SER-2"), directory.records().map { it.serial })
        assertEquals("192.168.1.99", directory.findBySerial("SER-1")?.host)
        assertEquals("SER-1", directory.findByHost("192.168.1.99")?.serial)
        assertNull(directory.findByHost("192.168.1.10"))
        assertEquals(AdbEndpoint("192.168.1.99", 5555), directory.lastEndpoint())
    }

    @Test
    fun capsAtEightEntriesAndEvictsOldestDeterministically() {
        for (i in 1..10) {
            directory.remember(
                TvDeviceRecord(
                    serial = "SER-$i",
                    model = "TV $i",
                    host = "192.168.1.$i",
                    port = 5555,
                    lastSeenEpochSeconds = i.toLong() * 10L,
                ),
            )
        }
        val records = directory.records()
        assertEquals(TvDeviceDirectory.CAPACITY, records.size)
        assertEquals((10 downTo 3).map { "SER-$it" }, records.map { it.serial })
        assertNull(directory.findBySerial("SER-1"))
        assertNull(directory.findBySerial("SER-2"))

        // Equal timestamps preserve stored order deterministically.
        val tieDir = TvDeviceDirectory(InMemoryAdbSettingsStorage())
        for (i in 1..10) {
            tieDir.remember(TvDeviceRecord("TIE-$i", "TV $i", "10.0.0.$i", 5555, lastSeenEpochSeconds = 500))
        }
        assertEquals(8, tieDir.records().size)
        assertEquals((1..8).map { "TIE-$it" }, tieDir.records().map { it.serial })
    }

    @Test
    fun forgetRemovesRecordAndClearsOnlyMatchingLastEndpoint() {
        directory.remember(TvDeviceRecord("SER-1", "TV 1", "192.168.1.10", 5555, lastSeenEpochSeconds = 100))
        directory.remember(TvDeviceRecord("SER-2", "TV 2", "192.168.1.20", 5555, lastSeenEpochSeconds = 200))
        assertEquals(AdbEndpoint("192.168.1.20", 5555), directory.lastEndpoint())

        // Forgetting SER-1 keeps lastEndpoint pointing at SER-2.
        assertTrue(directory.forget("SER-1"))
        assertEquals(AdbEndpoint("192.168.1.20", 5555), directory.lastEndpoint())
        assertFalse(directory.forget("SER-1"))

        // Forgetting SER-2 clears lastEndpoint so removed TV is never auto-reconnected.
        assertTrue(directory.forget("SER-2"))
        assertTrue(directory.records().isEmpty())
        assertNull(directory.lastEndpoint())
    }

    @Test
    fun rejectsInvalidRecordsAndRecoversFromCorruptJson() {
        val invalid = listOf(
            TvDeviceRecord("", "TV", "192.168.1.10", 5555, lastSeenEpochSeconds = 1),
            TvDeviceRecord("SER\u0000BAD", "TV", "192.168.1.10", 5555, lastSeenEpochSeconds = 1),
            TvDeviceRecord("SER-1", "TV", "", 5555, lastSeenEpochSeconds = 1),
            TvDeviceRecord("SER-1", "TV", "192.168.1.10", 0, lastSeenEpochSeconds = 1),
            TvDeviceRecord("SER-1", "TV", "192.168.1.10", 70000, lastSeenEpochSeconds = 1),
        )
        for (bad in invalid) {
            val threw = try {
                directory.remember(bad)
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Expected IllegalArgumentException for $bad", threw)
        }

        storage.write(TvDeviceDirectory.DEVICES_KEY, "{not-valid-json")
        storage.write(TvDeviceDirectory.LAST_ENDPOINT_KEY, "{broken")
        assertTrue(directory.records().isEmpty())
        assertNull(directory.lastEndpoint())
    }
}
