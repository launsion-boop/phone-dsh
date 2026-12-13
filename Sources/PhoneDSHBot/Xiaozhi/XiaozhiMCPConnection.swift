// SPDX-License-Identifier: MIT

import Foundation

/// The WebSocket the connection drives. The App supplies a URLSession one;
/// tests supply a scripted fake.
public protocol XiaozhiWebSocket: AnyObject, Sendable {
    /// Completes once the handshake succeeded (the first ping came back).
    func open() async throws
    /// The next text frame. Throws when the socket closes.
    func receive() async throws -> String
    func send(_ text: String) async throws
    func ping() async throws
    func close()
}

public enum XiaozhiWebSocketError: Error, Equatable, Sendable {
    /// The access point answered the handshake with an HTTP status (401/403
    /// usually means the address expired or was regenerated).
    case rejected(status: Int)
    case closed
}

public enum XiaozhiConnectionFailure: Equatable, Sendable {
    case rejected(status: Int)
    case network(String)
    case closed
}

public enum XiaozhiConnectionStatus: Equatable, Sendable {
    case off
    case connecting
    case online(since: Date)
    case waiting(retryAt: Date, failure: XiaozhiConnectionFailure)
}

/// Keeps one outbound connection to the access point alive: dial, answer
/// requests, ping every ``pingInterval``, and on any failure wait with
/// exponential backoff (``initialBackoff`` doubling up to ``maxBackoff``)
/// before dialling again. A connection that stayed up for ``stableAfter``
/// resets the backoff. Requests are answered concurrently so a slow tool never
/// holds up a ping or another request.
public actor XiaozhiMCPConnection {
    public typealias SocketFactory = @Sendable (URL) -> any XiaozhiWebSocket
    public typealias Sleeper = @Sendable (TimeInterval) async throws -> Void

    public static let initialBackoff: TimeInterval = 1
    public static let maxBackoff: TimeInterval = 60
    public static let rejectedBackoff: TimeInterval = 300
    public static let stableAfter: TimeInterval = 60
    public static let pingInterval: TimeInterval = 25

    private let endpoint: XiaozhiMCPEndpoint
    private let server: XiaozhiMCPServer
    private let makeSocket: SocketFactory
    private let onStatus: @Sendable (XiaozhiConnectionStatus) -> Void
    private let now: @Sendable () -> Date
    private let sleep: Sleeper

    private var loop: Task<Void, Never>?
    private var waitTask: Task<Void, Error>?
    private var socket: (any XiaozhiWebSocket)?
    /// Bumped by every start/stop so a loop that was stopped can never
    /// publish over a newer one.
    private var generation = 0
    private var backoff = XiaozhiMCPConnection.initialBackoff
    public private(set) var status: XiaozhiConnectionStatus = .off

    public init(endpoint: XiaozhiMCPEndpoint,
                server: XiaozhiMCPServer,
                makeSocket: @escaping SocketFactory,
                onStatus: @escaping @Sendable (XiaozhiConnectionStatus) -> Void,
                now: @escaping @Sendable () -> Date = { Date() },
                sleep: @escaping Sleeper = { try await Task.sleep(nanoseconds: UInt64($0 * 1_000_000_000)) }) {
        self.endpoint = endpoint
        self.server = server
        self.makeSocket = makeSocket
        self.onStatus = onStatus
        self.now = now
        self.sleep = sleep
    }

    public func start() {
        guard loop == nil else { return }
        generation += 1
        backoff = Self.initialBackoff
        let current = generation
        loop = Task { await self.run(generation: current) }
    }

    public func stop() {
        generation += 1
        loop?.cancel()
        loop = nil
        waitTask?.cancel()
        waitTask = nil
        socket?.close()
        socket = nil
        status = .off
        onStatus(.off)
    }

    /// Skips the current backoff wait, e.g. when the App returns to the
    /// foreground after iOS suspended it and the socket died.
    public func retryNow() {
        guard case .waiting = status else { return }
        backoff = Self.initialBackoff
        waitTask?.cancel()
    }

    private func publish(_ status: XiaozhiConnectionStatus, generation: Int) {
        guard generation == self.generation else { return }
        self.status = status
        onStatus(status)
    }

    private func run(generation: Int) async {
        func publish(_ status: XiaozhiConnectionStatus) { self.publish(status, generation: generation) }
        while !Task.isCancelled, generation == self.generation {
            publish(.connecting)
            let socket = makeSocket(endpoint.url)
            self.socket = socket
            var onlineSince: Date?
            let failure: XiaozhiConnectionFailure
            do {
                try await socket.open()
                let since = now()
                onlineSince = since
                publish(.online(since: since))
                try await serve(socket)
                failure = .closed
            } catch is CancellationError {
                socket.close()
                return
            } catch let error as XiaozhiWebSocketError {
                switch error {
                case .rejected(let status): failure = .rejected(status: status)
                case .closed: failure = .closed
                }
            } catch {
                failure = .network(String(describing: error).prefix(160).description)
            }
            socket.close()
            if self.socket === socket { self.socket = nil }
            if Task.isCancelled || generation != self.generation { return }

            if let onlineSince, now().timeIntervalSince(onlineSince) >= Self.stableAfter {
                backoff = Self.initialBackoff
            }
            var delay = backoff
            if case .rejected = failure { delay = max(delay, Self.rejectedBackoff) }
            backoff = min(backoff * 2, Self.maxBackoff)
            publish(.waiting(retryAt: now().addingTimeInterval(delay), failure: failure))
            let wait = Task { [sleep] in try await sleep(delay) }
            waitTask = wait
            _ = try? await wait.value
            waitTask = nil
        }
    }

    private func serve(_ socket: any XiaozhiWebSocket) async throws {
        let server = self.server
        let pingInterval = Self.pingInterval
        let sleep = self.sleep
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask {
                while true {
                    try await sleep(pingInterval)
                    try await socket.ping()
                }
            }
            group.addTask {
                try await withThrowingTaskGroup(of: Void.self) { requests in
                    while true {
                        let frame = try await socket.receive()
                        requests.addTask {
                            if let reply = await server.handle(frame) {
                                try? await socket.send(reply)
                            }
                        }
                    }
                }
            }
            // Either child ending means the socket is gone.
            _ = try await group.next()
            group.cancelAll()
            throw XiaozhiWebSocketError.closed
        }
    }
}
