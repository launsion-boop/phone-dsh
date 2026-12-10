// SPDX-License-Identifier: MIT
// Regression tests for BUG-IOS-402: Materializer.appendBytes must close its
// file descriptor exactly once on lseek, fchmod, and success paths.

import Darwin
import Foundation
import XCTest
@testable import PhoneDSHLog
import PhoneDSHWire

final class MaterializerDoubleCloseTests: XCTestCase {
    private struct CloseEvent: Equatable, Sendable {
        var fd: Int32
        var wasOpenBeforeClose: Bool
    }

    func testAppendBytesClosesDescriptorExactlyOnceOnLseekFailure() throws {
        let root = LogTestSupport.root(for: self)
        let materializer = try Materializer(root: root)
        _ = try materializer.apply(try WALRecord(mseq: 1, mutation: LogTestSupport.write(
            "/dsh/workspace/log.txt", data: "hello")))

        let target = WorkspacePaths(root: root)
            .materializedWorkspaceDirectory
            .appendingPathComponent("log.txt")
        let events = LockedValues<CloseEvent>()
        materializer.onAppendClose = { fd in
            events.append(CloseEvent(fd: fd, wasOpenBeforeClose: fcntl(fd, F_GETFD) != -1))
        }

        XCTAssertThrowsError(
            try materializer.appendBytes(Data(" world".utf8), at: -2, mode: 0o644, to: target)
        ) { error in
            guard case LogError.posix(let operation, let code) = error else {
                return XCTFail("expected LogError.posix(lseek), got \(error)")
            }
            XCTAssertEqual(operation, "lseek")
            XCTAssertEqual(code, EINVAL)
        }

        let recorded = events.values
        XCTAssertEqual(recorded.count, 1, "descriptor must be closed exactly once on lseek failure")
        let event = try XCTUnwrap(recorded.first)
        XCTAssertTrue(event.wasOpenBeforeClose, "descriptor must still be open immediately before close")
        XCTAssertEqual(fcntl(event.fd, F_GETFD), -1)
        XCTAssertEqual(errno, EBADF)
    }

    func testAppendBytesClosesDescriptorExactlyOnceOnFchmodFailure() throws {
        try XCTSkipIf(geteuid() == 0, "fchmod on /dev/null requires non-root privileges")
        let root = LogTestSupport.root(for: self)
        let materializer = try Materializer(root: root)
        let events = LockedValues<CloseEvent>()
        materializer.onAppendClose = { fd in
            events.append(CloseEvent(fd: fd, wasOpenBeforeClose: fcntl(fd, F_GETFD) != -1))
        }

        let devNull = URL(fileURLWithPath: "/dev/null")
        XCTAssertThrowsError(
            try materializer.appendBytes(Data("x".utf8), at: 0, mode: 0o600, to: devNull)
        ) { error in
            guard case LogError.posix(let operation, _) = error else {
                return XCTFail("expected LogError.posix(fchmod), got \(error)")
            }
            XCTAssertEqual(operation, "fchmod")
        }

        let recorded = events.values
        XCTAssertEqual(recorded.count, 1, "descriptor must be closed exactly once on fchmod failure")
        let event = try XCTUnwrap(recorded.first)
        XCTAssertTrue(event.wasOpenBeforeClose, "descriptor must still be open immediately before close")
        XCTAssertEqual(fcntl(event.fd, F_GETFD), -1)
        XCTAssertEqual(errno, EBADF)
    }

    func testAppendBytesClosesDescriptorExactlyOnceOnSuccess() throws {
        let root = LogTestSupport.root(for: self)
        let materializer = try Materializer(root: root)
        _ = try materializer.apply(try WALRecord(mseq: 1, mutation: LogTestSupport.write(
            "/dsh/workspace/log.txt", data: "hello", mode: 0o644)))

        let events = LockedValues<CloseEvent>()
        materializer.onAppendClose = { fd in
            events.append(CloseEvent(fd: fd, wasOpenBeforeClose: fcntl(fd, F_GETFD) != -1))
        }

        let outcome = try materializer.apply(try WALRecord(mseq: 2, mutation: LogTestSupport.append(
            "/dsh/workspace/log.txt", from: 5, data: " world", mode: 0o600)))
        XCTAssertEqual(outcome, .applied)

        let target = WorkspacePaths(root: root)
            .materializedWorkspaceDirectory
            .appendingPathComponent("log.txt")
        XCTAssertEqual(try String(contentsOf: target, encoding: .utf8), "hello world")
        XCTAssertEqual(try LogFile.fileMode(target), 0o600)

        let recorded = events.values
        XCTAssertEqual(recorded.count, 1)
        let event = try XCTUnwrap(recorded.first)
        XCTAssertTrue(event.wasOpenBeforeClose)
        XCTAssertEqual(fcntl(event.fd, F_GETFD), -1)
        XCTAssertEqual(errno, EBADF)
    }
}
