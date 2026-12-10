// SPDX-License-Identifier: MIT

import Foundation
import XCTest
@testable import PhoneDSHBot

private actor MetalioTestLedger {
    var events: [String] = []
    var connectedHost: String? = "192.168.4.1"
    var transport: MetalioTransportMode = .stock
    var builds: [String: MetalioCachedBuild] = [
        mtElf: MetalioCachedBuild(elfSha256: mtElf, bytes: 3_072),
    ]
    var apps: [MetalioInstalledApp] = [
        MetalioInstalledApp(name: "hello", sizeBytes: 3_072),
    ]
    var failNextConnectWith: String?

    func record(_ event: String) { events.append(event) }
    func setConnectedHost(_ host: String?, transport: MetalioTransportMode = .stock) {
        connectedHost = host
        self.transport = transport
    }
    func setFailNextConnect(_ message: String?) { failNextConnectWith = message }
    func consumeFailNextConnect() -> String? {
        defer { failNextConnectWith = nil }
        return failNextConnectWith
    }
}

private let mtElf = String(repeating: "2", count: 64)
private let mtPin1 = "sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
private let mtPin2 = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
private let mtSecretToken = "pdsh_secret_token_0123456789ABCDEF!@#$%"

final class MetalioAppToolsTests: XCTestCase {
    private struct Rig {
        let fixture: BotMCPTestFixture
        let ledger: MetalioTestLedger
        var runtime: BotMCPRuntime { fixture.runtime }
    }

    private func makeRig() async throws -> Rig {
        let fixture = try makeBotMCPFixture()
        let ledger = MetalioTestLedger()
        let keys: @Sendable (String) async -> String? = { id in
            switch id {
            case "bot-metalio": return DeviceBotKey.metalio
            case "bot-other": return "dev-1"
            default: return nil
            }
        }
        let host = MetalioAppToolHost(
            deviceKey: keys,
            connect: { req in
                if let failMsg = await ledger.consumeFailNextConnect() {
                    return .failed(code: "connect_failed", message: failMsg)
                }
                let h = req.host ?? MetalioAppBinding.defaultHotspotHost
                await ledger.record("connect:\(h)")
                await ledger.setConnectedHost(h, transport: .stock)
                let apps = await ledger.apps
                return .connected(MetalioDeviceSnapshot(
                    host: h, sdMounted: true, totalBytes: 16_000_000, freeBytes: 12_000_000,
                    apps: apps, transport: .stock))
            },
            build: { req in
                await ledger.record("build")
                if req.source?.contains("BAD_CODE") == true {
                    return .failed(code: "build_failed", message: "app.c:1:1: error: bad syntax")
                }
                return .built(MetalioBuildInfo(
                    elfSha256: mtElf, bytes: 3_072, compileMs: 420, linkMs: 180, totalMs: 600))
            },
            listApps: {
                await ledger.record("list")
                guard let h = await ledger.connectedHost else { return .notConnected }
                let apps = await ledger.apps
                let transport = await ledger.transport
                return .loaded(MetalioDeviceSnapshot(
                    host: h, sdMounted: true, totalBytes: 16_000_000, freeBytes: 12_000_000,
                    apps: apps, transport: transport))
            },
            lookupBuild: { sha in await ledger.builds[sha] },
            connectedHost: { await ledger.connectedHost },
            install: { req in
                await ledger.record("install:\(req.name)")
                guard let h = await ledger.connectedHost else { return .notConnected }
                return .installed(host: h, name: req.name, appId: req.appId, bytes: 3_072, elapsedMs: 650)
            },
            remove: { req in
                await ledger.record("remove:\(req.name)")
                guard let h = await ledger.connectedHost else { return .notConnected }
                return .removed(host: h, name: req.name, deletedCount: 3)
            }
        )
        await fixture.runtime.setMetalioAppTools(host)
        for (bot, session) in [("bot-metalio", "gb-mt"), ("bot-other", "gb-ot")] {
            _ = try await fixture.runtime.issueSession(botId: bot, sessionId: session, kind: .chat)
            await beginUserTurn(fixture.runtime, sessionId: session, rpcId: "bot-\(session)")
        }
        return Rig(fixture: fixture, ledger: ledger)
    }

    private func runApproved(_ rig: Rig, name: String, args: BotJSONValue,
                             session: String = "gb-mt",
                             decision: BotApprovalDecision = .allowOnce) async throws -> BotMCPCallResult {
        let runtime = rig.runtime
        let task = Task {
            try await registerAndExecute(runtime, name: name, arguments: args, sessionId: session)
        }
        var id: String?
        for _ in 0..<500 {
            if let first = await runtime.approvals.pendingIDs.first { id = first; break }
            try await Task.sleep(nanoseconds: 2_000_000)
        }
        if let id {
            _ = await runtime.approvals.resolve(
                approvalId: id, decision: decision, digest: try BotArgumentsDigest.string(for: args))
        }
        return try await task.value
    }

    func testToolDefinitionsMatchFrozenGoldenCatalog() throws {
        let repoRoot = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        let url = repoRoot.appendingPathComponent("spec/bot/v1/golden/tool-catalog.phone.json")
        let data = try Data(contentsOf: url)
        let root = try JSONDecoder().decode(BotJSONValue.self, from: data)
        guard case .object(let rootObj) = root,
              case .object(let section) = rootObj["metalioElfApp"],
              case .array(let goldenTools) = section["tools"] else {
            return XCTFail("Missing metalioElfApp section in tool-catalog.phone.json")
        }
        XCTAssertEqual(goldenTools.count, MetalioAppToolDefinitions.all.count)
        for (index, item) in goldenTools.enumerated() {
            guard case .object(let obj) = item else { return XCTFail("Invalid tool entry") }
            let def = MetalioAppToolDefinitions.all[index]
            XCTAssertEqual(obj["name"]?.stringValue, def.name)
            XCTAssertEqual(obj["description"]?.stringValue, def.description)
            XCTAssertEqual(obj["inputSchema"], def.inputSchema)
        }
    }

    func testValidatorsRejectUnsafeHostsAndAppNames() {
        XCTAssertEqual(MetalioAppBinding.normalizeTransferHost("192.168.4.1"), "192.168.4.1")
        XCTAssertEqual(MetalioAppBinding.normalizeTransferHost("http://192.168.1.50/"), "192.168.1.50")
        XCTAssertNil(MetalioAppBinding.normalizeTransferHost("8.8.8.8"))
        XCTAssertNil(MetalioAppBinding.normalizeTransferHost("127.0.0.1"))
        XCTAssertNil(MetalioAppBinding.normalizeTransferHost("https://192.168.4.1"))
        XCTAssertNil(MetalioAppBinding.normalizeTransferHost("example.com"))

        XCTAssertTrue(MetalioAppBinding.isValidAppId("pomodoro_v1"))
        XCTAssertFalse(MetalioAppBinding.isValidAppId("BadUpper"))
        XCTAssertFalse(MetalioAppBinding.isValidAppId("1starts-digit"))

        XCTAssertTrue(MetalioAppBinding.isValidAppName("番茄钟"))
        XCTAssertFalse(MetalioAppBinding.isValidAppName("../escape"))
        XCTAssertFalse(MetalioAppBinding.isValidAppName("a/b"))
        XCTAssertFalse(MetalioAppBinding.isValidAppName("   "))

        XCTAssertTrue(MetalioAppBinding.isValidVersion("1.0.0"))
        XCTAssertFalse(MetalioAppBinding.isValidVersion("v1.0"))
    }

    func testCatalogGatingAndEndToEndBuildInstallRemove() async throws {
        let rig = try await makeRig(); defer { rig.fixture.cleanup() }
        let metalioTools = await rig.runtime.toolDefinitions(callerBotID: "bot-metalio").map(\.name)
        let otherTools = await rig.runtime.toolDefinitions(callerBotID: "bot-other").map(\.name)
        for name in MetalioAppToolNames.all {
            XCTAssertTrue(metalioTools.contains(name), "metalio bot should see \(name)")
            XCTAssertFalse(otherTools.contains(name), "other bot must not see \(name)")
        }

        let badConnect = try await registerAndExecute(
            rig.runtime,
            name: MetalioAppToolNames.connect,
            arguments: .object(["host": .string("8.8.8.8")]),
            sessionId: "gb-mt"
        )
        XCTAssertEqual(badConnect.isError, true)

        let buildRes = try await registerAndExecute(
            rig.runtime,
            name: MetalioAppToolNames.build,
            arguments: .object([:]),
            sessionId: "gb-mt"
        )
        XCTAssertNotEqual(buildRes.isError, true)

        let installRes = try await runApproved(
            rig,
            name: MetalioAppToolNames.install,
            args: .object([
                "elfSha256": .string(mtElf),
                "appId": .string("demo_counter"),
                "name": .string("hello"),
                "version": .string("1.0.0"),
            ])
        )
        XCTAssertNotEqual(installRes.isError, true, "install failed: \(installRes)")

        let removeRes = try await runApproved(
            rig,
            name: MetalioAppToolNames.remove,
            args: .object(["name": .string("hello")])
        )
        XCTAssertNotEqual(removeRes.isError, true, "remove failed: \(removeRes)")

        let events = await rig.ledger.events
        XCTAssertEqual(events, ["build", "install:hello", "list", "remove:hello"])
    }

    func testEnrollmentJsonRejectedOnLLMToolSurfaceWithoutTokenLeak() async throws {
        let rig = try await makeRig(); defer { rig.fixture.cleanup() }
        let secretEnrollment = """
        {"v":1,"url":"https://metalio-a1b2c3.local:8443/mcp","pins":["\(mtPin1)"],"token":"\(mtSecretToken)"}
        """

        // Tool schema must never expose enrollmentJson or Bearer token arguments to the LLM.
        if case .object(let schema) = MetalioAppToolDefinitions.connect.inputSchema,
           case .object(let props) = schema["properties"] {
            XCTAssertEqual(Set(props.keys), ["host"])
            XCTAssertNil(props["enrollmentJson"])
        } else {
            XCTFail("Expected MetalioConnect inputSchema properties object")
        }

        // Passing enrollmentJson alone or with host must be rejected fail-closed without calling
        // the connector or echoing the secret token.
        for badArgs: BotJSONValue in [
            .object(["enrollmentJson": .string(secretEnrollment)]),
            .object(["host": .string("192.168.4.1"), "enrollmentJson": .string(secretEnrollment)]),
        ] {
            let rejected = try await registerAndExecute(
                rig.runtime,
                name: MetalioAppToolNames.connect,
                arguments: badArgs,
                sessionId: "gb-mt"
            )
            XCTAssertEqual(rejected.isError, true)
            let serialized = try String(data: JSONEncoder().encode(rejected), encoding: .utf8) ?? ""
            XCTAssertFalse(serialized.contains(mtSecretToken))
        }

        let eventsAfterReject = await rig.ledger.events
        XCTAssertTrue(eventsAfterReject.isEmpty, "Connector must never run when enrollmentJson is passed")

        // Valid stock LAN connect -> list -> build -> install -> remove continues to work cleanly.
        let connRes = try await registerAndExecute(
            rig.runtime,
            name: MetalioAppToolNames.connect,
            arguments: .object(["host": .string("192.168.1.50")]),
            sessionId: "gb-mt"
        )
        XCTAssertNotEqual(connRes.isError, true)
        guard case .object(let connObj) = connRes.structuredContent else {
            return XCTFail("Expected object structuredContent")
        }
        XCTAssertEqual(connObj["host"]?.stringValue, "192.168.1.50")
        XCTAssertEqual(connObj["transport"]?.stringValue, MetalioTransportMode.stock.rawValue)
        XCTAssertNil(connObj["token"])

        let listRes = try await registerAndExecute(
            rig.runtime,
            name: MetalioAppToolNames.list,
            arguments: .object([:]),
            sessionId: "gb-mt"
        )
        XCTAssertNotEqual(listRes.isError, true)

        let buildRes = try await registerAndExecute(
            rig.runtime,
            name: MetalioAppToolNames.build,
            arguments: .object([:]),
            sessionId: "gb-mt"
        )
        XCTAssertNotEqual(buildRes.isError, true)

        let installRes = try await runApproved(
            rig,
            name: MetalioAppToolNames.install,
            args: .object([
                "elfSha256": .string(mtElf),
                "appId": .string("demo_stock"),
                "name": .string("hello"),
                "version": .string("1.0.0"),
            ])
        )
        XCTAssertNotEqual(installRes.isError, true, "install failed: \(installRes)")

        let removeRes = try await runApproved(
            rig,
            name: MetalioAppToolNames.remove,
            args: .object(["name": .string("hello")])
        )
        XCTAssertNotEqual(removeRes.isError, true, "remove failed: \(removeRes)")

        let events = await rig.ledger.events
        XCTAssertEqual(events, [
            "connect:192.168.1.50",
            "list",
            "build",
            "install:hello",
            "list",
            "remove:hello",
        ])

        XCTAssertLessThanOrEqual(MetalioAuthoringGuide.text.unicodeScalars.count, MetalioAuthoringGuide.maxScalars)
        XCTAssertFalse(MetalioAuthoringGuide.text.contains("enrollmentJson"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("open-device-v1"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("pdsh-lan-pair-v1"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("XZ_APP_CAP_NETWORK"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("network_open"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("download_start"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("./imports/sdk/app_api.h"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("./imports/sdk/app_util.h"))
        XCTAssertTrue(MetalioAuthoringGuide.text.contains("./imports/sdk/decimal.h"))
    }

    func testMetalioBuildCacheLRUEvictionNeverEvictsNewestOrRecentlyLookedUp() {
        var cache = MetalioBuildCache<Int>(capacity: 4)
        cache.store(key: "sha-1", value: 1)
        cache.store(key: "sha-2", value: 2)
        cache.store(key: "sha-3", value: 3)
        cache.store(key: "sha-4", value: 4)
        XCTAssertEqual(cache.count, 4)

        // Touch sha-1 so sha-2 becomes the least-recently-used entry.
        XCTAssertEqual(cache.lookup(key: "sha-1"), 1)

        // Inserting sha-5 must evict sha-2 (oldest), keeping sha-1 and sha-5.
        cache.store(key: "sha-5", value: 5)
        XCTAssertEqual(cache.count, 4)
        XCTAssertNil(cache.lookup(key: "sha-2"))
        XCTAssertEqual(cache.lookup(key: "sha-1"), 1)
        XCTAssertEqual(cache.lookup(key: "sha-5"), 5)

        // Stress: inserting 64 consecutive builds into capacity-16 cache must ALWAYS retain
        // the immediately stored build and the 15 preceding builds.
        var bigCache = MetalioBuildCache<Int>(capacity: 16)
        for i in 1...64 {
            let key = String(format: "%064d", i)
            bigCache.store(key: key, value: i)
            XCTAssertEqual(bigCache.lookup(key: key), i, "Just-inserted build \(i) must never be evicted")
            XCTAssertLessThanOrEqual(bigCache.count, 16)
        }
        XCTAssertNil(bigCache.lookup(key: String(format: "%064d", 48)))
        XCTAssertEqual(bigCache.lookup(key: String(format: "%064d", 49)), 49)
        XCTAssertEqual(bigCache.lookup(key: String(format: "%064d", 64)), 64)
    }

    func testConcurrentInstallAndBuildActorReentrancyGuardReturnsBusy() async throws {
        actor Gate {
            private var inInstaller = false
            private var overlapDetected = false
            private var enteredContinuations: [CheckedContinuation<Void, Never>] = []
            private var releaseContinuation: CheckedContinuation<Void, Never>?

            func enterInstaller() async {
                if inInstaller { overlapDetected = true }
                inInstaller = true
                for c in enteredContinuations { c.resume() }
                enteredContinuations.removeAll()
                await withCheckedContinuation { cont in
                    releaseContinuation = cont
                }
                inInstaller = false
            }

            func waitUntilInside() async {
                if inInstaller { return }
                await withCheckedContinuation { cont in
                    enteredContinuations.append(cont)
                }
            }

            func release() {
                releaseContinuation?.resume()
                releaseContinuation = nil
            }

            func sawOverlap() -> Bool { overlapDetected }
        }

        let gate = Gate()
        let host = MetalioAppToolHost(
            deviceKey: { id in id == "bot-metalio" ? DeviceBotKey.metalio : nil },
            connect: { _ in .failed(code: "connect_failed", message: "unused") },
            build: { _ in
                await gate.enterInstaller()
                return .built(MetalioBuildInfo(elfSha256: mtElf, bytes: 1024, compileMs: 10, linkMs: 10, totalMs: 20))
            },
            listApps: {
                .loaded(MetalioDeviceSnapshot(
                    host: "192.168.4.1", sdMounted: true, totalBytes: 10_000, freeBytes: 8_000,
                    apps: [MetalioInstalledApp(name: "hello", sizeBytes: 1024)]
                ))
            },
            lookupBuild: { sha in sha == mtElf ? MetalioCachedBuild(elfSha256: mtElf, bytes: 1024) : nil },
            connectedHost: { "192.168.4.1" },
            install: { req in
                await gate.enterInstaller()
                return .installed(host: "192.168.4.1", name: req.name, appId: req.appId, bytes: 1024, elapsedMs: 50)
            },
            remove: { req in
                await gate.enterInstaller()
                return .removed(host: "192.168.4.1", name: req.name, deletedCount: 1)
            }
        )

        let principal = BotGatewayPrincipal(botId: "bot-metalio", sessionId: "s1", kind: .chat, expiresAt: 1_900_000_000_000)
        let authority = BotTurnAuthority(rpcId: "rpc-1", turnId: "t-1", sessionId: "s1", origin: .user, isUserTurn: true)
        let installArgs: BotJSONValue = .object([
            "elfSha256": .string(mtElf),
            "appId": .string("demo_app"),
            "name": .string("hello"),
            "version": .string("1.0.0"),
        ])

        // Suspend BOTH install calls at requestApproval before either sets mutatingDevice,
        // proving actor re-entrancy after await requestApproval rejects the 2nd caller with `busy`.
        actor ApprovalGate {
            private var continuations: [CheckedContinuation<BotApprovalOutcome, Never>] = []
            func waitForApproval() async -> BotApprovalOutcome {
                await withCheckedContinuation { continuations.append($0) }
            }
            func count() -> Int { continuations.count }
            func approveNext() {
                guard !continuations.isEmpty else { return }
                continuations.removeFirst().resume(returning: BotApprovalOutcome(ok: true, allowed: true, approvalId: "ap-1", message: nil))
            }
        }
        let approvals = ApprovalGate()

        let task1 = Task {
            await host.install(arguments: installArgs, principal: principal, authority: authority) { _ in
                await approvals.waitForApproval()
            }
        }
        let task2 = Task {
            await host.remove(arguments: .object(["name": .string("hello")]), principal: principal, authority: authority) { _ in
                await approvals.waitForApproval()
            }
        }

        // Wait until both calls are suspended inside requestApproval
        for _ in 0..<200 {
            if await approvals.count() == 2 { break }
            try await Task.sleep(nanoseconds: 5_000_000)
        }
        let pendingCount = await approvals.count()
        XCTAssertEqual(pendingCount, 2)

        // Approve #1 -> enters installer and pauses on gate
        await approvals.approveNext()
        await gate.waitUntilInside()

        // Approve #2 while #1 is actively installing -> MUST return busy without overlapping!
        await approvals.approveNext()
        let res2 = await task2.value
        XCTAssertEqual(res2.isError, true)
        let res2JSON = try String(data: JSONEncoder().encode(res2), encoding: .utf8) ?? ""
        XCTAssertTrue(res2JSON.contains("\"busy\""), "Expected busy on overlapping mutation, got: \(res2JSON)")

        // Release #1 -> completes cleanly
        await gate.release()
        let res1 = await task1.value
        XCTAssertNotEqual(res1.isError, true)
        let overlapped = await gate.sawOverlap()
        XCTAssertFalse(overlapped, "Installer/remover must never overlap concurrently")

        // Concurrent MetalioAppBuild also returns busy for the second caller
        let build1 = Task {
            await host.build(arguments: .object([:]), principal: principal)
        }
        await gate.waitUntilInside()
        let build2Res = await host.build(arguments: .object([:]), principal: principal)
        XCTAssertEqual(build2Res.isError, true)
        let build2JSON = try String(data: JSONEncoder().encode(build2Res), encoding: .utf8) ?? ""
        XCTAssertTrue(build2JSON.contains("\"busy\""), "Expected busy on concurrent build, got: \(build2JSON)")
        await gate.release()
        let build1Res = await build1.value
        XCTAssertNotEqual(build1Res.isError, true)
    }

    func testMultiUnitMetalioBotBindingAndIPToOpenDeviceDeduplication() {
        let uuid1 = "ce6ec956-1111-4222-8333-123456789abc"
        let uuid2 = "df7fd067-2222-4333-8444-23456789abcd"

        // 1. Two distinct stock LAN Wi-Fi units -> distinct keys, no aliasing
        let stock1 = MetalioAppBinding.resolveBotBinding(host: "192.168.1.50", bindings: [:])
        XCTAssertEqual(stock1, MetalioBotBindingResolution(key: "metalio:192.168.1.50", alias: nil))
        let stock2 = MetalioAppBinding.resolveBotBinding(
            host: "192.168.1.51",
            bindings: ["metalio:192.168.1.50": "bot-1"]
        )
        XCTAssertEqual(stock2, MetalioBotBindingResolution(key: "metalio:192.168.1.51", alias: nil))

        // 2. Open-device-v1 unit first bound by hostname, then reconnected with device_id -> aliases hostname key (no duplicate Bot!)
        let upgradeToUUID = MetalioAppBinding.resolveBotBinding(
            host: "metalio-01.local",
            deviceID: uuid1,
            bindings: ["metalio:metalio-01.local": "bot-1"]
        )
        XCTAssertEqual(
            upgradeToUUID,
            MetalioBotBindingResolution(key: "metalio:\(uuid1)", alias: "metalio:metalio-01.local")
        )

        // 3. Reconnecting by hostname without device_id uses remembered host->device_id mapping -> same key!
        let reconnectByHost = MetalioAppBinding.resolveBotBinding(
            host: "METALIO-01.LOCAL.",
            deviceID: nil,
            knownHostDeviceIDs: ["metalio-01.local": uuid1],
            bindings: ["metalio:\(uuid1)": "bot-1"]
        )
        XCTAssertEqual(reconnectByHost, MetalioBotBindingResolution(key: "metalio:\(uuid1)", alias: nil))

        // 4. Second distinct open-device-v1 unit -> dedicated key with no alias (separate Bot!)
        let secondOpenDevice = MetalioAppBinding.resolveBotBinding(
            host: "metalio-02.local",
            deviceID: uuid2,
            knownHostDeviceIDs: ["metalio-01.local": uuid1],
            bindings: ["metalio:\(uuid1)": "bot-1"]
        )
        XCTAssertEqual(secondOpenDevice, MetalioBotBindingResolution(key: "metalio:\(uuid2)", alias: nil))

        // 5. Single stock AP hotspot (192.168.4.1) upgraded to open-device-v1 -> aliases hotspot key (no duplicate Bot!)
        let hotspotUpgrade = MetalioAppBinding.resolveBotBinding(
            host: "metalio-01.local",
            deviceID: uuid1,
            bindings: ["metalio:192.168.4.1": "bot-hotspot"]
        )
        XCTAssertEqual(
            hotspotUpgrade,
            MetalioBotBindingResolution(key: "metalio:\(uuid1)", alias: "metalio:192.168.4.1")
        )

        // 6. Multi-unit safety: if another specific unit exists alongside 192.168.4.1, new open-device does NOT hijack hotspot Bot
        let multiUnitNoHijack = MetalioAppBinding.resolveBotBinding(
            host: "metalio-02.local",
            deviceID: uuid2,
            bindings: [
                "metalio:192.168.4.1": "bot-hotspot",
                "metalio:192.168.1.50": "bot-unit-a",
            ]
        )
        XCTAssertEqual(multiUnitNoHijack, MetalioBotBindingResolution(key: "metalio:\(uuid2)", alias: nil))

        // 7. Legacy singleton `metalio:eink4plus` migrates cleanly for first unit
        let legacyUpgrade = MetalioAppBinding.resolveBotBinding(
            host: "metalio-01.local",
            deviceID: uuid1,
            bindings: [DeviceBotKey.metalio: "bot-legacy"]
        )
        XCTAssertEqual(
            legacyUpgrade,
            MetalioBotBindingResolution(key: "metalio:\(uuid1)", alias: DeviceBotKey.metalio)
        )
    }


}
