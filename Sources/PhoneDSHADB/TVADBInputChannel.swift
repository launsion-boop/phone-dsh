// SPDX-License-Identifier: MIT
import Foundation

/// Constants, DEX payload, and line-protocol formatters for the persistent Android TV
/// fast input daemon (`PdshInputDaemon`), inspired by StudyOnTV's `AdbInputDaemon` (f62def2).
///
/// Running `PdshInputDaemon` once via `app_process` over a persistent interactive ADB `shell_v2`
/// stream avoids cold-starting a new ART VM on every `/system/bin/input` invocation (350-900 ms
/// on Android TV boxes), cutting D-Pad / tap / swipe latency down to ~5-15 ms.
public enum TVADBInputDaemon {
    public static let dexByteCount = 6452
    public static let dexSha256 = "0f548a91d82bfcd0e20ed656628a7f93416ff5b4b386f8537307993b18740452"
    public static let remoteDexPath = "/data/local/tmp/pdsh-input-daemon-\(dexSha256.prefix(8)).dex"
    public static let daemonClassName = "PdshInputDaemon"

    /// Precompiled `classes.dex` from `scripts/tv-input-daemon/PdshInputDaemon.java` (`--min-api 21`).
    public static let dexBytes: Data = {
        let b64 = [
            "ZGV4CjAzNQBMRwwPRF4Rk8Q/2DKMMwdf5jBz+IXWpCw0GQAAcAAAAHhWNBIAAAAAAAAAAHAYAACLAAAAcAAAACoAAACcAgAAJAAA",
            "AEQDAAAHAAAA9AQAAC8AAAAsBQAAAgAAAKQGAABQEgAA5AYAAM4PAADQDwAA1w8AAOYPAADrDwAA7g8AAPYPAAD5DwAAARAAAAkQ",
            "AAAMEAAADxAAABMQAAAWEAAAGxAAAB8QAAApEAAALBAAADAQAAAzEAAAOBAAADwQAABAEAAASRAAAE0QAABSEAAAbhAAAIEQAACW",
            "EAAAsBAAAMsQAADkEAAAABEAACQRAABEEQAAZxEAAIMRAACdEQAAtBEAANERAADoEQAA+hEAAA0SAAAkEgAANxIAAFoSAABvEgAA",
            "gRIAAJMSAAC2EgAAyhIAAN4SAAD5EgAADRMAACETAAA4EwAAVBMAAHATAACVEwAAoRMAALcTAAC9EwAAxBMAAO0TAADwEwAA9BMA",
            "APgTAAAFFAAACRQAAA8UAAAYFAAAHRQAACYUAAArFAAALhQAADIUAABGFAAAWxQAAHAUAAB1FAAAghQAAK0UAADSFAAA/RQAABEV",
            "AAAsFQAANBUAAEEVAABJFQAAUBUAAFkVAABjFQAAbRUAAHoVAACGFQAAkRUAAJ0VAACsFQAAsBUAALgVAADKFQAA1RUAAOMVAADw",
            "FQAA+xUAAAIWAAAKFgAAExYAABYWAAAcFgAAIRYAACkWAAAuFgAANBYAADwWAABBFgAARBYAAFAWAABaFgAAZRYAAG4WAAB3FgAA",
            "ehYAAIQWAACNFgAAlhYAAKcWAACqFgAAtRYAAMAWAADHFgAAzhYAANEWAADZFgAA4xYAAOkWAAD3FgAA/hYAAAcXAAAJAAAACgAA",
            "AAwAAAAQAAAAGQAAABoAAAAbAAAAHAAAAB0AAAAeAAAAHwAAACAAAAAhAAAAIgAAACMAAAAkAAAAJQAAACYAAAAnAAAAKAAAACkA",
            "AAAqAAAAKwAAACwAAAAtAAAALgAAAC8AAAAwAAAAMQAAADIAAAAzAAAANAAAADUAAAA2AAAANwAAADgAAAA5AAAAPwAAAEkAAABL",
            "AAAATAAAAE0AAAALAAAAAQAAAPwOAAANAAAAAgAAAAQPAAAOAAAAAgAAAPwOAAAQAAAAAwAAAAAAAAARAAAAAwAAAPwOAAASAAAA",
            "BAAAAAAAAAAWAAAACgAAAAwPAAASAAAAFAAAAAAAAAAXAAAAFAAAAPwOAAAUAAAAGAAAABwPAAAYAAAAHAAAACQPAAASAAAAHQAA",
            "AAAAAAATAAAAHQAAACwPAAAXAAAAHQAAADQPAAAVAAAAHgAAADwPAAAXAAAAHgAAAPwOAAASAAAAIQAAAAAAAAAYAAAAIgAAAEQP",
            "AAA/AAAAJQAAAAAAAABAAAAAJQAAABwPAABBAAAAJQAAADwPAABCAAAAJQAAAEwPAABEAAAAJQAAAGQPAABFAAAAJQAAAHAPAABG",
            "AAAAJQAAAIAPAABHAAAAJQAAAIgPAABDAAAAJQAAAJgPAABIAAAAJQAAAKAPAABDAAAAJQAAAKgPAABIAAAAJQAAALAPAABDAAAA",
            "JQAAAPwOAABIAAAAJQAAALgPAABDAAAAJQAAAMAPAABJAAAAJgAAAAAAAABKAAAAJgAAAMgPAAAXAAAAKQAAAPwOAAAEACIAbgAA",
            "AAQAHACEAAAABQACADoAAAAYABQAPAAAAB8AEABhAAAAHwASAHIAAAAkACMAPQAAAAQAHQAFAAAABAAaAGIAAAAFABIABQAAAAUA",
            "GABkAAAABQAZAGUAAAAFABcAZgAAAAUAFgBnAAAABQAgAGwAAAAFAAUAfQAAAAUADQB/AAAABgASAHcAAAAHAAMAhwAAAAkAFQAF",
            "AAAACgAGAHEAAAAKABIAewAAAAoAEwCAAAAADwAcAAUAAAAPAAsAegAAABEAGwAFAAAAEgASAFgAAAASAB4AeAAAABQACABZAAAA",
            "FAARAF4AAAAUAAsAYAAAABYAAAB0AAAAFwAfAAUAAAAYAAIAdQAAABgACQCJAAAAGQAEAHYAAAAaAAEAbQAAABoAAQBvAAAAHAAS",
            "AAUAAAAcAAcAWwAAAB0AIgBXAAAAHQAhAGoAAAAdAAwAfAAAAB0AIwCCAAAAHQALAIYAAAAeABIABQAAAB4AHgAFAAAAHgAOAFUA",
            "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",
            "TAAISW5qZWN0b3IAAUoAAkpMAAFMAANMQ0MAAkxJAAJMSgAHTEpKSUZGSQACTEwAA0xMTAAaTFBkc2hJbnB1dERhZW1vbiRJbmpl",
            "Y3RvcjsAEUxQZHNoSW5wdXREYWVtb247ABNMYW5kcm9pZC9vcy9Mb29wZXI7ABhMYW5kcm9pZC9vcy9TeXN0ZW1DbG9jazsAGUxh",
            "bmRyb2lkL3ZpZXcvSW5wdXRFdmVudDsAF0xhbmRyb2lkL3ZpZXcvS2V5RXZlbnQ7ABpMYW5kcm9pZC92aWV3L01vdGlvbkV2ZW50",
            "OwAiTGRhbHZpay9hbm5vdGF0aW9uL0VuY2xvc2luZ0NsYXNzOwAeTGRhbHZpay9hbm5vdGF0aW9uL0lubmVyQ2xhc3M7ACFMZGFs",
            "dmlrL2Fubm90YXRpb24vTWVtYmVyQ2xhc3NlczsAGkxkYWx2aWsvYW5ub3RhdGlvbi9UaHJvd3M7ABhMamF2YS9pby9CdWZmZXJl",
            "ZFJlYWRlcjsAFUxqYXZhL2lvL0lucHV0U3RyZWFtOwAbTGphdmEvaW8vSW5wdXRTdHJlYW1SZWFkZXI7ABVMamF2YS9pby9Qcmlu",
            "dFN0cmVhbTsAEExqYXZhL2lvL1JlYWRlcjsAEUxqYXZhL2xhbmcvQ2xhc3M7ABVMamF2YS9sYW5nL0V4Y2VwdGlvbjsAEUxqYXZh",
            "L2xhbmcvRmxvYXQ7ACFMamF2YS9sYW5nL0lsbGVnYWxTdGF0ZUV4Y2VwdGlvbjsAE0xqYXZhL2xhbmcvSW50ZWdlcjsAEExqYXZh",
            "L2xhbmcvTG9uZzsAEExqYXZhL2xhbmcvTWF0aDsAIUxqYXZhL2xhbmcvTnVtYmVyRm9ybWF0RXhjZXB0aW9uOwASTGphdmEvbGFu",
            "Zy9PYmplY3Q7ABJMamF2YS9sYW5nL1N0cmluZzsAGUxqYXZhL2xhbmcvU3RyaW5nQnVpbGRlcjsAEkxqYXZhL2xhbmcvU3lzdGVt",
            "OwASTGphdmEvbGFuZy9UaHJlYWQ7ABVMamF2YS9sYW5nL1Rocm93YWJsZTsAGkxqYXZhL2xhbmcvcmVmbGVjdC9NZXRob2Q7ABpM",
            "amF2YS9uaW8vY2hhcnNldC9DaGFyc2V0OwAjTGphdmEvbmlvL2NoYXJzZXQvU3RhbmRhcmRDaGFyc2V0czsACk1PREVfQVNZTkMA",
            "FFBkc2hJbnB1dERhZW1vbi5qYXZhAARUWVBFAAVVVEZfOAAnVW5hYmxlIHRvIHJlc29sdmUgSW5wdXRNYW5hZ2VyIGluamVjdG9y",
            "AAFWAAJWSQACVkoAC1ZKSklJSUlJSUlJAAJWTAAEVkxGRgAHVkxGRkZGSQADVkxJAAdWTEpKSUZGAANWTEwAAVoAAlpMABJbTGph",
            "dmEvbGFuZy9DbGFzczsAE1tMamF2YS9sYW5nL09iamVjdDsAE1tMamF2YS9sYW5nL1N0cmluZzsAA1xzKwALYWNjZXNzRmxhZ3MA",
            "KWFuZHJvaWQuaGFyZHdhcmUuaW5wdXQuSUlucHV0TWFuYWdlciRTdHViACNhbmRyb2lkLmhhcmR3YXJlLmlucHV0LklucHV0TWFu",
            "YWdlcgApYW5kcm9pZC5oYXJkd2FyZS5pbnB1dC5JbnB1dE1hbmFnZXJHbG9iYWwAEmFuZHJvaWQub3MuSUJpbmRlcgAZYW5kcm9p",
            "ZC5vcy5TZXJ2aWNlTWFuYWdlcgAGYXBwZW5kAAthc0ludGVyZmFjZQAGZXF1YWxzAAVmbHVzaAAHZm9yTmFtZQAIZ2V0Q2F1c2UA",
            "CGdldENsYXNzAAtnZXRJbnN0YW5jZQAKZ2V0TWVzc2FnZQAJZ2V0TWV0aG9kAApnZXRTZXJ2aWNlAA1nZXRTaW1wbGVOYW1lAAJp",
            "bgAGaW5qZWN0ABBpbmplY3RJbnB1dEV2ZW50AAlpbmplY3RLZXkADGluamVjdE1vdGlvbgALaW5qZWN0U3dpcGUACWluamVjdFRh",
            "cAAFaW5wdXQABmludm9rZQAHaXNFbXB0eQABawAEbWFpbgADbWF4AAZtZXRob2QAA21pbgAEbmFtZQAGb2J0YWluAANvdXQAAXAA",
            "CnBhcnNlRmxvYXQACHBhcnNlSW50AAlwYXJzZUxvbmcAB3ByZXBhcmUAB3ByaW50bG4AAXEACHJlYWRMaW5lAAdyZWN5Y2xlAAdy",
            "ZXBsYWNlAA9yZXNvbHZlSW5qZWN0b3IAAXMACXNhZmVFcnJvcgAJc2V0U291cmNlAAVzbGVlcAAFc3BsaXQAAXQABnRhcmdldAAI",
            "dG9TdHJpbmcABHRyaW0ADHVwdGltZU1pbGxpcwAFdmFsdWUAB3ZhbHVlT2YAngF+fkQ4eyJiYWNrZW5kIjoiZGV4IiwiY29tcGls",
            "YXRpb24tbW9kZSI6InJlbGVhc2UiLCJoYXMtY2hlY2tzdW1zIjpmYWxzZSwibWluLWFwaSI6MjEsInNoYS0xIjoiYWJhYWI0Njli",
            "NWViZDRkZDJiYjkxYmEwZWQ2ZjQ1Mjc3ZmFhZTRjYSIsInZlcnNpb24iOiI4LjYuMi1kZXYifQACDgGIARwBGBUCCwGIARgFAgwC",
            "TwQacBcPAg0BiAEcARgEAAIBAQAQARAAgIAE5A0BAIQOAQAIAAIaAoGABPgSAQqQEwEKgBQBCtQUAQrYFgEJlBcBCsAOAQrsEQEA",
            "AACoFwAAAgAAALEXAAC4FwAAAQAAAMEXAAAMGAAAAAAAAAEAAAAAAAAAAQAAAAQYAAAYGAAAAAAAAAUAAAAAAAAAAwAAAAQYAAAE",
            "AAAABBgAAAUAAAAEGAAABgAAAAQYAAAIAAAABBgAABAAAAAAAAAAAQAAAAAAAAABAAAAiwAAAHAAAAACAAAAKgAAAJwCAAADAAAA",
            "JAAAAEQDAAAEAAAABwAAAPQEAAAFAAAALwAAACwFAAAGAAAAAgAAAKQGAAABIAAACgAAAOQGAAADIAAACgAAAFsOAAABEAAAFQAA",
            "APwOAAACIAAAiwAAAM4PAAAEIAAABAAAAKgXAAAAIAAAAgAAAMoXAAADEAAAAwAAAAQYAAAGIAAAAgAAACAYAAAAEAAAAQAAAHAY",
            "AAA=",
        ].joined()
        return Data(base64Encoded: b64) ?? Data()
    }()

    public static func formatKeyCommand(seq: UInt64, keyCode: Int) -> String {
        "k \(seq) \(keyCode)"
    }

    public static func formatTapCommand(seq: UInt64, x: Int, y: Int) -> String {
        "t \(seq) \(x) \(y)"
    }

    public static func formatSwipeCommand(
        seq: UInt64, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int
    ) -> String {
        let clamped = min(max(durationMs, 40), 2000)
        return "s \(seq) \(x1) \(y1) \(x2) \(y2) \(clamped)"
    }

    public static func formatPingCommand(seq: UInt64) -> String {
        "p \(seq)"
    }

    static var checkOrLaunchShellCommand: String {
        "p='\(remoteDexPath)'; if [ -f \"$p\" ] && [ \"$(wc -c < \"$p\" 2>/dev/null | tr -d ' ')\" = \"\(dexByteCount)\" ] && [ \"$(sha256sum \"$p\" 2>/dev/null | cut -d' ' -f1)\" = \"\(dexSha256)\" ]; then CLASSPATH=\"$p\" exec app_process / \(daemonClassName); else echo @NEED_DEX; fi"
    }

    static var installDexShellCommand: String {
        "p='\(remoteDexPath)'; rm -f \"$p\" && cat > \"$p\" && chmod 444 \"$p\""
    }

    static var directLaunchShellCommand: String {
        "CLASSPATH='\(remoteDexPath)' exec app_process / \(daemonClassName)"
    }
}

/// Independent persistent interactive ADB fast-input channel for TV Remote.
///
/// Keeps a single `PdshInputDaemon` `app_process` alive over `shell,v2,raw:` with `TCP_NODELAY`,
/// supporting async warm-up, 5-minute idle auto-close, 60-second failure backoff, single-retry on
/// stale sockets, and seamless fallback to `/system/bin/input` whenever unavailable.
public actor TVADBInputChannel {
    private static let idleTimeoutSeconds: TimeInterval = 300
    private static let failureBackoffSeconds: TimeInterval = 60

    private final class InteractiveSession {
        let endpoint: ADBEndpoint
        let transport: any ADBTransport
        let localId: UInt32
        let remoteId: UInt32
        var closed = false
        private var pending = Data()
        private var stdoutBuffer = ""

        init(endpoint: ADBEndpoint, transport: any ADBTransport, localId: UInt32, remoteId: UInt32) {
            self.endpoint = endpoint
            self.transport = transport
            self.localId = localId
            self.remoteId = remoteId
        }

        func awaitReady(timeout: TimeInterval) async throws -> Bool {
            let line = try await readUntilLine(timeout: timeout, requireOkay: false) { line in
                line == "@READY" || line == "@NEED_DEX" || line.hasPrefix("@FAIL")
            }
            if line == "@READY" { return true }
            if line == "@NEED_DEX" { return false }
            throw ADBFailure("TV fast input daemon failed to start: \(line)")
        }

        func exchange(commandLine: String, seq: UInt64, timeout: TimeInterval) async throws {
            guard !closed else { throw ADBFailure("Interactive input channel closed") }
            let bytes = Data((commandLine + "\n").utf8)
            var frame = Data([0])
            frame.appendLE(UInt32(bytes.count))
            frame.append(bytes)
            try await transport.write(ADBPacket(command: ADBPacket.write, arg0: localId, arg1: remoteId, payload: frame).encoded)

            let prefix = "@\(seq) "
            let line = try await readUntilLine(timeout: timeout, requireOkay: true) { $0.hasPrefix(prefix) }
            let body = String(line.dropFirst(prefix.count))
            if body.hasPrefix("ERR") {
                throw ADBFailure("TV fast input error: \(body)")
            }
        }

        func close(graceful: Bool) async {
            if closed { return }
            closed = true
            if graceful {
                let quitBytes = Data("q\n".utf8)
                var frame = Data([0])
                frame.appendLE(UInt32(quitBytes.count))
                frame.append(quitBytes)
                try? await transport.write(ADBPacket(command: ADBPacket.write, arg0: localId, arg1: remoteId, payload: frame).encoded)
                try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: localId, arg1: remoteId).encoded)
            }
            transport.close()
        }

        private func readUntilLine(
            timeout: TimeInterval,
            requireOkay: Bool,
            match: (String) -> Bool
        ) async throws -> String {
            var gotOkay = !requireOkay
            var matchedLine: String? = extractMatchedLine(match)
            if gotOkay, let matchedLine { return matchedLine }

            let timer = Task { [transport] in
                do {
                    try await Task.sleep(nanoseconds: UInt64(max(0.1, timeout) * 1_000_000_000))
                    transport.close()
                } catch {}
            }
            defer { timer.cancel() }

            while true {
                try Task.checkCancellation()
                let packet = try await ADBPacket.read(from: transport)
                if packet.arg1 != localId {
                    if packet.command == ADBPacket.write {
                        try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: packet.arg1, arg1: packet.arg0).encoded)
                    }
                    continue
                }
                switch packet.command {
                case ADBPacket.okay:
                    gotOkay = true
                    if let matchedLine { return matchedLine }
                case ADBPacket.write:
                    try await transport.write(ADBPacket(command: ADBPacket.okay, arg0: localId, arg1: remoteId).encoded)
                    try appendShellV2(packet.payload)
                    if matchedLine == nil, let found = extractMatchedLine(match) {
                        matchedLine = found
                    }
                    if gotOkay, let matchedLine { return matchedLine }
                case ADBPacket.close:
                    closed = true
                    try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: localId, arg1: remoteId).encoded)
                    if let found = matchedLine ?? extractMatchedLine(match) {
                        return found
                    }
                    throw ADBFailure("TV fast input daemon closed unexpectedly")
                default:
                    throw ADBFailure("Unexpected ADB packet on fast input stream", kind: .protocolViolation)
                }
            }
        }

        private func appendShellV2(_ bytes: Data) throws {
            pending.append(bytes)
            while pending.count >= 5 {
                let size = Int(pending.le32(1))
                guard size <= 65536 else {
                    throw ADBFailure("Fast input daemon frame exceeds limit", kind: .protocolViolation)
                }
                guard pending.count >= size + 5 else { return }
                let kind = pending[pending.startIndex]
                let payload = Data(pending.dropFirst(5).prefix(size))
                pending = Data(pending.dropFirst(size + 5))
                switch kind {
                case 1: // stdout
                    stdoutBuffer.append(String(decoding: payload, as: UTF8.self))
                    if stdoutBuffer.count > 16384 {
                        stdoutBuffer = String(stdoutBuffer.suffix(4096))
                    }
                case 2: // stderr (ignored for line protocol)
                    break
                case 3: // exit
                    closed = true
                default:
                    throw ADBFailure("Unexpected shell_v2 frame kind on fast input stream", kind: .protocolViolation)
                }
            }
        }

        private func extractMatchedLine(_ match: (String) -> Bool) -> String? {
            while let nl = stdoutBuffer.firstIndex(of: "\n") {
                let raw = String(stdoutBuffer[..<nl])
                stdoutBuffer.removeSubrange(...nl)
                let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                if match(trimmed) { return trimmed }
            }
            return nil
        }
    }

    private let transportFactory: @Sendable (ADBEndpoint) -> any ADBTransport
    private let identityProvider: @Sendable () throws -> ADBIdentity

    private var session: InteractiveSession?
    private var nextSeq: UInt64 = 1
    private var disabledUntilUptime: TimeInterval = 0
    private var idleCloseTask: Task<Void, Never>?
    private var warmUpTask: Task<Void, Never>?

    public init() {
        self.transportFactory = { ADBTCPTransport(host: $0.host, port: $0.port) }
        self.identityProvider = { try ADBIdentity.loadOrCreate() }
    }

    init(
        transportFactory: @escaping @Sendable (ADBEndpoint) -> any ADBTransport,
        identityProvider: @escaping @Sendable () throws -> ADBIdentity
    ) {
        self.transportFactory = transportFactory
        self.identityProvider = identityProvider
    }

    public var isReady: Bool {
        session != nil && !(session?.closed ?? true)
    }

    public func reset(endpoint: ADBEndpoint? = nil) async {
        warmUpTask?.cancel()
        warmUpTask = nil
        disabledUntilUptime = 0
        if let active = session {
            if endpoint == nil || active.endpoint != endpoint {
                await closeSession(graceful: true)
            }
        }
    }

    public func close() async {
        warmUpTask?.cancel()
        warmUpTask = nil
        idleCloseTask?.cancel()
        idleCloseTask = nil
        await closeSession(graceful: true)
    }

    public func warmUp(endpoint: ADBEndpoint) {
        let now = ProcessInfo.processInfo.systemUptime
        if now < disabledUntilUptime { return }
        if let active = session, !active.closed, active.endpoint == endpoint { return }
        warmUpTask?.cancel()
        warmUpTask = Task { [weak self] in
            guard let self else { return }
            _ = try? await self.ensureSession(endpoint: endpoint)
        }
    }

    public func sendKey(endpoint: ADBEndpoint, keyCode: Int, timeout: TimeInterval = 2.5) async -> Bool {
        await sendCommand(endpoint: endpoint, timeout: timeout) { seq in
            TVADBInputDaemon.formatKeyCommand(seq: seq, keyCode: keyCode)
        }
    }

    public func sendTap(endpoint: ADBEndpoint, x: Int, y: Int, timeout: TimeInterval = 2.5) async -> Bool {
        await sendCommand(endpoint: endpoint, timeout: timeout) { seq in
            TVADBInputDaemon.formatTapCommand(seq: seq, x: x, y: y)
        }
    }

    public func sendSwipe(
        endpoint: ADBEndpoint,
        x1: Int, y1: Int, x2: Int, y2: Int,
        durationMs: Int,
        timeout: TimeInterval? = nil
    ) async -> Bool {
        let dur = min(max(durationMs, 40), 2000)
        let effectiveTimeout = timeout ?? (TimeInterval(dur) / 1000.0 + 2.5)
        return await sendCommand(endpoint: endpoint, timeout: effectiveTimeout) { seq in
            TVADBInputDaemon.formatSwipeCommand(seq: seq, x1: x1, y1: y1, x2: x2, y2: y2, durationMs: dur)
        }
    }

    private func sendCommand(
        endpoint: ADBEndpoint,
        timeout: TimeInterval,
        build: (UInt64) -> String
    ) async -> Bool {
        let now = ProcessInfo.processInfo.systemUptime
        if now < disabledUntilUptime { return false }

        for attempt in 0..<2 {
            let active: InteractiveSession
            do {
                active = try await ensureSession(endpoint: endpoint)
            } catch {
                return false
            }
            let seq = nextSeq
            nextSeq &+= 1
            do {
                try await active.exchange(commandLine: build(seq), seq: seq, timeout: timeout)
                scheduleIdleClose()
                return true
            } catch {
                #if DEBUG
                ADBTelemetry.record("tv_remote.fast_input_retry", fields: [
                    "endpoint": "\(endpoint.host):\(endpoint.port)",
                    "attempt": attempt + 1,
                    "error": ADBTelemetry.preview(error.localizedDescription),
                ])
                #endif
                await closeSession(graceful: false)
            }
        }
        return false
    }

    private func ensureSession(endpoint: ADBEndpoint) async throws -> InteractiveSession {
        if let active = session, !active.closed, active.endpoint == endpoint {
            return active
        }
        await closeSession(graceful: true)

        let identity = try identityProvider()
        let transport = transportFactory(endpoint)
        let startupTimer = Task {
            do {
                try await Task.sleep(nanoseconds: 8_000_000_000)
                transport.close()
            } catch {}
        }
        defer { startupTimer.cancel() }

        do {
            try await transport.start()
            try await performHandshake(transport: transport, identity: identity)

            var localId: UInt32 = 1
            let remote1 = try await openShellStream(
                transport: transport, localId: localId, command: TVADBInputDaemon.checkOrLaunchShellCommand
            )
            let candidate = InteractiveSession(endpoint: endpoint, transport: transport, localId: localId, remoteId: remote1)
            let ready = try await candidate.awaitReady(timeout: 6.0)
            if ready {
                session = candidate
                scheduleIdleClose()
                #if DEBUG
                ADBTelemetry.record("tv_remote.fast_input_ready", fields: [
                    "endpoint": "\(endpoint.host):\(endpoint.port)",
                    "deployed_dex": false,
                ])
                #endif
                return candidate
            }

            // Drain close on stream 1, then upload DEX on stream 2 and launch daemon on stream 3.
            try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: localId, arg1: remote1).encoded)
            try await drainUntilClose(transport: transport, localId: localId, remoteId: remote1)

            localId += 1
            try await uploadDexStream(transport: transport, localId: localId, dexBytes: TVADBInputDaemon.dexBytes)

            localId += 1
            let remote3 = try await openShellStream(
                transport: transport, localId: localId, command: TVADBInputDaemon.directLaunchShellCommand
            )
            let deployed = InteractiveSession(endpoint: endpoint, transport: transport, localId: localId, remoteId: remote3)
            let deployedReady = try await deployed.awaitReady(timeout: 6.0)
            guard deployedReady else {
                throw ADBFailure("TV fast input daemon did not report @READY after DEX deploy")
            }
            session = deployed
            scheduleIdleClose()
            #if DEBUG
            ADBTelemetry.record("tv_remote.fast_input_ready", fields: [
                "endpoint": "\(endpoint.host):\(endpoint.port)",
                "deployed_dex": true,
            ])
            #endif
            return deployed
        } catch {
            transport.close()
            disabledUntilUptime = ProcessInfo.processInfo.systemUptime + Self.failureBackoffSeconds
            #if DEBUG
            ADBTelemetry.record("tv_remote.fast_input_unavailable", fields: [
                "endpoint": "\(endpoint.host):\(endpoint.port)",
                "error": ADBTelemetry.preview(error.localizedDescription),
            ])
            #endif
            throw error
        }
    }

    private func performHandshake(transport: any ADBTransport, identity: ADBIdentity) async throws {
        try await transport.write(ADBPacket(
            command: ADBPacket.connect,
            arg0: 0x01000000,
            arg1: 4096,
            payload: Data("host::features=shell_v2;\0".utf8)
        ).encoded)
        var authStep = 0
        while true {
            let packet: ADBPacket
            do {
                packet = try await ADBPacket.read(from: transport)
            } catch let failure as ADBFailure where authStep > 0 && failure.kind == .unreachable && !Task.isCancelled {
                throw ADBFailure(failure.message, kind: .unauthorized)
            }
            if packet.command == ADBPacket.connect {
                let banner = String(decoding: packet.payload, as: UTF8.self)
                let features = banner.components(separatedBy: "features=").dropFirst().first?
                    .split(whereSeparator: { $0 == ";" || $0 == "\0" }).first?
                    .split(separator: ",") ?? []
                guard features.contains("shell_v2") else {
                    throw ADBFailure("Android does not advertise shell_v2", kind: .protocolViolation)
                }
                guard packet.arg1 >= 4096 else {
                    throw ADBFailure("Unsupported ADB packet limit", kind: .protocolViolation)
                }
                return
            }
            if packet.command == ADBPacket.tls {
                throw ADBFailure("TLS wireless-debugging ports are not supported")
            }
            guard packet.command == ADBPacket.auth, packet.arg0 == 1, authStep < 2 else {
                throw ADBFailure("ADB authorization refused", kind: .unauthorized)
            }
            let payload = authStep == 0 ? try identity.sign(packet.payload) : try identity.publicKey()
            try await transport.write(ADBPacket(command: ADBPacket.auth, arg0: authStep == 0 ? 2 : 3, payload: payload).encoded)
            authStep += 1
        }
    }

    private func openShellStream(transport: any ADBTransport, localId: UInt32, command: String) async throws -> UInt32 {
        try await transport.write(ADBPacket(
            command: ADBPacket.open,
            arg0: localId,
            payload: Data(("shell,v2,raw:" + command + "\0").utf8)
        ).encoded)
        while true {
            let pkt = try await ADBPacket.read(from: transport)
            if pkt.arg1 != localId {
                if pkt.command == ADBPacket.write {
                    try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: pkt.arg1, arg1: pkt.arg0).encoded)
                }
                continue
            }
            guard pkt.command == ADBPacket.okay, pkt.arg0 != 0 else {
                throw ADBFailure("Android refused fast input shell service")
            }
            return pkt.arg0
        }
    }

    private func drainUntilClose(transport: any ADBTransport, localId: UInt32, remoteId: UInt32) async throws {
        while true {
            let pkt = try await ADBPacket.read(from: transport)
            if pkt.arg1 != localId { continue }
            if pkt.command == ADBPacket.write {
                try await transport.write(ADBPacket(command: ADBPacket.okay, arg0: localId, arg1: remoteId).encoded)
            } else if pkt.command == ADBPacket.close {
                try? await transport.write(ADBPacket(command: ADBPacket.close, arg0: localId, arg1: remoteId).encoded)
                return
            }
        }
    }

    private func uploadDexStream(transport: any ADBTransport, localId: UInt32, dexBytes: Data) async throws {
        let remoteId = try await openShellStream(
            transport: transport, localId: localId, command: TVADBInputDaemon.installDexShellCommand
        )
        var offset = 0
        var inputClosed = false
        func sendNextChunk() async throws {
            var frame: Data
            if offset < dexBytes.count {
                let count = min(4091, dexBytes.count - offset)
                frame = Data([0])
                frame.appendLE(UInt32(count))
                let start = dexBytes.startIndex + offset
                frame.append(dexBytes.subdata(in: start..<(start + count)))
                offset += count
            } else {
                frame = Data([4])
                frame.appendLE(0)
                inputClosed = true
            }
            try await transport.write(ADBPacket(command: ADBPacket.write, arg0: localId, arg1: remoteId, payload: frame).encoded)
        }
        try await sendNextChunk()
        var decoder = ADBShellDecoder(limit: 65536)
        while true {
            let pkt = try await ADBPacket.read(from: transport)
            if pkt.arg1 != localId { continue }
            switch pkt.command {
            case ADBPacket.write:
                try decoder.append(pkt.payload)
                try await transport.write(ADBPacket(command: ADBPacket.okay, arg0: localId, arg1: remoteId).encoded)
            case ADBPacket.okay:
                if !inputClosed && !decoder.exited {
                    try await sendNextChunk()
                }
            case ADBPacket.close:
                try await transport.write(ADBPacket(command: ADBPacket.close, arg0: localId, arg1: remoteId).encoded)
                let res = try decoder.finish()
                guard res.exitCode == 0, offset == dexBytes.count else {
                    throw ADBFailure("Failed to deploy fast input daemon DEX (exit=\(res.exitCode))")
                }
                return
            default:
                throw ADBFailure("Unexpected ADB packet during DEX deploy", kind: .protocolViolation)
            }
        }
    }

    private func scheduleIdleClose() {
        idleCloseTask?.cancel()
        let timeoutNs = UInt64(Self.idleTimeoutSeconds * 1_000_000_000)
        idleCloseTask = Task { [weak self] in
            do {
                try await Task.sleep(nanoseconds: timeoutNs)
            } catch {
                return
            }
            await self?.closeSession(graceful: true)
        }
    }

    private func closeSession(graceful: Bool) async {
        if let active = session {
            session = nil
            await active.close(graceful: graceful)
        }
    }
}
