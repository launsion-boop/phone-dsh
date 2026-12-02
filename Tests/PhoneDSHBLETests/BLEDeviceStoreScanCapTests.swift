// SPDX-License-Identifier: MIT
import Observation
import XCTest
@testable import PhoneDSHBLE

/// Regression tests for `BLEDeviceStore` 100-device nearby cap + bounded
/// `maxTransientPriorityDiscoveries` (16) admission, single-mutation eviction,
/// non-idle / quarantined retention across repeated `scan()` calls, and
/// `forgetAndDisconnect(_:)` clearing permanent priority exemptions.
final class BLEDeviceStoreScanCapTests: XCTestCase {
    @MainActor
    private func makeStore() -> (BLEDeviceStore, BLEDeviceStore.TestAdapter) {
        let suite = "BLEDeviceStoreScanCapTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
        let adapter = BLEDeviceStore.TestAdapter()
        let store = BLEDeviceStore(testAdapter: adapter, testDevices: [])
        store.trustMemory = BLEDeviceTrustMemory(defaults: defaults)
        store.testRadioOn()
        return (store, adapter)
    }

    @MainActor
    func testBrandBoardsBypassHundredDeviceDiscoveryCapAndEvictAtomically() {
        let (store, _) = makeStore()

        for i in 0..<100 {
            store.testDiscoverAdvertisement(UUID(), name: "Nearby-\(i)", rssi: -75)
        }
        XCTAssertEqual(store.devices.count, 100)

        let extraGeneric = UUID()
        store.testDiscoverAdvertisement(extraGeneric, name: "Nearby-100", rssi: -75)
        XCTAssertFalse(store.devices.contains(where: { $0.id == extraGeneric }),
                       "non-priority peripheral beyond 100 cap stays dropped")

        var transientIDs: [UUID] = []
        for i in 0..<BLEDeviceStore.maxTransientPriorityDiscoveries {
            let id = UUID()
            transientIDs.append(id)
            store.testDiscoverAdvertisement(id, name: "PhoneAgent-\(i)", rssi: -80 + i)
        }
        XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)

        // Weaker than the weakest (-80) is rejected.
        let tooWeak = UUID()
        store.testDiscoverAdvertisement(tooWeak, name: "PhoneAgent-Weak", rssi: -95)
        XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)
        XCTAssertFalse(store.devices.contains(where: { $0.id == tooWeak }))

        // Eviction + insertion happens inside a single Observation `withMutation` on `devices`,
        // so an observer never sees a transient intermediate count of 115.
        var observedCounts: [Int] = []
        withObservationTracking {
            _ = store.devices
        } onChange: {
            MainActor.assumeIsolated {
                observedCounts.append(store.devices.count)
            }
        }

        let stronger = UUID()
        store.testDiscoverAdvertisement(stronger, name: "PhoneAgent-Strong", rssi: -40)
        XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)
        XCTAssertFalse(store.devices.contains(where: { $0.id == transientIDs[0] }),
                       "weakest unremembered priority discovery must be evicted")
        XCTAssertTrue(store.devices.contains(where: { $0.id == stronger }))
        XCTAssertEqual(observedCounts.count, 1, "eviction + insertion must emit a single devices mutation")

        // Idle transient priority discoveries are cleared on scan().
        store.scan()
        XCTAssertEqual(store.devices.count, 100)
        XCTAssertFalse(store.devices.contains(where: { $0.id == stronger }))
    }

    @MainActor
    func testNonIdleAndQuarantinedTransientDevicesNeverLeakCapAcrossRepeatedScans() {
        let (store, _) = makeStore()

        for i in 0..<100 {
            store.testDiscoverAdvertisement(UUID(), name: "Nearby-\(i)", rssi: -75)
        }
        XCTAssertEqual(store.devices.count, 100)

        // Fill all 16 transient priority slots and put half into `.connecting` and half into `.quarantined`.
        var activeTransient: [UUID] = []
        for i in 0..<BLEDeviceStore.maxTransientPriorityDiscoveries {
            let id = UUID()
            activeTransient.append(id)
            store.testDiscoverAdvertisement(id, name: "TonoLink-\(i)", rssi: -60)
            store.connect(id)
            XCTAssertEqual(store.testPhase(id), "connecting")
        }
        XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)

        // Power-cycle Bluetooth without peer reset: all 16 become `.quarantined` (non-idle).
        store.testRadioUnavailable(reset: false)
        store.testRadioOn()
        for id in activeTransient {
            XCTAssertEqual(store.testPhase(id), "quarantined")
        }
        XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)

        // Repeated scan() calls MUST NOT drop quarantined/non-idle IDs from `transientPriorityIDs`
        // and MUST NOT admit another 16 transient devices on top of them.
        for round in 0..<3 {
            store.scan()
            for j in 0..<8 {
                let extra = UUID()
                store.testDiscoverAdvertisement(extra, name: "PDSH-Flood-\(round)-\(j)", rssi: -30)
                XCTAssertFalse(
                    store.devices.contains(where: { $0.id == extra }),
                    "non-idle/quarantined transient slots must remain accounted across scan() round \(round)"
                )
            }
            XCTAssertEqual(store.devices.count, 100 + BLEDeviceStore.maxTransientPriorityDiscoveries)
        }

        // Remembering and then calling forgetAndDisconnect(_:) clears permanent priority too.
        let remembered = activeTransient[0]
        store.trustMemory.rememberBoard(remembered, name: "TonoLink-0")
        store.forgetAndDisconnect(remembered)
        XCTAssertFalse(store.trustMemory.rememberedBoards().contains(remembered))
    }
}
