// SPDX-License-Identifier: MIT
// Regression for Bot rename from BotInfoPage: `BotProductionInfoService.rename`
// must emit a schema-valid P25 `ui.system_event{event:"renamed"}` envelope
// (`principal.kind == "chat"`, matching `spec/bot/v1/golden/projection.phone.json`),
// reject empty or >60 UTF-16-unit names before touching the durable log, and
// round-trip through `SQLiteDomainStore`, `BotEventEnvelopeCodec`, and
// `BotProfileCenter`.

import Foundation
import PhoneDSHBot
import XCTest

final class BotProductionRenameTests: XCTestCase {
    private var root: URL!
    private var domain: SQLiteDomainStore!
    private var profileStore: BotProfileStore!
    private var environment: BotProductionEnvironment!
    private var infoService: BotProductionInfoService!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("pdsh-bot-rename-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        infoService = nil
        environment = nil
        profileStore = nil
        domain = nil
        if let root { try? FileManager.default.removeItem(at: root) }
    }

    private func makeFixture() throws {
        domain = try SQLiteDomainStore(
            fileURL: root.appendingPathComponent("domain.sqlite"),
            now: { 5_000 }, startsBackgroundIntegrityCheck: false)
        profileStore = BotProfileStore(
            directory: root.appendingPathComponent("profiles", isDirectory: true),
            now: { 5_000 })
        environment = BotProductionEnvironment(
            domain: domain, botID: "main", sessionID: "gb-main",
            routineMachine: RoutineMachine(store: SQLiteRoutineStore(domainStore: domain)),
            memory: BotMemory(
                store: SQLiteBotMemoryDocumentStore(
                    eventLog: domain, botID: "main", now: { 5_000 }),
                botID: "main", now: { 5_000 }),
            grants: BotGrantStore(domainStore: domain, now: { 5_000 }),
            workspaceRoot: root)
        infoService = BotProductionInfoService(environment: environment)
    }

    func testRenameAppendsValidP25EventAndSyncsProfile() async throws {
        try makeFixture()
        _ = try await profileStore.bootstrapMainIfNeeded(legacyName: nil)
        let center = await MainActor.run {
            BotProfileCenter(botID: "main", store: profileStore, fallbackName: BotProfile.defaultMainName)
        }

        try await infoService.rename("  小智管家  ")

        let events = try await domain.events(after: 0, limit: 10)
        XCTAssertEqual(events.count, 1)
        let stored = try XCTUnwrap(events.first)
        try BotEventEnvelopeCodec.validate(stored, mode: .stored)
        XCTAssertEqual(stored.type, "ui.system_event")
        XCTAssertEqual(stored.principal.kind, "chat")
        XCTAssertEqual(stored.principal.botId, "main")
        XCTAssertEqual(stored.principal.sessionId, "gb-main")
        XCTAssertEqual(stored.data["event"]?.stringValue, "renamed")
        XCTAssertEqual(stored.data["botName"]?.stringValue, "小智管家")

        let context = try await environment.context()
        XCTAssertEqual(context.botName, "小智管家")

        try await center.rename("  小智管家  ")
        let displayName = await MainActor.run { center.displayName }
        XCTAssertEqual(displayName, "小智管家")
        let roster = try await profileStore.roster()
        XCTAssertEqual(roster.bots.first(where: { $0.id == "main" })?.name, "小智管家")
    }

    func testRenameRejectsEmptyAndOverlongNamesBeforeAppending() async throws {
        try makeFixture()

        do {
            try await infoService.rename("   \n\t ")
            XCTFail("whitespace-only name must fail")
        } catch let error as BotProductionError {
            XCTAssertFalse(error.localizedDescription.contains("operation couldn"))
        }

        let overlong = String(repeating: "名", count: 61)
        do {
            try await infoService.rename(overlong)
            XCTFail("name exceeding 60 UTF-16 units must fail before appending")
        } catch let error as BotProductionError {
            XCTAssertTrue(error.localizedDescription.contains("60"))
        }

        let head = try await domain.headCommitSeq()
        XCTAssertEqual(head, 0, "invalid renames must not write any durable event")
    }
}
