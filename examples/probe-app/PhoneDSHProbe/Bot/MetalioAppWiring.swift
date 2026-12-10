// SPDX-License-Identifier: MIT
// App side of metalio-elf-app-v1 Bot tools (spec/device/v1/metalio-elf-app.md §4), DEBUG only.
// Wires `MetalioAppToolHost` (Sources/PhoneDSHBot) to:
//   - `FirmwareBuilderModel.shared.buildMetalioApp` (on-iPhone LLVM WASI RISC-V ilp32f ELF compiler)
//   - `MetalioTransferModel.shared` (open-device-v1 pinned LAN HTTPS + MCP, or stock v2.0.89 HTTP/WS)
#if DEBUG
import Foundation
import PhoneDSH
import PhoneDSHAgentCore
import PhoneDSHBot
import PhoneDSHEngine

@MainActor
private final class MetalioSessionBuildCache {
    static let shared = MetalioSessionBuildCache()
    struct Entry: Sendable {
        let elfData: Data
        let iconXzic: Data
    }
    private var cache = MetalioBuildCache<Entry>(capacity: 16)

    func store(elfSha256: String, elfData: Data, iconXzic: Data) {
        cache.store(key: elfSha256, value: Entry(elfData: elfData, iconXzic: iconXzic))
    }

    func lookup(elfSha256: String) -> Entry? {
        cache.lookup(key: elfSha256)
    }
}

@MainActor
enum MetalioAppWiring {
    private static var buildInFlight = false
    private static var sdkSyncTasks: [String: Task<Void, Never>] = [:]

    static func attach(runtime: BotMCPRuntime) async {
        await runtime.setMetalioAppTools(makeHost())
    }

    /// Materializes `app_api.h`, `app_util.h`, and `decimal.h` from bundled `FirmwareBuilder/metalio-sdk.js`
    /// into a `metalio:`-bound Bot's live Worker VFS workspace (`./imports/sdk/`), skipping when the
    /// materialized workspace already contains identical bytes.
    static func scheduleSDKMaterialization(
        botID: String,
        remote: BotDSHRemoteRuntime,
        workspaceRoot: URL
    ) {
        guard DeviceBotRegistry.shared.isMetalioBot(botID) else { return }
        guard sdkSyncTasks[botID] == nil else { return }
        let task = Task { @MainActor in
            defer { sdkSyncTasks.removeValue(forKey: botID) }
            await ensureSDKHeadersMaterialized(
                botID: botID,
                remote: remote,
                workspaceRoot: workspaceRoot
            )
        }
        sdkSyncTasks[botID] = task
    }

    static func ensureSDKHeadersMaterialized(
        botID: String,
        remote: BotDSHRemoteRuntime,
        workspaceRoot: URL
    ) async {
        guard DeviceBotRegistry.shared.isMetalioBot(botID) else { return }
        guard let codeDir = FirmwareBuilderSchemeHandler.codeDirectory else { return }
        let sdkJSURL = codeDir.appendingPathComponent("metalio-sdk.js", isDirectory: false)
        let headers: [MetalioSDKHeaderFile]
        do {
            headers = try MetalioSDKHeaders.extract(fromFileURL: sdkJSURL)
        } catch {
            ChatModel.appendDiagnostic(
                "metalio-sdk-materialize bot=\(botID) extract-failed: \(NativeLogRedaction.error(error))")
            return
        }
        let botDataDirectory = BotSessionRegistry.botDataDirectory
        if MetalioSDKHeaders.isAlreadyMaterialized(
            files: headers,
            workspaceRoot: workspaceRoot,
            botID: botID,
            botDataDirectory: botDataDirectory
        ) {
            return
        }
        let context: (transport: any DSHRemoteTransport, sessionID: String)
        do {
            context = try await remote.attachmentImportContext()
        } catch {
            ChatModel.appendDiagnostic(
                "metalio-sdk-materialize bot=\(botID) context-failed: \(NativeLogRedaction.error(error))")
            return
        }
        let botRoot = BotWorkspaceLayout.botRoot(botId: botID, dataDirectory: botDataDirectory)
        let manifest = WebEngineDirectoryImportManifest(
            sessionID: context.sessionID,
            targetDirectory: botRoot,
            entryName: MetalioSDKHeaders.entryName,
            directories: [],
            files: headers.map { WebEngineDirectoryImportFile(path: $0.fileName, size: $0.data.count) },
            totalBytes: headers.reduce(0) { $0 + $1.data.count }
        )
        let sink = PhoneDSHWorkspaceImportSink(transport: context.transport)
        var importID: String?
        do {
            let started = try await sink.begin(manifest)
            importID = started
            let chunk = 1 << 20
            for file in headers {
                var offset = 0
                while offset < file.data.count {
                    let end = min(offset + chunk, file.data.count)
                    try await sink.write(
                        importID: started,
                        path: file.fileName,
                        offset: offset,
                        data: file.data.subdata(in: offset..<end)
                    )
                    offset = end
                }
            }
            let result = try await sink.commit(importID: started)
            ChatModel.appendDiagnostic(
                "metalio-sdk-materialize bot=\(botID) ok path=\(result.absolutePath) files=\(result.fileCount) bytes=\(result.totalBytes)")
        } catch {
            if let importID { await sink.abort(importID: importID) }
            ChatModel.appendDiagnostic(
                "metalio-sdk-materialize bot=\(botID) import-failed: \(NativeLogRedaction.error(error))")
        }
    }

    static func makeHost() -> MetalioAppToolHost {
        MetalioAppToolHost(
            deviceKey: { botID in
                await MainActor.run {
                    DeviceBotRegistry.shared.metalioKey(forBot: botID)
                }
            },
            connect: { req in
                let result = await MetalioTransferModel.shared.connectForBot(request: req)
                switch result {
                case .success(let snap):
                    return .connected(snap)
                case .failure(let err):
                    return .failed(code: "connect_failed", message: err.message)
                }
            },
            build: { req in
                if case .failure(let err) = await MainActor.run(body: { FirmwareBuilderModel.pack() }) {
                    return .failed(code: "build_failed", message: err.message)
                }
                let activityToken: UInt64? = await MainActor.run {
                    let builder = FirmwareBuilderModel.shared
                    guard !Self.buildInFlight, !builder.running else {
                        return nil
                    }
                    Self.buildInFlight = true
                    return MetalioTransferModel.shared.beginBotActivity("正在编译 Metalio 墨水屏应用…")
                }
                guard let activityToken else {
                    return .busy
                }
                let outcome = await FirmwareBuilderModel.shared.buildMetalioApp(
                    source: req.source,
                    iconPbm: req.iconPbm
                )
                return await MainActor.run {
                    Self.buildInFlight = false
                    MetalioTransferModel.shared.endBotActivity(activityToken)
                    switch outcome {
                    case .success(let built):
                        MetalioSessionBuildCache.shared.store(
                            elfSha256: built.elfSha256, elfData: built.elfData, iconXzic: built.iconXzic)
                        return .built(MetalioBuildInfo(
                            elfSha256: built.elfSha256,
                            bytes: built.elfData.count,
                            compileMs: built.compileMs,
                            linkMs: built.linkMs,
                            totalMs: built.totalMs
                        ))
                    case .failure(let err):
                        return .failed(code: "build_failed", message: err.message)
                    }
                }
            },
            listApps: {
                let result = await MetalioTransferModel.shared.listForBot()
                switch result {
                case .success(let snap):
                    return .loaded(snap)
                case .failure(let err):
                    if err.kind == .notConnected || err.message == "not_connected" { return .notConnected }
                    return .failed(code: "connect_failed", message: err.message)
                }
            },
            lookupBuild: { elfSha256 in
                await MainActor.run {
                    guard let entry = MetalioSessionBuildCache.shared.lookup(elfSha256: elfSha256) else {
                        return nil
                    }
                    return MetalioCachedBuild(elfSha256: elfSha256, bytes: entry.elfData.count)
                }
            },
            connectedHost: {
                await MainActor.run {
                    MetalioTransferModel.shared.effectiveConnectedHost
                }
            },
            install: { req in
                guard let entry = await MainActor.run(body: {
                    MetalioSessionBuildCache.shared.lookup(elfSha256: req.elfSha256)
                }) else {
                    return .noBuild
                }
                let result = await MetalioTransferModel.shared.installForBot(
                    elfData: entry.elfData,
                    elfSha256: req.elfSha256,
                    iconXzic: entry.iconXzic,
                    request: req
                )
                switch result {
                case .success(let receipt):
                    return .installed(
                        host: receipt.host,
                        name: req.name,
                        appId: req.appId,
                        bytes: entry.elfData.count,
                        elapsedMs: receipt.elapsedMs
                    )
                case .failure(let err):
                    if err.kind == .notConnected || err.message == "not_connected" { return .notConnected }
                    return .failed(code: err.kind == .busy ? "busy" : "install_failed", message: err.message)
                }
            },
            remove: { req in
                let result = await MetalioTransferModel.shared.removeForBot(name: req.name)
                switch result {
                case .success(let receipt):
                    return .removed(host: receipt.host, name: req.name, deletedCount: receipt.deleted)
                case .failure(let err):
                    if err.kind == .notConnected || err.message == "not_connected" { return .notConnected }
                    return .failed(code: err.kind == .busy ? "busy" : "remove_failed", message: err.message)
                }
            }
        )
    }
}
#endif
