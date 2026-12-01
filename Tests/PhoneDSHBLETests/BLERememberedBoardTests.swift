// SPDX-License-Identifier: MIT
import XCTest
@testable import PhoneDSHBLE

/// Device log 2026-11-22: with a TonoLink board and an AI Passport both remembered, the voice
/// link took "the first remembered board" and on half the launches parked on the Passport.
final class BLERememberedBoardTests: XCTestCase {
    private func memory() -> (BLEDeviceTrustMemory, UserDefaults) {
        let suite = "BLERememberedBoardTests-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
        return (BLEDeviceTrustMemory(defaults: defaults), defaults)
    }

    func testPicksTheBoardByNameAmongOtherRememberedDevices() {
        let (memory, _) = memory()
        let board = UUID(uuidString: "85E7479A-E98C-8583-EC93-D3C81082CCD0")!
        let passport = UUID(uuidString: "D5997DCF-53CF-90A3-FCAA-7B4B06C70557")!
        memory.rememberBoard(passport, name: "AI Passport")
        memory.rememberBoard(board, name: "PhoneAgent-7356")
        for _ in 0..<50 { XCTAssertEqual(memory.rememberedBoard(namePrefix: "PhoneAgent"), board) }
    }

    func testNoMatchIsNilSoTheCallerScansByName() {
        let (memory, _) = memory()
        memory.rememberBoard(UUID(), name: "AI Passport")
        XCTAssertNil(memory.rememberedBoard(namePrefix: "PhoneAgent"))
        XCTAssertNil(memory.rememberedBoard(namePrefix: ""), "an empty prefix matches nothing")
    }

    func testSeveralMatchesResolveToTheLowestIdentifier() {
        let (memory, _) = memory()
        let low = UUID(uuidString: "00000000-0000-0000-0000-000000000001")!
        let high = UUID(uuidString: "F0000000-0000-0000-0000-000000000001")!
        memory.rememberBoard(high, name: "PhoneAgent-0002")
        memory.rememberBoard(low, name: "PhoneAgent-0001")
        XCTAssertEqual(memory.rememberedBoard(namePrefix: "PhoneAgent"), low)
        memory.forgetBoard(low)
        XCTAssertEqual(memory.rememberedBoard(namePrefix: "PhoneAgent"), high)
    }

    func testKnownPeripheralServicesIncludeLinkAndTonoLinkCtrl() {
        XCTAssertTrue(BLEDeviceStore.knownPeripheralServiceUUIDStrings.contains(PDSHLink.service))
        XCTAssertTrue(BLEDeviceStore.knownPeripheralServiceUUIDStrings.contains(TonoLinkCtrlService.service))
    }

    func testPhoneAgentAndTonoLinkBoardsAreVisibleByDefaultAndPrioritized() {
        let generic = BLEDeviceStore.Device(id: UUID(), name: "Office Speaker", rssi: -50)
        var capability = BLEDeviceStore.Device(id: UUID(), name: "BLE Thermometer", rssi: -55)
        capability.profiles = [.battery]
        let phoneAgent = BLEDeviceStore.Device(id: UUID(), name: "PhoneAgent-7356", rssi: -60)
        let lowerPhoneAgent = BLEDeviceStore.Device(id: UUID(), name: "phoneagent-ab12", rssi: -62)
        let tonoLink = BLEDeviceStore.Device(id: UUID(), name: "TonoLink-Board", rssi: -65)
        let pdsh = BLEDeviceStore.Device(id: UUID(), name: "PDSH-Lamp", rssi: -63)
        var connected = BLEDeviceStore.Device(id: UUID(), name: "Watch", rssi: -45)
        connected.state = "已连接"

        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(phoneAgent))
        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(lowerPhoneAgent))
        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(tonoLink))
        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(pdsh))
        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(capability))
        XCTAssertTrue(BLEDeviceStore.isDefaultVisible(connected))
        XCTAssertFalse(BLEDeviceStore.isDefaultVisible(generic))

        let partition = BLEDeviceStore.partitionForDisplay(
            [generic, capability, phoneAgent, connected, tonoLink], query: "")
        XCTAssertFalse(partition.isSearching)
        XCTAssertEqual(partition.myDevices.map(\.name), ["Watch"])
        XCTAssertEqual(partition.discovered.map(\.name),
                       ["PhoneAgent-7356", "TonoLink-Board", "BLE Thermometer"])
        XCTAssertEqual(partition.other.map(\.name), ["Office Speaker"])
    }

    func testSearchMatchesAcrossPrimaryAndCollapsedDevices() {
        let boardID = UUID(uuidString: "85E7479A-E98C-8583-EC93-D3C81082CCD0")!
        let hiddenID = UUID(uuidString: "11111111-2222-3333-4444-555555555555")!
        let board = BLEDeviceStore.Device(id: boardID, name: "PhoneAgent-7356", rssi: -52)
        let hidden = BLEDeviceStore.Device(id: hiddenID, name: "Lab Sensor X9", rssi: -70)

        let hiddenMatch = BLEDeviceStore.partitionForDisplay([board, hidden], query: "sensor x9")
        XCTAssertTrue(hiddenMatch.isSearching)
        XCTAssertEqual(hiddenMatch.discovered.map(\.id), [hiddenID])
        XCTAssertTrue(hiddenMatch.other.isEmpty, "searching surfaces collapsed devices directly")

        let uuidMatch = BLEDeviceStore.partitionForDisplay([board, hidden], query: "d3c81082")
        XCTAssertEqual(uuidMatch.discovered.map(\.id), [boardID])

        let noMatch = BLEDeviceStore.partitionForDisplay([board, hidden], query: "nonexistent-xyz")
        XCTAssertTrue(noMatch.isSearching)
        XCTAssertTrue(noMatch.visible.isEmpty)
        XCTAssertTrue(noMatch.other.isEmpty)
    }

    func testDiscoveredDevicesSortStrongerSignalFirstWithinSamePriorityTier() {
        let weak = BLEDeviceStore.Device(id: UUID(), name: "PhoneAgent-Weak", rssi: -88)
        let strong = BLEDeviceStore.Device(id: UUID(), name: "PhoneAgent-Strong", rssi: -42)
        let unknown = BLEDeviceStore.Device(id: UUID(), name: "PhoneAgent-Unknown", rssi: 0)
        let partition = BLEDeviceStore.partitionForDisplay([weak, unknown, strong], query: "")
        XCTAssertEqual(partition.discovered.map(\.name),
                       ["PhoneAgent-Strong", "PhoneAgent-Weak", "PhoneAgent-Unknown"])
    }

    @MainActor
    func testBrandBoardsBypassHundredDeviceDiscoveryCap() {
        let adapter = BLEDeviceStore.TestAdapter()
        let store = BLEDeviceStore(testAdapter: adapter, testDevices: [])
        store.testRadioOn()

        for i in 0..<100 {
            store.testDiscoverAdvertisement(UUID(), name: "Nearby-\(i)", rssi: -75)
        }
        XCTAssertEqual(store.devices.count, 100)

        let extraGeneric = UUID()
        store.testDiscoverAdvertisement(extraGeneric, name: "Nearby-100", rssi: -75)
        XCTAssertFalse(store.devices.contains(where: { $0.id == extraGeneric }),
                       "non-priority peripheral beyond 100 cap stays dropped")

        let phoneAgentID = UUID()
        let pdshID = UUID()
        let tonoLinkID = UUID()
        store.testDiscoverAdvertisement(phoneAgentID, name: "PhoneAgent-9988", rssi: -48)
        store.testDiscoverAdvertisement(pdshID, name: "PDSH-Node-1", rssi: -50)
        store.testDiscoverAdvertisement(tonoLinkID, name: "TonoLink-Dev", rssi: -52)

        XCTAssertTrue(store.devices.contains(where: { $0.id == phoneAgentID }))
        XCTAssertTrue(store.devices.contains(where: { $0.id == pdshID }))
        XCTAssertTrue(store.devices.contains(where: { $0.id == tonoLinkID }))
    }
}
