// SPDX-License-Identifier: MIT
import XCTest
@testable import PhoneDSHBLE

@MainActor
final class GattBotTriggerTests: XCTestCase {
    private let id = UUID()
    private func snap(read: Bool, alert: Bool, link: Bool = false,
                      profiles: [StandardBLEProfile] = [.battery, .temperature, .alert]) -> GattBotTrigger.Snapshot {
        .init(id: id, name: "tag", profiles: profiles, allowRead: read, allowAlert: alert, isLinkDevice: link)
    }

    func testBareConnectionFiresNothing() {
        // Trust defaults turn both flags on without a user action: no edge was observed by a toggle.
        let same = snap(read: true, alert: true)
        XCTAssertNil(GattBotTrigger.decide(before: same, after: same, isBoard: false))
        XCTAssertNil(GattBotTrigger.decide(before: nil, after: same, isBoard: false))
        var device = BLEDeviceStore.Device(id: id, name: "tag", rssi: 0)
        device.allowRead = true; device.allowAlert = true; device.profiles = [.battery]
        let store = BLEDeviceStore(testDevices: [device])
        XCTAssertNotNil(store.gattGrantSnapshot(id))
    }

    func testReadOffToOnFiresOnceWithProfiles() throws {
        let t = try XCTUnwrap(GattBotTrigger.decide(before: snap(read: false, alert: false),
                                                    after: snap(read: true, alert: false), isBoard: false))
        XCTAssertEqual(t.peripheralUUID, id.uuidString)
        XCTAssertEqual(t.name, "tag")
        XCTAssertEqual(t.profiles, ["battery", "temperature"])
    }

    func testAlertOffToOnFiresWithAlert() throws {
        let t = try XCTUnwrap(GattBotTrigger.decide(before: snap(read: false, alert: false),
                                                    after: snap(read: false, alert: true), isBoard: false))
        XCTAssertEqual(t.profiles, ["alert"])
    }

    func testAlertWithoutAlertProfileListsNothingButStillFiresOnEdge() throws {
        let t = try XCTUnwrap(GattBotTrigger.decide(before: snap(read: true, alert: false, profiles: [.battery]),
                                                    after: snap(read: true, alert: true, profiles: [.battery]), isBoard: false))
        XCTAssertEqual(t.profiles, ["battery"])
    }

    func testOnToOnAndOnToOffFireNothing() {
        XCTAssertNil(GattBotTrigger.decide(before: snap(read: true, alert: true),
                                           after: snap(read: true, alert: true), isBoard: false))
        XCTAssertNil(GattBotTrigger.decide(before: snap(read: true, alert: true),
                                           after: snap(read: false, alert: true), isBoard: false))
        XCTAssertNil(GattBotTrigger.decide(before: snap(read: true, alert: true),
                                           after: snap(read: false, alert: false), isBoard: false))
    }

    func testLinkDeviceAndBoardFireNothing() {
        XCTAssertNil(GattBotTrigger.decide(before: snap(read: false, alert: false, link: true),
                                           after: snap(read: true, alert: false, link: true), isBoard: false))
        XCTAssertNil(GattBotTrigger.decide(before: snap(read: false, alert: false),
                                           after: snap(read: true, alert: false), isBoard: true))
    }

    func testStoreUserGrantUsesRealGrantPath() throws {
        var device = BLEDeviceStore.Device(id: id, name: "tag", rssi: 0)
        device.profiles = [.battery, .alert]
        let store = BLEDeviceStore(testDevices: [device])
        let on = store.userGrant(id, read: true, isBoard: false)
        XCTAssertEqual(on?.profiles, ["battery"])
        XCTAssertNil(store.userGrant(id, read: true, isBoard: false), "on->on")
        XCTAssertNil(store.userGrant(id, read: false, isBoard: false), "on->off")
        XCTAssertEqual(store.userGrant(id, read: true, isBoard: false)?.profiles, ["battery"], "off->on again")
        XCTAssertNil(store.userGrant(UUID(), read: true, isBoard: false), "unknown device")
    }

    func testConnectedTriggerCreatesBotForTrustedHeadphonesWithOrWithoutProfiles() throws {
        // Headphones with standard Battery/Manufacturer profiles and trustConnectedDevices = true
        var airpods = BLEDeviceStore.Device(id: id, name: "AirPods Pro", rssi: -45)
        airpods.state = "已连接"
        airpods.linkState = "本次未发现 Link"
        airpods.profiles = [.battery, .manufacturer]
        airpods.allowRead = true
        airpods.allowAlert = true
        let withProfiles = try XCTUnwrap(GattBotTrigger.connectedTrigger(
            for: airpods, trustConnectedDevices: true, isBoard: false))
        XCTAssertEqual(withProfiles.peripheralUUID, id.uuidString)
        XCTAssertEqual(withProfiles.name, "AirPods Pro")
        XCTAssertEqual(withProfiles.profiles, ["battery", "manufacturer"])

        // Headphones exposing no SIG standard profiles at all (profiles empty, allowRead/allowAlert false)
        var sony = BLEDeviceStore.Device(id: UUID(), name: "WH-1000XM5", rssi: -50)
        sony.state = "已连接"
        sony.linkState = "本次未发现 Link"
        let withoutProfiles = try XCTUnwrap(GattBotTrigger.connectedTrigger(
            for: sony, trustConnectedDevices: true, isBoard: false))
        XCTAssertEqual(withoutProfiles.name, "WH-1000XM5")
        XCTAssertEqual(withoutProfiles.profiles, [])

        // Without trustConnectedDevices, an ungranted device does not auto-trigger
        XCTAssertNil(GattBotTrigger.connectedTrigger(
            for: sony, trustConnectedDevices: false, isBoard: false))

        // Unconnected device never triggers even with trustConnectedDevices = true
        sony.state = "未连接"
        XCTAssertNil(GattBotTrigger.connectedTrigger(
            for: sony, trustConnectedDevices: true, isBoard: false))
    }

    func testConnectedTriggerExcludesLinkDevicesNegotiatingLinkAndTonoLinkBoards() {
        var board = BLEDeviceStore.Device(id: UUID(), name: "PhoneAgent-7356", rssi: -40)
        board.state = "已连接"
        board.linkState = "本次未发现 Link"
        board.allowRead = true
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: board, trustConnectedDevices: true, isBoard: true))
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: board, trustConnectedDevices: true, isBoard: false),
                     "priority board names must never create a GATT Bot")

        var pdshBoard = BLEDeviceStore.Device(id: UUID(), name: "PDSH-Lamp", rssi: -40)
        pdshBoard.state = "已连接"
        pdshBoard.linkState = "本次未发现 Link"
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: pdshBoard, trustConnectedDevices: true, isBoard: false))

        // Generic Link device mid-discovery (before didDiscoverServices or negotiating Link)
        var midDiscovery = BLEDeviceStore.Device(id: UUID(), name: "Desk Lamp", rssi: -40)
        midDiscovery.state = "已连接"
        midDiscovery.linkState = "未发现 Link"
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: midDiscovery, trustConnectedDevices: true, isBoard: false))

        midDiscovery.linkState = "发现 Link 特征中"
        midDiscovery.allowRead = true
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: midDiscovery, trustConnectedDevices: true, isBoard: false))

        // Identified Link device
        var linkDevice = BLEDeviceStore.Device(id: UUID(), name: "Desk Lamp", rssi: -40)
        linkDevice.state = "已连接"
        linkDevice.linkDeviceID = "lamp-01"
        linkDevice.linkTools = ["light.set"]
        linkDevice.allowRead = true
        XCTAssertNil(GattBotTrigger.connectedTrigger(for: linkDevice, trustConnectedDevices: true, isBoard: false))
    }
}
