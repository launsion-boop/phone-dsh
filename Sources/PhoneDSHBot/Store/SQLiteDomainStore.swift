// SPDX-License-Identifier: MIT

import CryptoKit
import Foundation
import SQLite3

public enum SQLiteDomainStoreError: Error, Sendable, Equatable {
    case closed
    case invalidConfiguration(String)
    case invalidCursor(String)
    case commitGap(expected: Int, actual: Int)
    case corrupted(String)
    case schemaTooNew(Int)
    case sqlite(String)
    case unknownEffect(String)
    case staleLease(String)
    case invalidTransition(String)
    case simulatedCrash(String)
}

enum SQLiteValue: Sendable, Equatable {
    case null
    case integer(Int64)
    case real(Double)
    case text(String)
    case blob(Data)

    var text: String? {
        if case let .text(value) = self { return value }
        return nil
    }

    var integer: Int64? {
        if case let .integer(value) = self { return value }
        return nil
    }

    var blob: Data? {
        if case let .blob(value) = self { return value }
        return nil
    }

    var bool: Bool? {
        integer.map { $0 != 0 }
    }
}

private let sqliteTransient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

final class SQLiteDatabase: @unchecked Sendable {
    let fileURL: URL
    private var handle: OpaquePointer?
    /// Prepared statements keyed by their SQL text. Preparing on every call was
    /// measurable on the Bot hot path; the actor serialises all use, so one
    /// statement per SQL string is safe. A statement is reset and its bindings
    /// cleared before every use.
    private var statements: [String: OpaquePointer] = [:]
    private var statementPrepareCount = 0
    private var statementCacheHits = 0
    /// File protection is applied once per path (database/WAL/SHM). It is not
    /// part of the commit path: a COMMIT must not pay three setAttributes
    /// calls.
    private var attributedPaths: Set<String> = []
    private var attributeApplyCount = 0
    private var quickCheckCount = 0

    init(fileURL: URL) throws {
        self.fileURL = fileURL
        let manager = FileManager.default
        let directory = fileURL.deletingLastPathComponent()
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        try manager.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
        try? manager.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: directory.path)

        var opened: OpaquePointer?
        let result = sqlite3_open_v2(
            fileURL.path, &opened,
            SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
        guard result == SQLITE_OK, let opened else {
            let detail = opened.flatMap { sqlite3_errmsg($0) }.map { String(cString: $0) } ?? "SQLite open failed"
            if let opened { sqlite3_close_v2(opened) }
            throw SQLiteDomainStoreError.sqlite(detail)
        }
        handle = opened
        sqlite3_busy_timeout(opened, 5_000)

        do {
            try applyFileAttributesIfNeeded()
            let journal = try query("PRAGMA journal_mode=WAL")
            guard journal.first?["journal_mode"]?.text?.lowercased() == "wal" else {
                throw SQLiteDomainStoreError.sqlite("unable to enable SQLite WAL")
            }
            _ = try query("PRAGMA synchronous=FULL")
            _ = try query("PRAGMA foreign_keys=ON")
            // Freed cells (including an erased payload) are zeroed instead of
            // merely unlinked from the B-tree. Erasure additionally checkpoints
            // and VACUUMs, but secure_delete is the first line of defence.
            _ = try query("PRAGMA secure_delete=ON")
            let version = try query("PRAGMA user_version").first?["user_version"]?.integer ?? 0
            guard version <= Self.schemaVersion else {
                throw SQLiteDomainStoreError.schemaTooNew(Int(version))
            }
            if version > 0, version < 3 {
                try migrateToV3()
            }
            try migrateToV4(ifNeeded: version)
            try execute(Self.schemaSQL)
            if version == 0 {
                _ = try query("PRAGMA user_version=\(Self.schemaVersion)")
            }
            _ = try query("PRAGMA foreign_keys=ON")
            // One quick_check per open, after migration. The event-by-event
            // verification lives in SQLiteDomainStore and is incremental.
            quickCheckCount += 1
            let check = try query("PRAGMA quick_check")
            guard check.count == 1, check[0]["quick_check"]?.text?.lowercased() == "ok" else {
                throw SQLiteDomainStoreError.corrupted(
                    check.first?["quick_check"]?.text ?? "quick_check failed")
            }
            try applyFileAttributesIfNeeded()
        } catch {
            finalizeStatements()
            sqlite3_close_v2(opened)
            handle = nil
            throw error
        }
    }

    deinit {
        finalizeStatements()
        if let handle { sqlite3_close_v2(handle) }
    }

    var isOpen: Bool { handle != nil }
    var preparedStatementPrepareCount: Int { statementPrepareCount }
    var preparedStatementCacheHits: Int { statementCacheHits }
    var cachedPreparedStatementCount: Int { statements.count }
    var fileAttributeApplyCount: Int { attributeApplyCount }
    var performedQuickCheckCount: Int { quickCheckCount }

    func close() throws {
        guard let handle else { return }
        finalizeStatements()
        let result = sqlite3_close_v2(handle)
        guard result == SQLITE_OK else {
            throw Self.error(handle: handle, result: result)
        }
        self.handle = nil
    }

    private func finalizeStatements() {
        for statement in statements.values {
            sqlite3_finalize(statement)
        }
        statements.removeAll()
    }

    private func preparedStatement(_ sql: String) throws -> OpaquePointer {
        guard let handle else { throw SQLiteDomainStoreError.closed }
        if let cached = statements[sql] {
            statementCacheHits += 1
            sqlite3_reset(cached)
            sqlite3_clear_bindings(cached)
            return cached
        }
        var statement: OpaquePointer?
        let prepared = sqlite3_prepare_v2(handle, sql, -1, &statement, nil)
        guard prepared == SQLITE_OK, let statement else {
            throw Self.error(handle: handle, result: prepared)
        }
        statements[sql] = statement
        statementPrepareCount += 1
        return statement
    }

    func execute(_ sql: String, bindings: [SQLiteValue] = []) throws {
        guard let handle else { throw SQLiteDomainStoreError.closed }
        if bindings.isEmpty {
            var error: UnsafeMutablePointer<Int8>?
            let result = sqlite3_exec(handle, sql, nil, nil, &error)
            let message = error.map { String(cString: $0) }
            sqlite3_free(error)
            guard result == SQLITE_OK else {
                throw Self.error(handle: handle, result: result, fallback: message)
            }
            return
        }
        let statement = try preparedStatement(sql)
        try Self.bind(bindings, to: statement, handle: handle)
        let result = sqlite3_step(statement)
        sqlite3_reset(statement)
        guard result == SQLITE_DONE else { throw Self.error(handle: handle, result: result) }
    }

    @discardableResult
    func executeReturningChanges(_ sql: String, bindings: [SQLiteValue] = []) throws -> Int {
        try execute(sql, bindings: bindings)
        guard let handle else { throw SQLiteDomainStoreError.closed }
        return Int(sqlite3_changes(handle))
    }

    func query(_ sql: String, bindings: [SQLiteValue] = []) throws -> [[String: SQLiteValue]] {
        guard let handle else { throw SQLiteDomainStoreError.closed }
        let statement = try preparedStatement(sql)
        try Self.bind(bindings, to: statement, handle: handle)
        var rows: [[String: SQLiteValue]] = []
        while true {
            let result = sqlite3_step(statement)
            if result == SQLITE_DONE {
                sqlite3_reset(statement)
                return rows
            }
            guard result == SQLITE_ROW else {
                sqlite3_reset(statement)
                throw Self.error(handle: handle, result: result)
            }
            var row: [String: SQLiteValue] = [:]
            for index in 0..<sqlite3_column_count(statement) {
                let name = sqlite3_column_name(statement, index).map { String(cString: $0) } ?? "column\(index)"
                row[name] = Self.value(statement: statement, index: index)
            }
            rows.append(row)
        }
    }

    /// Applies the private file protection once per path. New WAL/SHM files
    /// are picked up on the first commit after SQLite creates them; later
    /// commits do not repeat the syscalls.
    func applyFileAttributesIfNeeded() throws {
        let manager = FileManager.default
        let candidates = [
            fileURL,
            URL(fileURLWithPath: fileURL.path + "-wal"),
            URL(fileURLWithPath: fileURL.path + "-shm"),
        ]
        for candidate in candidates
        where manager.fileExists(atPath: candidate.path)
            && !attributedPaths.contains(candidate.path) {
            try manager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: candidate.path)
            try? manager.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: candidate.path)
            attributedPaths.insert(candidate.path)
            attributeApplyCount += 1
        }
    }

    static func applyFileAttributes(to fileURL: URL) throws {
        let manager = FileManager.default
        let candidates = [
            fileURL,
            URL(fileURLWithPath: fileURL.path + "-wal"),
            URL(fileURLWithPath: fileURL.path + "-shm"),
        ]
        for candidate in candidates where manager.fileExists(atPath: candidate.path) {
            try manager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: candidate.path)
            try? manager.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: candidate.path)
        }
    }

    private static func bind(_ values: [SQLiteValue], to statement: OpaquePointer, handle: OpaquePointer) throws {
        for (offset, value) in values.enumerated() {
            let index = Int32(offset + 1)
            let result: Int32
            switch value {
            case .null:
                result = sqlite3_bind_null(statement, index)
            case let .integer(value):
                result = sqlite3_bind_int64(statement, index, value)
            case let .real(value):
                result = sqlite3_bind_double(statement, index, value)
            case let .text(value):
                result = sqlite3_bind_text(statement, index, value, -1, sqliteTransient)
            case let .blob(value):
                result = value.withUnsafeBytes { bytes in
                    sqlite3_bind_blob(statement, index, bytes.baseAddress, Int32(value.count), sqliteTransient)
                }
            }
            guard result == SQLITE_OK else { throw error(handle: handle, result: result) }
        }
    }

    private static func value(statement: OpaquePointer, index: Int32) -> SQLiteValue {
        switch sqlite3_column_type(statement, index) {
        case SQLITE_NULL:
            return .null
        case SQLITE_INTEGER:
            return .integer(sqlite3_column_int64(statement, index))
        case SQLITE_FLOAT:
            return .real(sqlite3_column_double(statement, index))
        case SQLITE_BLOB:
            let count = Int(sqlite3_column_bytes(statement, index))
            let bytes = sqlite3_column_blob(statement, index)
            return .blob(bytes.map { Data(bytes: $0, count: count) } ?? Data())
        default:
            return .text(sqlite3_column_text(statement, index).map { String(cString: $0) } ?? "")
        }
    }

    private static func error(handle: OpaquePointer, result: Int32, fallback: String? = nil) -> SQLiteDomainStoreError {
        let detail = fallback ?? sqlite3_errmsg(handle).map { String(cString: $0) } ?? "SQLite \(result)"
        if result == SQLITE_CORRUPT || result == SQLITE_NOTADB {
            return .corrupted(detail)
        }
        return .sqlite(detail)
    }

    /// v1/v2 stored the whole `BotEvent` JSON in `bot_events.payload`. The v3
    /// split keeps all identity/routing metadata in `bot_event_headers` and
    /// only the `data` object in `bot_event_payloads`. The copy, the drop and
    /// the new `user_version` run in one transaction; a crash leaves the v2
    /// database untouched and a reopen retries the same migration.
    private func migrateToV3() throws {
        let objectType = try query(
            "SELECT type FROM sqlite_master WHERE name = 'bot_events'").first?["type"]?.text
        let hasHeaders = !(try query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'bot_event_headers'").isEmpty)
        if objectType == "view", hasHeaders {
            // A test/rollback fixture may only lower user_version on an
            // already-split database. The bytes are already in v3 tables, so
            // normalise the version and recreate any missing child table.
            try execute("BEGIN IMMEDIATE")
            do {
                let sequences = try query(
                    "SELECT commit_seq FROM bot_event_headers ORDER BY commit_seq ASC"
                ).map { row -> Int64 in
                    guard let sequence = row["commit_seq"]?.integer else {
                        throw SQLiteDomainStoreError.corrupted("v3 event row is incomplete")
                    }
                    return sequence
                }
                try Self.requireContiguousCommitSeq(sequences)
                try execute(Self.schemaSQL)
                _ = try query("PRAGMA user_version=3")
                try execute("COMMIT")
            } catch {
                try? execute("ROLLBACK")
                throw error
            }
            return
        }
        let oldEvents = try query(
            "SELECT commit_seq, event_id, event_type, payload FROM bot_events ORDER BY commit_seq ASC")
        let oldNonces: [[String: SQLiteValue]]
        if (try query("PRAGMA user_version").first?["user_version"]?.integer ?? 0) >= 2 {
            oldNonces = try query(
                "SELECT bot_id, nonce, event_id, created_commit_seq FROM bot_user_action_nonces")
        } else {
            oldNonces = []
        }
        // Dropping the old parent table would trip the nonce foreign key; the
        // migration recreates both child tables, so constraints are checked
        // again explicitly after the transaction.
        _ = try query("PRAGMA foreign_keys=OFF")
        do {
            try execute("BEGIN IMMEDIATE")
            // The contiguity check is part of the migration transaction: a
            // gapped v1/v2 file MUST be refused before COMMIT so the rollback
            // leaves `user_version` at its old value and the file untouched.
            let sequences = try oldEvents.map { row -> Int64 in
                guard let sequence = row["commit_seq"]?.integer else {
                    throw SQLiteDomainStoreError.corrupted("v2 event row is incomplete")
                }
                return sequence
            }
            try Self.requireContiguousCommitSeq(sequences)
            try execute("DROP TRIGGER IF EXISTS bot_events_reject_update")
            try execute("DROP TRIGGER IF EXISTS bot_events_reject_delete")
            try execute("DROP TABLE IF EXISTS bot_user_action_nonces")
            try execute("DROP TABLE IF EXISTS bot_events")
            try execute(Self.schemaSQL)
            // The rows are rebuilt, so an old watermark is meaningless. The
            // open-time verification re-establishes it.
            try execute("DELETE FROM bot_store_meta")
            let codec = BotEventEnvelopeCodec()
            for row in oldEvents {
                guard let sequence = row["commit_seq"]?.integer, sequence >= 1,
                      let eventID = row["event_id"]?.text,
                      let eventType = row["event_type"]?.text,
                      let payload = row["payload"]?.blob else {
                    throw SQLiteDomainStoreError.corrupted("v2 event row is incomplete")
                }
                let event = try codec.decode(payload)
                guard event.commitSeq == Int(sequence), event.eventId == eventID,
                      event.type == eventType else {
                    throw SQLiteDomainStoreError.corrupted(
                        "v2 event payload mismatch at commitSeq \(sequence)")
                }
                let data = try codec.encodeData(event.data)
                let header = try codec.encode(event.assigningData(.object([:])))
                try execute(
                    "INSERT INTO bot_event_headers(commit_seq, event_id, event_type, payload_digest, payload_size, header_meta) VALUES (?, ?, ?, ?, ?, ?)",
                    bindings: [
                        .integer(sequence), .text(eventID), .text(eventType),
                        .text(SQLiteDatabase.payloadDigest(data)), .integer(Int64(data.count)), .blob(header),
                    ])
                try execute(
                    "INSERT INTO bot_event_payloads(commit_seq, payload) VALUES (?, ?)",
                    bindings: [.integer(sequence), .blob(data)])
            }
            for nonce in oldNonces {
                guard let botID = nonce["bot_id"]?.text, let nonceValue = nonce["nonce"]?.text,
                      let eventID = nonce["event_id"]?.text,
                      let created = nonce["created_commit_seq"]?.integer else {
                    throw SQLiteDomainStoreError.corrupted("v2 user-action nonce row is incomplete")
                }
                try execute(
                    "INSERT INTO bot_user_action_nonces(bot_id, nonce, event_id, created_commit_seq) VALUES (?, ?, ?, ?)",
                    bindings: [.text(botID), .text(nonceValue), .text(eventID), .integer(created)])
            }
            _ = try query("PRAGMA user_version=3")
            try execute("COMMIT")
        } catch {
            try? execute("ROLLBACK")
            _ = try? query("PRAGMA foreign_keys=ON")
            throw error
        }
        _ = try query("PRAGMA foreign_keys=ON")
        let foreignKeyErrors = try query("PRAGMA foreign_key_check")
        guard foreignKeyErrors.isEmpty else {
            throw SQLiteDomainStoreError.corrupted("v3 migration left a foreign key violation")
        }
    }

    /// Migration-time sequence check. The first gap is reported with both
    /// numbers so the open failure names it; the error type is the existing
    /// `corrupted`, not a second code for the same invariant.
    private static func requireContiguousCommitSeq(_ sequences: [Int64]) throws {
        for (index, sequence) in sequences.enumerated() {
            let expected = Int64(index + 1)
            guard sequence == expected else {
                throw SQLiteDomainStoreError.corrupted(
                    "commit_seq gap: expected \(expected), found \(sequence)")
            }
        }
    }

    /// Current on-disk schema. v4 is v3 plus the pending-action outbox; the
    /// version lives beside the DDL so a port cannot bump one without the
    /// other.
    static let schemaVersion: Int64 = 4

    /// v4 is additive: a durable row per user action, written before its
    /// remote turn starts and deleted only after a non-throwing dispatch
    /// outcome. The primary key is the same `(bot_id, nonce)` idempotency key
    /// as `bot_user_action_nonces`; the payload is the canonical JSON of
    /// `BotUserAction` so a later open can replay every action kind.
    private static let pendingActionSchemaSQL = """
        CREATE TABLE IF NOT EXISTS bot_pending_actions (
            bot_id TEXT NOT NULL,
            nonce TEXT NOT NULL,
            payload BLOB NOT NULL,
            created_at_ms INTEGER NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(bot_id, nonce)
        );
        """

    /// Adds the v4 table during open for a v3 file. Existing v3 rows are not
    /// read or rewritten; the DDL and the version bump commit together, so a
    /// crash leaves a v3 file that retries the same migration.
    private func migrateToV4(ifNeeded version: Int64) throws {
        guard version > 0, version < Self.schemaVersion else { return }
        let current = try query("PRAGMA user_version").first?["user_version"]?.integer ?? 0
        guard current == 3 else {
            throw SQLiteDomainStoreError.corrupted(
                "unexpected schema version \(current) during v4 migration")
        }
        try execute("BEGIN IMMEDIATE")
        do {
            try execute(Self.pendingActionSchemaSQL)
            _ = try query("PRAGMA user_version=\(Self.schemaVersion)")
            try execute("COMMIT")
        } catch {
            try? execute("ROLLBACK")
            throw error
        }
    }

    static func payloadDigest(_ payload: Data) -> String {
        SHA256.hash(data: payload).map { String(format: "%02x", $0) }.joined()
    }

    /// Persisted lower bound of the events that have passed verification.
    func integrityWatermark() throws -> Int? {
        let rows = try query(
            "SELECT value FROM bot_store_meta WHERE key = ?",
            bindings: [.text(SQLiteDomainStore.integrityWatermarkKey)])
        return rows.first?["value"]?.integer.map(Int.init)
    }

    func setIntegrityWatermark(_ value: Int) throws {
        try execute(
            """
            INSERT INTO bot_store_meta(key, value) VALUES (?, ?)
            ON CONFLICT(key) DO UPDATE SET value = excluded.value
            """,
            bindings: [.text(SQLiteDomainStore.integrityWatermarkKey),
                       .integer(Int64(max(0, value)))])
    }

    private static let schemaSQL = """
        CREATE TABLE IF NOT EXISTS bot_store_meta (
            key TEXT PRIMARY KEY,
            value INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS bot_event_headers (
            commit_seq INTEGER PRIMARY KEY CHECK (commit_seq > 0),
            event_id TEXT NOT NULL UNIQUE,
            event_type TEXT NOT NULL,
            payload_digest TEXT NOT NULL,
            payload_size INTEGER NOT NULL CHECK (payload_size >= 0),
            header_meta BLOB NOT NULL
        );
        CREATE TRIGGER IF NOT EXISTS bot_event_headers_reject_update
        BEFORE UPDATE ON bot_event_headers BEGIN
            SELECT RAISE(ABORT, 'bot_event_headers is append-only');
        END;
        CREATE TRIGGER IF NOT EXISTS bot_event_headers_reject_delete
        BEFORE DELETE ON bot_event_headers BEGIN
            SELECT RAISE(ABORT, 'bot_event_headers is append-only');
        END;
        CREATE TABLE IF NOT EXISTS bot_event_payloads (
            commit_seq INTEGER PRIMARY KEY REFERENCES bot_event_headers(commit_seq),
            payload BLOB,
            erased_at INTEGER,
            erasure_commit_seq INTEGER REFERENCES bot_event_headers(commit_seq),
            CHECK ((payload IS NULL AND erased_at IS NOT NULL AND erasure_commit_seq IS NOT NULL)
                   OR (payload IS NOT NULL AND erased_at IS NULL AND erasure_commit_seq IS NULL))
        );
        -- The payload table has exactly one legal mutation: the host erasure
        -- path replaces the bytes with NULL and records the erasure event.
        CREATE TRIGGER IF NOT EXISTS bot_event_payloads_erase_only
        BEFORE UPDATE ON bot_event_payloads
        WHEN NOT (OLD.payload IS NOT NULL AND NEW.payload IS NULL
                  AND NEW.erased_at IS NOT NULL AND NEW.erasure_commit_seq IS NOT NULL)
        BEGIN
            SELECT RAISE(ABORT, 'bot_event_payloads only supports erasure');
        END;
        CREATE TRIGGER IF NOT EXISTS bot_event_payloads_reject_delete
        BEFORE DELETE ON bot_event_payloads BEGIN
            SELECT RAISE(ABORT, 'bot_event_payloads rows are never deleted');
        END;
        -- Read-only compatibility surface for readers written before the
        -- v3 split. It reconstructs the old `bot_events.payload` shape from
        -- the header and the separately stored payload; an erased event comes
        -- back as a decodable envelope with the sentinel data object.
        CREATE VIEW IF NOT EXISTS bot_events AS
        SELECT h.commit_seq AS commit_seq,
               h.event_id AS event_id,
               h.event_type AS event_type,
               CAST(json_set(
                   h.header_meta,
                   '$.data',
                   CASE WHEN p.payload IS NULL
                        THEN json_object('$erased', json('true'),
                                         '$erasureCommitSeq', p.erasure_commit_seq)
                        ELSE json(CAST(p.payload AS TEXT))
                   END
               ) AS BLOB) AS payload
        FROM bot_event_headers AS h
        LEFT JOIN bot_event_payloads AS p ON p.commit_seq = h.commit_seq;
        CREATE TABLE IF NOT EXISTS bot_effects (
            effect_key TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            operation TEXT NOT NULL,
            target TEXT NOT NULL,
            canonical_resource TEXT NOT NULL,
            args_digest TEXT NOT NULL,
            payload_digest TEXT NOT NULL,
            logical_key TEXT NOT NULL,
            idempotent INTEGER NOT NULL,
            retry_policy TEXT NOT NULL,
            max_attempts INTEGER NOT NULL CHECK (max_attempts > 0),
            generation INTEGER NOT NULL CHECK (generation > 0),
            not_before INTEGER,
            state TEXT NOT NULL,
            attempt INTEGER NOT NULL DEFAULT 0,
            attempts INTEGER NOT NULL DEFAULT 0,
            enqueued_commit_seq INTEGER,
            lease_owner TEXT,
            lease_expires_at INTEGER,
            started_at INTEGER,
            last_error TEXT,
            error_class TEXT,
            result_ref TEXT,
            applied_at INTEGER,
            reconciliation_reason TEXT,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS bot_effects_lease_candidates
        ON bot_effects(state, not_before, enqueued_commit_seq, effect_key);
        CREATE TABLE IF NOT EXISTS bot_effect_inbox (
            receiver TEXT NOT NULL,
            effect_key TEXT NOT NULL,
            generation INTEGER NOT NULL CHECK (generation > 0),
            attempt INTEGER NOT NULL CHECK (attempt > 0),
            applied_at INTEGER NOT NULL,
            result_ref TEXT,
            PRIMARY KEY(receiver, effect_key, generation)
        );
        CREATE INDEX IF NOT EXISTS bot_effect_inbox_lookup
        ON bot_effect_inbox(receiver, effect_key, generation DESC);
        CREATE TABLE IF NOT EXISTS bot_user_action_nonces (
            bot_id TEXT NOT NULL,
            nonce TEXT NOT NULL,
            event_id TEXT NOT NULL UNIQUE REFERENCES bot_event_headers(event_id),
            created_commit_seq INTEGER NOT NULL CHECK (created_commit_seq > 0),
            PRIMARY KEY(bot_id, nonce)
        );
        \(pendingActionSchemaSQL)
        """
}

public actor SQLiteDomainStore {
    public nonisolated let fileURL: URL
    let database: SQLiteDatabase
    let clock: @Sendable () -> Int64
    let defaultLeaseTTLms: Int64
    let ephemeralCapacity: Int
    var closed = false
    var ephemeralBuffer: [BotEvent] = []
    var droppedEphemeral = 0
    var crashPoint: String?
    var inboxFlights: [BotEffectInboxFlightKey: Task<BotEffectInboxEntry, Error>] = [:]
    /// Set when the background full verification finds corruption. The next
    /// operation fails loud instead of trusting a store that already failed a
    /// stronger check than the open-time incremental pass.
    var backgroundIntegrityFailure: String?
    /// Key of the persisted `bot_store_meta` watermark.
    static let integrityWatermarkKey = "integrity.verified_commit_seq"

    public init(
        fileURL: URL,
        now: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1_000) },
        leaseTTLms: Int64 = 30_000,
        ephemeralCapacity: Int = 256,
        startsBackgroundIntegrityCheck: Bool = true
    ) throws {
        guard leaseTTLms > 0 else {
            throw SQLiteDomainStoreError.invalidConfiguration("leaseTTLms must be positive")
        }
        guard ephemeralCapacity > 0 else {
            throw SQLiteDomainStoreError.invalidConfiguration("ephemeralCapacity must be positive")
        }
        self.fileURL = fileURL
        self.clock = now
        self.defaultLeaseTTLms = leaseTTLms
        self.ephemeralCapacity = ephemeralCapacity
        let database = try SQLiteDatabase(fileURL: fileURL)
        self.database = database
        // Open verifies only the rows above the persisted watermark; a first
        // open of an existing (pre-watermark) database pays one full pass.
        try Self.verifyOnOpen(database: database)
        if startsBackgroundIntegrityCheck {
            _ = Task.detached(priority: .background) { [weak self] in
                await self?.runBackgroundIntegrityCheck()
            }
        }
    }

    public static func applicationSupport() throws -> SQLiteDomainStore {
        let root = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return try SQLiteDomainStore(fileURL: root.appendingPathComponent("PhoneDSHBot/domain.sqlite"))
    }

    public func close() throws {
        guard !closed else { return }
        closed = true
        try database.close()
    }

    /// Full synchronous verification. The open path uses the incremental form;
    /// this one keeps the old contract for callers that explicitly ask for it.
    public func verifyIntegrity() throws {
        try ensureOpen()
        let head = try Self.head(database: database)
        try Self.verifyIntegrity(database: database, from: 0, to: head, full: true)
        try database.setIntegrityWatermark(head)
    }

    /// Runs the deferred full verification now (tests and diagnostics).
    public func runFullIntegrityVerificationForTesting() throws {
        try ensureOpen()
        let head = try Self.head(database: database)
        try Self.verifyIntegrity(database: database, from: 0, to: head, full: true)
        try database.setIntegrityWatermark(head)
    }

    func integrityWatermarkForTesting() throws -> Int {
        try database.integrityWatermark() ?? 0
    }

    func preparedStatementStatsForTesting() -> (prepares: Int, hits: Int, cached: Int) {
        (database.preparedStatementPrepareCount,
         database.preparedStatementCacheHits,
         database.cachedPreparedStatementCount)
    }

    func fileAttributeApplyCountForTesting() -> Int {
        database.fileAttributeApplyCount
    }

    func quickCheckCountForTesting() -> Int {
        database.performedQuickCheckCount
    }

    private func runBackgroundIntegrityCheck() async {
        do {
            try ensureOpen()
            let head = try Self.head(database: database)
            try Self.verifyIntegrity(database: database, from: 0, to: head, full: true)
            try database.setIntegrityWatermark(head)
        } catch {
            guard !closed else { return }
            backgroundIntegrityFailure = String(describing: error)
            NSLog("phone-dsh: Bot SQLite background integrity check failed: %@",
                  String(describing: error))
        }
    }

    private static func head(database: SQLiteDatabase) throws -> Int {
        let rows = try database.query(
            "SELECT COALESCE(MAX(commit_seq), 0) AS head FROM bot_event_headers")
        return Int(rows.first?["head"]?.integer ?? 0)
    }

    private static func verifyOnOpen(database: SQLiteDatabase) throws {
        let head = try head(database: database)
        let watermark = try database.integrityWatermark()
        if let watermark, watermark <= head {
            try verifyIntegrity(database: database, from: watermark, to: head, full: false)
        } else {
            // No watermark (pre-W2 database) or a rolled-back file: one full
            // pass, then the watermark makes later opens incremental.
            try verifyIntegrity(database: database, from: 0, to: head, full: true)
        }
        try database.setIntegrityWatermark(head)
    }

    private static func verifyIntegrity(database: SQLiteDatabase,
                                        from lowerExclusive: Int,
                                        to upperInclusive: Int,
                                        full: Bool) throws {
        let foreignKeyErrors = try database.query("PRAGMA foreign_key_check")
        guard foreignKeyErrors.isEmpty else {
            throw SQLiteDomainStoreError.corrupted("SQLite foreign key check failed")
        }
        let rows = try database.query(
            """
            SELECT h.commit_seq, h.event_id, h.event_type, h.payload_digest, h.payload_size,
                   h.header_meta, p.payload, p.erased_at, p.erasure_commit_seq
            FROM bot_event_headers AS h
            LEFT JOIN bot_event_payloads AS p ON p.commit_seq = h.commit_seq
            WHERE h.commit_seq > ? AND h.commit_seq <= ?
            ORDER BY h.commit_seq ASC
            """,
            bindings: [.integer(Int64(lowerExclusive)), .integer(Int64(upperInclusive))])
        let codec = BotEventEnvelopeCodec()
        var expected = lowerExclusive + 1
        for row in rows {
            guard let sequence = row["commit_seq"]?.integer, sequence == Int64(expected) else {
                throw SQLiteDomainStoreError.commitGap(
                    expected: expected, actual: Int(row["commit_seq"]?.integer ?? -1))
            }
            guard let eventID = row["event_id"]?.text,
                  let eventType = row["event_type"]?.text,
                  let digest = row["payload_digest"]?.text,
                  let payloadSize = row["payload_size"]?.integer,
                  let headerData = row["header_meta"]?.blob else {
                throw SQLiteDomainStoreError.corrupted("event \(expected) header is incomplete")
            }
            var event = try codec.decode(headerData)
            guard event.commitSeq == expected, event.eventId == eventID, event.type == eventType else {
                throw SQLiteDomainStoreError.corrupted("event header mismatch at commitSeq \(expected)")
            }
            if let payload = row["payload"]?.blob {
                guard row["erased_at"]?.integer == nil, row["erasure_commit_seq"]?.integer == nil else {
                    throw SQLiteDomainStoreError.corrupted(
                        "event \(expected) has both a payload and an erasure marker")
                }
                guard payloadSize == Int64(payload.count),
                      SQLiteDatabase.payloadDigest(payload) == digest else {
                    throw SQLiteDomainStoreError.corrupted(
                        "event payload digest mismatch at commitSeq \(expected)")
                }
                event = event.assigningData(try codec.decodeData(payload))
                try BotEventEnvelopeCodec.validate(event)
            } else {
                guard row["erased_at"]?.integer != nil,
                      let erasureSequence = row["erasure_commit_seq"]?.integer,
                      erasureSequence > sequence else {
                    throw SQLiteDomainStoreError.corrupted(
                        "event \(expected) has neither payload nor a valid erasure")
                }
                let erasureRows = try database.query(
                    "SELECT event_type FROM bot_event_headers WHERE commit_seq = ?",
                    bindings: [.integer(erasureSequence)])
                guard erasureRows.first?["event_type"]?.text == "erasure" else {
                    throw SQLiteDomainStoreError.corrupted(
                        "event \(expected) names a non-erasure event \(erasureSequence)")
                }
                event = event.assigningData(.object([
                    "$erased": .bool(true),
                    "$erasureCommitSeq": .number(Double(erasureSequence)),
                ]))
                try BotEventEnvelopeCodec.validate(event)
            }
            expected += 1
        }
        guard expected == upperInclusive + 1 else {
            throw SQLiteDomainStoreError.commitGap(
                expected: expected, actual: upperInclusive + 1)
        }
        let nonces = try database.query(
            """
            SELECT bot_id, nonce, event_id, created_commit_seq
            FROM bot_user_action_nonces
            WHERE created_commit_seq > ? AND created_commit_seq <= ?
            """,
            bindings: [.integer(Int64(lowerExclusive)), .integer(Int64(upperInclusive))])
        for nonce in nonces {
            guard let botID = nonce["bot_id"]?.text, !botID.isEmpty,
                  nonce["nonce"]?.text?.isEmpty == false,
                  let eventID = nonce["event_id"]?.text,
                  let createdCommitSeq = nonce["created_commit_seq"]?.integer else {
                throw SQLiteDomainStoreError.corrupted("invalid user action nonce reference")
            }
            let referenced = try database.query(
                "SELECT commit_seq, header_meta FROM bot_event_headers WHERE event_id = ?",
                bindings: [.text(eventID)])
            guard let referencedRow = referenced.first,
                  referencedRow["commit_seq"]?.integer == createdCommitSeq,
                  let header = referencedRow["header_meta"]?.blob else {
                throw SQLiteDomainStoreError.corrupted("invalid user action nonce reference")
            }
            let event = try codec.decode(header)
            guard event.principal.botId == botID else {
                throw SQLiteDomainStoreError.corrupted("invalid user action nonce reference")
            }
        }
    }

    func ensureOpen() throws {
        guard !closed, database.isOpen else { throw SQLiteDomainStoreError.closed }
        if let backgroundIntegrityFailure {
            throw SQLiteDomainStoreError.corrupted(
                "background integrity check failed: \(backgroundIntegrityFailure)")
        }
    }

    func withTransaction<T>(_ body: () throws -> T) throws -> T {
        try ensureOpen()
        try database.execute("BEGIN IMMEDIATE")
        do {
            let result = try body()
            try checkCrashPoint("abort-before-commit")
            try checkCrashPoint("before-commit")
            try database.execute("COMMIT")
            try checkCrashPoint("abort-after-commit")
            // Only a newly created WAL/SHM file needs its protection set; an
            // existing path is a no-op after the first commit.
            try? database.applyFileAttributesIfNeeded()
            return result
        } catch {
            try? database.execute("ROLLBACK")
            throw error
        }
    }

    func checkCrashPoint(_ point: String) throws {
        guard crashPoint == point else { return }
        crashPoint = nil
        if point.hasPrefix("abort-") {
            try database.close()
            closed = true
        }
        throw SQLiteDomainStoreError.simulatedCrash(point)
    }

    func armCrashPoint(_ point: String) {
        crashPoint = point
    }
}
