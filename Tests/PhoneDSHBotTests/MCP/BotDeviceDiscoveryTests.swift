// SPDX-License-Identifier: MIT

import XCTest
@testable import PhoneDSHBot

private actor RecordingDiscoveryHost: BotDeviceDiscoveryHost {
    private(set) var requests: [BotDeviceDiscoveryRequest] = []
    var snapshot: BotDeviceDiscoverySnapshot

    init(snapshot: BotDeviceDiscoverySnapshot) {
        self.snapshot = snapshot
    }

    func discover(request: BotDeviceDiscoveryRequest) async throws -> BotDeviceDiscoverySnapshot {
        requests.append(request)
        return snapshot
    }
}

final class BotDeviceDiscoveryTests: XCTestCase {
    func testStaticCatalogCountsStayUnchangedAndRuntimeAdvertisesWhenInstalled() async throws {
        XCTAssertEqual(BotToolCatalog.p0Names.count, 17)
        XCTAssertFalse(BotToolCatalog.p0Names.contains("DiscoverDevices"))
        XCTAssertFalse(BotToolCatalog.allDefinitions.contains { $0.name == "DiscoverDevices" })
        XCTAssertFalse(BotWidgetCardType.deviceConnect.isPhoneP0)

        let fixture = try makeBotMCPFixture()
        defer { fixture.cleanup() }

        let beforeAll = await fixture.runtime.toolDefinitions(callerBotID: nil)
        XCTAssertFalse(beforeAll.contains { $0.name == "DiscoverDevices" })

        let host = RecordingDiscoveryHost(snapshot: BotDeviceDiscoverySnapshot())
        await fixture.runtime.setDeviceDiscoveryTools(host)

        let afterAll = await fixture.runtime.toolDefinitions(callerBotID: nil)
        XCTAssertTrue(afterAll.contains { $0.name == "DiscoverDevices" })

        let afterCaller = await fixture.runtime.toolDefinitions(callerBotID: "main")
        XCTAssertTrue(afterCaller.contains { $0.name == "DiscoverDevices" })
    }

    func testDiscoverDevicesRunsLiveScanMergesConnectedAndMultiTVCandidatesAndSuppressesTrailingText() async throws {
        let fixture = try makeBotMCPFixture()
        defer { fixture.cleanup() }
        _ = try await fixture.runtime.issueSession(botId: "main", sessionId: "gb-main", kind: .chat)

        let host = RecordingDiscoveryHost(snapshot: BotDeviceDiscoverySnapshot(
            connected: [
                BotDiscoveredConnectedDevice(
                    id: "adb:tv:living-room",
                    name: "客厅电视",
                    category: "tv",
                    transport: "adb",
                    botId: "bot-tv-living",
                    online: true,
                    endpoint: "192.168.1.20:5555"
                ),
                BotDiscoveredConnectedDevice(
                    id: "adb:tv:study-offline",
                    name: "书房电视",
                    category: "tv",
                    transport: "adb",
                    botId: "bot-tv-study",
                    online: false,
                    endpoint: "192.168.1.21:5555"
                ),
            ],
            candidates: [
                // Matches bound+online TV -> merges into connected[] instead of duplicating in candidates[]
                BotDiscoveredCandidateDevice(
                    id: "tv:192.168.1.20:5555",
                    name: "LivingRoomTV",
                    category: "tv",
                    transport: "adb",
                    address: "192.168.1.20",
                    port: 5555,
                    connectable: true
                ),
                // Matches bound+offline TV -> stays connectable in candidates[] for reconnect
                BotDiscoveredCandidateDevice(
                    id: "tv:192.168.1.21:5555",
                    name: "StudyTV",
                    category: "tv",
                    transport: "adb",
                    address: "192.168.1.21",
                    port: 5555,
                    connectable: true
                ),
                // Two distinct unbound TVs -> MUST NOT collapse into one
                BotDiscoveredCandidateDevice(
                    id: "tv:192.168.1.35:5555",
                    name: "MiTV-Bedroom",
                    category: "tv",
                    transport: "adb",
                    address: "192.168.1.35",
                    port: 5555,
                    connectable: true
                ),
                BotDiscoveredCandidateDevice(
                    id: "tv:192.168.1.36:5555",
                    name: "SonyTV-Guest",
                    category: "tv",
                    transport: "adb",
                    address: "192.168.1.36",
                    port: 5555,
                    connectable: true
                ),
            ]
        ))
        await fixture.runtime.setDeviceDiscoveryTools(host)
        await fixture.runtime.beginTurn(
            sessionId: "gb-main",
            hidden: false,
            origin: BotTurnOrigin(rpcId: "user-action:nonce-1")
        )

        let result = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object([
                "query": .string("SonyTV"),
                "categories": .array([.string("tv"), .string("ble")]),
                "timeout_ms": .number(3500),
            ])
        )
        XCTAssertNil(result.isError)
        let recordedRequests = await host.requests
        XCTAssertEqual(recordedRequests.count, 1)
        XCTAssertEqual(recordedRequests.first?.categories, [.tv, .ble])
        XCTAssertEqual(recordedRequests.first?.timeoutMilliseconds, 3500)
        XCTAssertEqual(result.content.first?["text"]?.stringValue, BotDeviceConnectCardBuilder.presentedText)

        let card = try XCTUnwrap(result.structuredContent?["card"]?.objectValue)
        XCTAssertEqual(card["cardType"]?.stringValue, "device_connect")
        XCTAssertEqual(card["query"]?.stringValue, "SonyTV")
        XCTAssertEqual(card["scannedCategories"]?.arrayValue?.compactMap(\.stringValue), ["tv", "ble"])

        let connected = try XCTUnwrap(card["connected"]?.arrayValue)
        XCTAssertEqual(connected.count, 2)
        let candidates = try XCTUnwrap(card["candidates"]?.arrayValue)
        // Bound+online 192.168.1.20 merged; 192.168.1.21 + 192.168.1.35 + 192.168.1.36 kept distinct!
        XCTAssertEqual(candidates.count, 3)
        // Query ranking puts SonyTV first without dropping other live TVs.
        XCTAssertEqual(candidates.first?["name"]?.stringValue, "SonyTV-Guest")
        XCTAssertNil(card["troubleshooting"], "troubleshooting omitted when candidates is non-empty")

        // Verify durable card.presented + companion rollback-safe ui.send_to_user fallback
        let events = try await botEvents(fixture.store)
        let presented = try XCTUnwrap(events.first { $0.type == "card.presented" })
        XCTAssertEqual(presented.data["tool"]?.stringValue, "DiscoverDevices")
        XCTAssertEqual(presented.data["card"]?["cardType"]?.stringValue, "device_connect")
        let cardID = try XCTUnwrap(presented.data["id"]?.stringValue)
        let fallbackText = try XCTUnwrap(card["fallbackText"]?.stringValue)
        XCTAssertFalse(fallbackText.isEmpty)
        let fallbackEvent = try XCTUnwrap(events.first {
            $0.type == "ui.send_to_user" && $0.data["fallbackForCardID"]?.stringValue == cardID
        })
        XCTAssertEqual(fallbackEvent.data["id"]?.stringValue, "fallback-\(cardID)")
        XCTAssertEqual(fallbackEvent.data["text"]?.stringValue, fallbackText)
        XCTAssertFalse(events.contains { $0.type == "approval.requested" })

        let projector = BotSessionLogProjector()
        let projected = projector.project(
            botID: "main",
            sessionID: "gb-main",
            sessionEvents: [
                BotDSHSessionEvent(type: "tool/call", seq: 1, time: 1000, data: [
                    "callId": .string("call-dd-1"),
                    "name": .string("mcp__phone__DiscoverDevices"),
                    "arguments": .string("{}"),
                ]),
                BotDSHSessionEvent(type: "tool/result", seq: 2, time: 1100, data: [
                    "callId": .string("call-dd-1"),
                    "message": .object([
                        "toolCallId": .string("call-dd-1"),
                        "content": .array([.object([
                            "type": .string("text"),
                            "text": .string(BotDeviceConnectCardBuilder.presentedText),
                        ])]),
                    ]),
                ]),
                // DSH injects a synthetic runtime-context user/message before the
                // model's final step; it MUST NOT clear awaitingDeviceConnectCard annotation.
                BotDSHSessionEvent(
                    type: "user/message",
                    seq: 3,
                    time: 1150,
                    data: [
                        "role": .string("user"),
                        "content": .array([.object([
                            "type": .string("text"),
                            "text": .string("Current runtime context. This snapshot supersedes earlier runtime-context snapshots."),
                        ])]),
                    ],
                    surfaceOp: .append
                ),
                BotDSHSessionEvent(
                    type: "user/message",
                    seq: 4,
                    time: 1160,
                    data: [
                        "role": .string("user"),
                        "source": .object(["kind": .string("runtime-context")]),
                        "content": .array([.object([
                            "type": .string("text"),
                            "text": .string("runtime snapshot with non-user source kind"),
                        ])]),
                    ],
                    surfaceOp: .replace(startSeq: 0, endSeq: 1)
                ),
                BotDSHSessionEvent(type: "assistant/message", seq: 5, time: 1200, data: [
                    "message": .object([
                        "content": .array([.object([
                            "type": .string("text"),
                            "text": .string("这里不应该再重复播报设备列表"),
                        ])]),
                    ]),
                ]),
            ],
            uiEvents: events
        )
        let cardRow = try XCTUnwrap(projected.rows.first { $0.body.cardType == .deviceConnect })
        XCTAssertEqual(cardRow.body.type, .widget)
        // Rollback-safe render-only suppression: companion fallback row AND trailing assistant prose
        // remain durable in projection with explicit render-suppression metadata so older clients
        // never display an empty turn while new clients suppress them at render time.
        let companionFallbackRow = try XCTUnwrap(projected.rows.first { $0.id == "fallback-\(cardID)" })
        XCTAssertEqual(companionFallbackRow.body["fallbackForCardID"]?.stringValue, cardID)
        XCTAssertEqual(companionFallbackRow.body["text"]?.stringValue, fallbackText)
        let trailingTextRows = projected.rows.filter {
            $0.body.type == .text && $0.role == "assistant" && $0.id != "fallback-\(cardID)"
        }
        XCTAssertEqual(trailingTextRows.count, 1)
        XCTAssertEqual(trailingTextRows.first?.body["suppressedByCardType"]?.stringValue, "device_connect")

        let display = BotDisplayContract.project(cardRow, profile: .phoneP0)
        XCTAssertEqual(display.surface, "device-connect-card")
        XCTAssertEqual(display.wire.type, "widget")
        XCTAssertTrue(display.renderable)

        // Verify SendToUser is suppressed for the remainder of the turn
        let sendResult = try await registerAndExecute(
            fixture.runtime,
            name: "SendToUser",
            arguments: .object(["message": .string("redundant follow-up")]),
            callId: "call-send-after-dd"
        )
        XCTAssertEqual(sendResult.isError, true)
        XCTAssertEqual(sendResult.structuredContent?["error"]?["code"]?.stringValue, "invalid_arguments")
    }

    func testEmptyScanEmitsFilteredTroubleshootingAndRemainsRenderable() async throws {
        let fixture = try makeBotMCPFixture()
        defer { fixture.cleanup() }
        _ = try await fixture.runtime.issueSession(botId: "main", sessionId: "gb-main", kind: .chat)

        let host = RecordingDiscoveryHost(snapshot: BotDeviceDiscoverySnapshot(connected: [], candidates: []))
        await fixture.runtime.setDeviceDiscoveryTools(host)

        // BLE-only empty scan omits Wi-Fi/manual-IP items
        let bleResult = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object(["categories": .array([.string("ble")])]),
            callId: "call-empty-ble"
        )
        XCTAssertNil(bleResult.isError)
        let bleCard = try XCTUnwrap(bleResult.structuredContent?["card"]?.objectValue)
        let bleItems = try XCTUnwrap(bleCard["troubleshooting"]?.arrayValue)
        let bleCodes = bleItems.compactMap { $0["code"]?.stringValue }
        XCTAssertTrue(bleCodes.contains("bluetooth"))
        XCTAssertTrue(bleCodes.contains("rescan"))
        XCTAssertFalse(bleCodes.contains("same_wifi"))
        XCTAssertFalse(bleCodes.contains("manual_ip"))
        for item in bleItems {
            let label = item["label"]?.stringValue ?? ""
            XCTAssertFalse(label.isEmpty)
            XCTAssertLessThanOrEqual(label.count, BotDeviceConnectCardBuilder.maxTroubleshootingLabelLength)
        }

        let display = BotDisplayContract.project(
            BotRow(
                id: "card-empty",
                botID: "main",
                seq: 1,
                updatedSeq: 1,
                kind: .sendMessage,
                body: BotRowBody(type: .widget, cardType: .deviceConnect, additionalProperties: bleCard),
                provenance: BotRowProvenance(eventIDs: ["evt-1"], trust: BotRowProvenance.model, tainted: false),
                createdAt: 1000
            ),
            profile: .phoneP0
        )
        XCTAssertEqual(display.surface, "device-connect-card")
        XCTAssertTrue(display.renderable, "Empty scan with troubleshooting MUST remain renderable")

        // TV-only empty scan omits bluetooth and includes manual_ip action
        let tvResult = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object(["categories": .array([.string("tv")])]),
            callId: "call-empty-tv"
        )
        let tvCard = try XCTUnwrap(tvResult.structuredContent?["card"]?.objectValue)
        let tvCodes = try XCTUnwrap(tvCard["troubleshooting"]?.arrayValue).compactMap { $0["code"]?.stringValue }
        XCTAssertFalse(tvCodes.contains("bluetooth"))
        XCTAssertTrue(tvCodes.contains("same_wifi"))
        XCTAssertTrue(tvCodes.contains("manual_ip"))
    }

    func testNonChatAndHiddenPrincipalsFailClosedWithPermissionDenied() async throws {
        let fixture = try makeBotMCPFixture()
        defer { fixture.cleanup() }
        let host = RecordingDiscoveryHost(snapshot: BotDeviceDiscoverySnapshot())
        await fixture.runtime.setDeviceDiscoveryTools(host)

        for (index, kind) in [BotSessionKind.task, .routine, .verifier].enumerated() {
            let sessionId = "s-\(kind.rawValue)-\(index)"
            _ = try await fixture.runtime.issueSession(botId: "main", sessionId: sessionId, kind: kind)
            let result = try await registerAndExecute(
                fixture.runtime,
                name: "DiscoverDevices",
                arguments: .object([:]),
                sessionId: sessionId,
                callId: "call-deny-\(index)"
            )
            XCTAssertEqual(result.isError, true)
            XCTAssertEqual(result.structuredContent?["error"]?["code"]?.stringValue, "permission_denied")
        }

        // Hidden chat turn also fails closed
        _ = try await fixture.runtime.issueSession(botId: "main", sessionId: "gb-hidden", kind: .chat)
        await fixture.runtime.beginTurn(sessionId: "gb-hidden", hidden: true)
        let hiddenResult = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object([:]),
            sessionId: "gb-hidden",
            callId: "call-deny-hidden"
        )
        XCTAssertEqual(hiddenResult.isError, true)
        XCTAssertEqual(hiddenResult.structuredContent?["error"]?["code"]?.stringValue, "permission_denied")

        let deniedRequests = await host.requests
        XCTAssertTrue(deniedRequests.isEmpty, "Denied principals must never invoke live discovery")
        let events = try await botEvents(fixture.store)
        XCTAssertFalse(events.contains { $0.type == "card.presented" })
    }

    func testInvalidArgumentsFailClosedWithoutEmittingCard() async throws {
        let fixture = try makeBotMCPFixture()
        defer { fixture.cleanup() }
        _ = try await fixture.runtime.issueSession(botId: "main", sessionId: "gb-main", kind: .chat)
        let host = RecordingDiscoveryHost(snapshot: BotDeviceDiscoverySnapshot())
        await fixture.runtime.setDeviceDiscoveryTools(host)

        let badCategory = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object(["categories": .array([.string("usb")])]),
            callId: "call-bad-cat"
        )
        XCTAssertEqual(badCategory.isError, true)
        XCTAssertEqual(badCategory.structuredContent?["error"]?["code"]?.stringValue, "invalid_arguments")

        let badTimeout = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object(["timeout_ms": .number(500)]),
            callId: "call-bad-timeout"
        )
        XCTAssertEqual(badTimeout.isError, true)
        XCTAssertEqual(badTimeout.structuredContent?["error"]?["code"]?.stringValue, "invalid_arguments")

        let badQuery = try await registerAndExecute(
            fixture.runtime,
            name: "DiscoverDevices",
            arguments: .object(["query": .string(String(repeating: "a", count: 81))]),
            callId: "call-bad-query"
        )
        XCTAssertEqual(badQuery.isError, true)
        XCTAssertEqual(badQuery.structuredContent?["error"]?["code"]?.stringValue, "invalid_arguments")

        let invalidRequests = await host.requests
        XCTAssertTrue(invalidRequests.isEmpty)
        let events = try await botEvents(fixture.store)
        XCTAssertFalse(events.contains { $0.type == "card.presented" })
    }

    func testEffectClassificationIsReadAuto() {
        let effect = BotToolEffectClassifier.effect(for: "mcp__phone__DiscoverDevices")
        XCTAssertEqual(effect.operation, "device.discovery.read")
        XCTAssertEqual(effect.resource, "device:discovery")
        XCTAssertEqual(effect.mutability, .read)
        XCTAssertEqual(effect.policy, .auto)
        XCTAssertTrue(effect.known)
    }

    func testStrictSupportedProtocolFilterExcludesUnsupportedBLEAndNonADBHosts() {
        // Supported PhoneDSH hardware protocols pass
        XCTAssertEqual(BotDeviceConnectCardBuilder.supportedBLECategory(name: "PhoneAgent-731A"), "board")
        XCTAssertEqual(BotDeviceConnectCardBuilder.supportedBLECategory(name: "TonoLink-02"), "board")
        XCTAssertEqual(BotDeviceConnectCardBuilder.supportedBLECategory(name: "Metalio-4Plus"), "metalio")
        XCTAssertEqual(BotDeviceConnectCardBuilder.supportedBLECategory(name: "PDSH-DevBoard"), "ble")
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.supportedBLECategory(name: "CustomBoard", linkDeviceID: "dev-123"),
            "ble"
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.supportedBLECategory(name: "CustomLink", linkToolCount: 2),
            "ble"
        )

        // Unsupported generic nearby BLE devices MUST be excluded
        XCTAssertNil(BotDeviceConnectCardBuilder.supportedBLECategory(name: "BH1098_BLE_YZ"))
        XCTAssertNil(BotDeviceConnectCardBuilder.supportedBLECategory(name: "AirPods Pro"))
        XCTAssertNil(BotDeviceConnectCardBuilder.supportedBLECategory(name: "Mi Smart Band 8"))
        XCTAssertNil(BotDeviceConnectCardBuilder.supportedBLECategory(name: "Apple Watch"))
        XCTAssertNil(BotDeviceConnectCardBuilder.supportedBLECategory(name: ""))

        // TV/ADB filter accepts verified ADB / Android TV and rejects generic non-ADB hosts
        XCTAssertTrue(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "android-tv", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: false))
        XCTAssertTrue(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "unknown", hasADBPort: true, hasADBBonjour: false, isAuthorizedOrRemembered: false))
        XCTAssertTrue(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "unknown", hasADBPort: false, hasADBBonjour: true, isAuthorizedOrRemembered: false))
        XCTAssertTrue(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "smart-tv", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: true))

        XCTAssertFalse(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "airplay", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: false))
        XCTAssertFalse(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "cast", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: false))
        XCTAssertFalse(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "roku", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: false))
        XCTAssertFalse(BotDeviceConnectCardBuilder.isSupportedADBTV(
            kind: "unknown", hasADBPort: false, hasADBBonjour: false, isAuthorizedOrRemembered: false))
    }

    func testLANCandidateClassificationAndDirectConnectRouting() throws {
        // Metalio E-Ink over LAN classifies as ("metalio", "open_device")
        let metalio = BotDeviceConnectCardBuilder.classifyLANCandidate(
            name: "Metalio E-Ink 4 Plus",
            host: "metalio-000001.local"
        )
        XCTAssertEqual(metalio.category, "metalio")
        XCTAssertEqual(metalio.transport, "open_device")

        let metalioByHost = BotDeviceConnectCardBuilder.classifyLANCandidate(
            name: "E-Ink Reader",
            host: "metalio-123456.local"
        )
        XCTAssertEqual(metalioByHost.category, "metalio")
        XCTAssertEqual(metalioByHost.transport, "open_device")

        // Generic LAN MCP service stays ("lan", "lan_mcp")
        let lanMCP = BotDeviceConnectCardBuilder.classifyLANCandidate(
            name: "Office MCP",
            host: "192.168.1.80"
        )
        XCTAssertEqual(lanMCP.category, "lan")
        XCTAssertEqual(lanMCP.transport, "lan_mcp")

        // Direct tap-「连接」routes: QR/credential-paired devices route directly into their
        // connection page / QR scanner (never to a dead-end text error).
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.connectRoute(
                category: "metalio",
                transport: "open_device",
                name: "Metalio E-Ink 4 Plus",
                address: "metalio-000001.local"
            ),
            .openMetalioQR
        )
        // Backward compatibility for previously-persisted Round 9b cards stored as lan/lan_mcp
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.connectRoute(
                category: "lan",
                transport: "lan_mcp",
                name: "Metalio E-Ink 4 Plus",
                address: "metalio-000001.local"
            ),
            .openMetalioQR
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.connectRoute(
                category: "lan",
                transport: "lan_mcp",
                name: "Office MCP",
                address: "192.168.1.80"
            ),
            .openLANMCPConnect
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.connectRoute(category: "tv", transport: "adb"),
            .directADB
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.connectRoute(category: "board", transport: "ble"),
            .directBLE
        )

        // Ensure card builder encodes Metalio open_device candidate cleanly
        let card = try BotDeviceConnectCardBuilder.buildCard(
            request: BotDeviceDiscoveryRequest(categories: [.lan]),
            snapshot: BotDeviceDiscoverySnapshot(
                connected: [],
                candidates: [
                    BotDiscoveredCandidateDevice(
                        id: "lan:metalio-000001",
                        name: "Metalio E-Ink 4 Plus",
                        category: metalio.category,
                        transport: metalio.transport,
                        address: "metalio-000001.local",
                        port: 8443,
                        connectable: true
                    )
                ]
            )
        )
        let encodedCandidate = try XCTUnwrap(card["candidates"]?.arrayValue?.first)
        XCTAssertEqual(encodedCandidate["category"]?.stringValue, "metalio")
        XCTAssertEqual(encodedCandidate["transport"]?.stringValue, "open_device")
    }

    func testOnlineBoundMetalioDeduplicatesLiveLANCandidateByNormalizedHost() {
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.normalizedLANHost(from: "metalio:https://Metalio-000001.local:8443/mcp"),
            "metalio-000001.local"
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.normalizedLANHost(from: "metalio:metalio-000001.local."),
            "metalio-000001.local"
        )
        XCTAssertEqual(
            BotDeviceConnectCardBuilder.normalizedLANHost(from: "172.19.5.48:8443"),
            "172.19.5.48"
        )

        let onlineMetalio = BotDiscoveredConnectedDevice(
            id: "metalio:metalio-000001.local",
            name: "Metalio 墨水屏",
            category: "metalio",
            transport: "open_device",
            botId: "bot-metalio-1",
            online: true,
            endpoint: "metalio-000001.local"
        )
        let liveMetalio = BotDiscoveredCandidateDevice(
            id: "lan:https://metalio-000001.local:8443/mcp",
            name: "Metalio E-Ink 4 Plus",
            category: "metalio",
            transport: "open_device",
            address: "metalio-000001.local",
            port: 8443,
            connectable: true
        )
        let secondUnboundMetalio = BotDiscoveredCandidateDevice(
            id: "lan:https://metalio-999999.local:8443/mcp",
            name: "Metalio E-Ink Study",
            category: "metalio",
            transport: "open_device",
            address: "metalio-999999.local",
            port: 8443,
            connectable: true
        )

        // Bound+online Metalio merges into connected[] ONLY; distinct second Metalio stays connectable.
        let onlineMerged = BotDeviceConnectCardBuilder.merge(
            connected: [onlineMetalio],
            candidates: [liveMetalio, secondUnboundMetalio],
            query: nil
        )
        XCTAssertEqual(onlineMerged.connected.count, 1)
        XCTAssertEqual(onlineMerged.candidates.map(\.id), [secondUnboundMetalio.id])

        // Bound+offline Metalio stays in connected[] (online: false) AND keeps live hit connectable for reconnect.
        let offlineMetalio = BotDiscoveredConnectedDevice(
            id: "metalio:metalio-000001.local",
            name: "Metalio 墨水屏",
            category: "metalio",
            transport: "open_device",
            botId: "bot-metalio-1",
            online: false,
            endpoint: nil
        )
        let offlineMerged = BotDeviceConnectCardBuilder.merge(
            connected: [offlineMetalio],
            candidates: [liveMetalio],
            query: nil
        )
        XCTAssertEqual(offlineMerged.connected.count, 1)
        XCTAssertEqual(offlineMerged.candidates.map(\.id), [liveMetalio.id])
    }

    func testDeviceHubDynamicPersonaReflectsRenamedProfile() {
        let renamed = BotProfile.deviceHubPersona(name: "智能硬件管家")
        XCTAssertTrue(renamed.contains("你是「智能硬件管家」"))
        XCTAssertFalse(renamed.contains("你是「我的设备」"))
        let fallback = BotProfile.deviceHubPersona(name: "   ")
        XCTAssertTrue(fallback.contains("你是「我的设备」"))
    }

    func testSharedGoldenFixturesDriveRealSwiftDefinitionsAndParser() throws {
        // (1) tool-catalog.phone.json -> deviceDiscovery.tools matches BotDeviceDiscoveryToolDefinitions.all
        let catalogRoot = try BotJSONValue.parse(try BotGoldenFixture.rawData("tool-catalog.phone"))
        let goldenTools = try XCTUnwrap(catalogRoot["deviceDiscovery"]?["tools"]?.arrayValue)
        XCTAssertEqual(goldenTools.count, BotDeviceDiscoveryToolDefinitions.all.count)
        for (expected, actual) in zip(goldenTools, BotDeviceDiscoveryToolDefinitions.all) {
            XCTAssertEqual(actual.name, expected["name"]?.stringValue)
            XCTAssertEqual(actual.description, expected["description"]?.stringValue)
            XCTAssertEqual(actual.inputSchema, expected["inputSchema"])
        }

        // (2) card-payload.phone.json -> deviceConnect.valid drives real request parser + builder parity + BotRowBody codec
        let cardsRoot = try BotJSONValue.parse(try BotGoldenFixture.rawData("card-payload.phone"))
        let deviceConnect = try XCTUnwrap(cardsRoot["deviceConnect"])
        let validCases = try XCTUnwrap(deviceConnect["valid"]?.arrayValue)
        let invalidCases = try XCTUnwrap(deviceConnect["invalid"]?.arrayValue)
        let schemaInvalidCases = try XCTUnwrap(deviceConnect["schemaInvalid"]?.arrayValue)
        XCTAssertFalse(validCases.isEmpty)
        XCTAssertFalse(invalidCases.isEmpty)
        XCTAssertFalse(schemaInvalidCases.isEmpty)
        for item in validCases {
            let args = try XCTUnwrap(item["args"])
            let parsedRequest = try BotDeviceConnectCardBuilder.parseRequest(args)
            let expectedCard = try XCTUnwrap(item["result"]?["card"])
            var cardObj = try XCTUnwrap(expectedCard.objectValue)

            // Drive real builder against snapshot reconstructed from the golden card and assert exact equality
            let snapshotConnected: [BotDiscoveredConnectedDevice] = (cardObj["connected"]?.arrayValue ?? []).compactMap { val in
                guard let obj = val.objectValue,
                      let id = obj["id"]?.stringValue,
                      let name = obj["name"]?.stringValue,
                      let category = obj["category"]?.stringValue,
                      let transport = obj["transport"]?.stringValue,
                      let online = obj["online"]?.boolValue else { return nil }
                return BotDiscoveredConnectedDevice(
                    id: id,
                    name: name,
                    category: category,
                    transport: transport,
                    botId: obj["botId"]?.stringValue,
                    bound: obj["bound"]?.boolValue,
                    online: online,
                    endpoint: obj["endpoint"]?.stringValue
                )
            }
            let snapshotCandidates: [BotDiscoveredCandidateDevice] = (cardObj["candidates"]?.arrayValue ?? []).compactMap { val in
                guard let obj = val.objectValue,
                      let id = obj["id"]?.stringValue,
                      let name = obj["name"]?.stringValue,
                      let category = obj["category"]?.stringValue,
                      let transport = obj["transport"]?.stringValue else { return nil }
                return BotDiscoveredCandidateDevice(
                    id: id,
                    name: name,
                    category: category,
                    transport: transport,
                    address: obj["address"]?.stringValue,
                    port: obj["port"]?.intValue,
                    peripheralId: obj["peripheralId"]?.stringValue,
                    bound: obj["bound"]?.boolValue,
                    online: obj["online"]?.boolValue,
                    connectable: obj["connectable"]?.boolValue ?? true
                )
            }
            let builtCard = try BotDeviceConnectCardBuilder.buildCard(
                request: parsedRequest,
                snapshot: BotDeviceDiscoverySnapshot(
                    connected: snapshotConnected,
                    candidates: snapshotCandidates,
                    title: cardObj["title"]?.stringValue
                ),
                cardKey: cardObj["cardKey"]?.stringValue
            )
            XCTAssertEqual(builtCard, expectedCard, "Swift builder output MUST match valid golden vector exactly")
            XCTAssertTrue(BotDeviceConnectCardBuilder.validateCardPayload(expectedCard))

            cardObj["type"] = .string("widget")
            let data = try JSONEncoder().encode(BotJSONValue.object(cardObj))
            let decoded = try JSONDecoder().decode(BotRowBody.self, from: data)
            XCTAssertEqual(decoded.cardType, .deviceConnect)
            var displayInput = cardObj
            displayInput["kind"] = .string("card")
            let projected = BotDisplayContract.project(displayInput, profile: .phoneP0)
            XCTAssertEqual(projected.surface, "device-connect-card")
            XCTAssertTrue(projected.renderable)
        }
        // (3) deviceConnect.invalid asserts stable errorCode enum values (never prose strings)
        for item in invalidCases {
            let args = try XCTUnwrap(item["args"])
            let expectedCode = try XCTUnwrap(item["result"]?["errorCode"]?.stringValue)
            do {
                _ = try BotDeviceConnectCardBuilder.parseRequest(args)
                XCTFail("Expected invalid deviceConnect args to fail with errorCode=\(expectedCode): \(args)")
            } catch let error as BotDeviceDiscoveryValidationError {
                XCTAssertEqual(error.code.rawValue, expectedCode, "Mismatched errorCode for args: \(args)")
            } catch {
                XCTFail("Expected BotDeviceDiscoveryValidationError(\(expectedCode)), got \(error)")
            }
        }
        // (4) deviceConnect.schemaInvalid asserts real payload validator rejects every malformed card
        for item in schemaInvalidCases {
            let card = try XCTUnwrap(item["result"]?["card"])
            XCTAssertFalse(
                BotDeviceConnectCardBuilder.validateCardPayload(card),
                "Expected schemaInvalid card to be rejected: \(card)"
            )
        }
    }
}
