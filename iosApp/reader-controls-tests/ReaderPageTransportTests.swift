import Foundation
import XCTest

/// Real suspended URLSession tasks + delegate/file-policy seam. No test resumes a network task;
/// these do not establish real wire caching, progress cadence, disk ceilings or low-memory RSS.
final class ReaderPageTransportTests: XCTestCase {
    func testExactUnknownAndUnderstatedLengthsAreCheckedAgainstTheActualCompletedFile() throws {
        for declared in [nil, 1, 4] as [Int?] {
            let fixture = try NativeReaderTransferFixture(limit: 4)
            let transfer = try fixture.register()
            XCTAssertEqual(transfer.task.state, .suspended)
            let original = try fixture.files.write(Data([1, 2, 3, 4]))
            fixture.transport.receiveFile(taskID: transfer.task.taskIdentifier, response: fixture.response(length: declared), location: original)
            fixture.finish(transfer)
            let file = try transfer.outcome.success()
            XCTAssertEqual(file.byteCount, 4)
            XCTAssertFalse(fixture.files.exists(original))
            XCTAssertTrue(fixture.files.exists(file.url))
            let permissions = try fixture.files.manager.attributesOfItem(atPath: file.url.path)[.posixPermissions] as? NSNumber
            XCTAssertEqual(permissions?.intValue, 0o600)
            file.discard()
            file.discard()
            XCTAssertFalse(fixture.files.exists(file.url))
            XCTAssertEqual(transfer.outcome.count, 1)
        }
    }

    func testOverLimitActualOrDeclaredLengthCannotBeAdopted() throws {
        for (count, declared) in [(5, nil), (5, 1), (4, 5)] as [(Int, Int?)] {
            let fixture = try NativeReaderTransferFixture(limit: 4)
            let transfer = try fixture.register()
            let original = try fixture.files.write(Data(repeating: 1, count: count))
            fixture.transport.receiveFile(taskID: transfer.task.taskIdentifier, response: fixture.response(length: declared), location: original)
            fixture.finish(transfer)
            XCTAssertEqual(transfer.outcome.failure() as? ReaderPageTransferError, .byteLimit)
            XCTAssertTrue(fixture.files.exists(original), "URLSession still owns a rejected location")
            XCTAssertFalse(fixture.files.exists(fixture.ownedDirectory))
        }
    }

    func testNonHttpFailedStatusEmptyAndNonRegularFilesFailClosed() throws {
        let cases: [(Int?, Bool, ReaderPageTransferError)] = [
            (nil, false, .missingHTTPResponse), (403, false, .httpStatus(403)),
            (200, false, .emptyOrUnreadable), (200, true, .emptyOrUnreadable),
        ]
        for (status, isDirectory, expected) in cases {
            let fixture = try NativeReaderTransferFixture(limit: 4)
            let transfer = try fixture.register()
            let input: URL
            if isDirectory {
                input = fixture.files.root.appendingPathComponent("not-a-file", isDirectory: true)
                try fixture.files.manager.createDirectory(at: input, withIntermediateDirectories: false)
            } else {
                input = try fixture.files.write(Data())
            }
            let response = status.map { fixture.response(status: $0) }
            fixture.transport.receiveFile(taskID: transfer.task.taskIdentifier, response: response, location: input)
            fixture.finish(transfer)
            XCTAssertEqual(transfer.outcome.failure() as? ReaderPageTransferError, expected)
            XCTAssertFalse(fixture.files.exists(fixture.ownedDirectory))
        }
    }

    func testProgressPolicyReasonSurvivesCancellationAndDoesNotPoisonAnotherTask() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let rejected = try fixture.register()
        let accepted = try fixture.register()
        fixture.transport.urlSession(.shared, downloadTask: rejected.task, didWriteData: 5,
                                     totalBytesWritten: 5, totalBytesExpectedToWrite: -1)
        fixture.finish(rejected, error: URLError(.cancelled))
        XCTAssertEqual(rejected.outcome.failure() as? ReaderPageTransferError, .byteLimit)
        let original = try fixture.files.write(Data([1, 2, 3, 4]))
        fixture.transport.receiveFile(taskID: accepted.task.taskIdentifier, response: fixture.response(), location: original)
        fixture.finish(accepted)
        let file = try accepted.outcome.success()
        XCTAssertEqual(file.byteCount, 4)
        fixture.finish(rejected, error: URLError(.cancelled))
        XCTAssertEqual(rejected.outcome.count, 1, "native cancellation must not erase or duplicate the policy result")
        XCTAssertEqual(accepted.outcome.count, 1)
        file.discard()
    }

    func testProgressDeclaredLengthAlsoCancelsBeforeACompletedFileIsDelivered() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register()
        fixture.transport.urlSession(.shared, downloadTask: transfer.task, didWriteData: 1,
                                     totalBytesWritten: 1, totalBytesExpectedToWrite: 5)
        fixture.finish(transfer, error: URLError(.cancelled))
        XCTAssertEqual(transfer.outcome.failure() as? ReaderPageTransferError, .byteLimit)
        XCTAssertEqual(transfer.outcome.count, 1)
    }

    func testInvalidationBetweenFileAndCompletionDiscardsExactlyItsOwnedFile() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register()
        let original = try fixture.files.write(Data([1, 2, 3, 4]))
        let unrelated = try fixture.files.write(Data([9]), name: "previous-good-page")
        fixture.transport.receiveFile(taskID: transfer.task.taskIdentifier, response: fixture.response(), location: original)
        let owned = try fixture.files.manager.contentsOfDirectory(at: fixture.ownedDirectory, includingPropertiesForKeys: nil)
        XCTAssertEqual(owned.count, 1)
        XCTAssertEqual(transfer.outcome.count, 0)
        fixture.transport.invalidate()
        fixture.finish(transfer)
        XCTAssertEqual(transfer.outcome.failure() as? ReaderPageTransferError, .cancelled)
        XCTAssertEqual(transfer.outcome.count, 1)
        XCTAssertTrue(owned.allSatisfy { !fixture.files.exists($0) })
        XCTAssertTrue(fixture.files.exists(unrelated))
    }

    func testMoveSetupFailureNeverDeletesTheOsInputOrAnExistingDestination() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register()
        // A regular file where the transport requires its private directory forces setup failure.
        let prior = try fixture.files.write(Data([9]), name: "owned")
        let original = try fixture.files.write(Data([1, 2, 3, 4]))
        fixture.transport.receiveFile(taskID: transfer.task.taskIdentifier, response: fixture.response(), location: original)
        fixture.finish(transfer)
        XCTAssertNotNil(transfer.outcome.failure())
        XCTAssertTrue(fixture.files.exists(original))
        XCTAssertEqual(try Data(contentsOf: prior), Data([9]))
    }

    func testRedirectToUntrustedHostStripsSensitiveHeadersAndDisablesCookieJar() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register(trustedHosts: ["trusted.test"])
        var foreignRedirect = URLRequest(url: URL(string: "https://evil.test/page.jpg")!)
        foreignRedirect.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
        foreignRedirect.setValue("Bearer token", forHTTPHeaderField: "Authorization")
        foreignRedirect.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
        foreignRedirect.setValue("https://trusted.test/", forHTTPHeaderField: "Referer")
        var observedForeign: URLRequest?
        fixture.transport.urlSession(.shared, task: transfer.task,
                                     willPerformHTTPRedirection: fixture.response(status: 302),
                                     newRequest: foreignRedirect) { observedForeign = $0 }
        let sanitized = try XCTUnwrap(observedForeign)
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(sanitized.httpShouldHandleCookies)
        XCTAssertEqual(sanitized.value(forHTTPHeaderField: "Referer"), "https://trusted.test/")

        let trustedTransfer = try fixture.register(trustedHosts: ["trusted.test"], url: "https://trusted.test/page.jpg")
        var trustedRedirect = URLRequest(url: URL(string: "https://trusted.test/page-2.jpg")!)
        trustedRedirect.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
        trustedRedirect.setValue("Bearer token", forHTTPHeaderField: "Authorization")
        var observedTrusted: URLRequest?
        fixture.transport.urlSession(.shared, task: trustedTransfer.task,
                                     willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.test/page.jpg"),
                                     newRequest: trustedRedirect) { observedTrusted = $0 }
        XCTAssertEqual(observedTrusted?.value(forHTTPHeaderField: "Cookie"), "cf_clearance=secret")
        XCTAssertEqual(observedTrusted?.value(forHTTPHeaderField: "Authorization"), "Bearer token")
    }

    func testRedirectHttpsToHttpDowngradeOnSameTrustedHostStripsSensitiveHeadersAndDisablesCookies() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register(trustedHosts: ["trusted.test"], url: "https://trusted.test/page.jpg")
        var downgradedRedirect = URLRequest(url: URL(string: "http://trusted.test/page.jpg")!)
        downgradedRedirect.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
        downgradedRedirect.setValue("Bearer token", forHTTPHeaderField: "Authorization")
        downgradedRedirect.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
        downgradedRedirect.setValue("https://trusted.test/", forHTTPHeaderField: "Referer")
        var observed: URLRequest?
        fixture.transport.urlSession(.shared, task: transfer.task,
                                     willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.test/page.jpg"),
                                     newRequest: downgradedRedirect) { observed = $0 }
        let sanitized = try XCTUnwrap(observed)
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(sanitized.httpShouldHandleCookies)
        XCTAssertEqual(sanitized.value(forHTTPHeaderField: "Referer"), "https://trusted.test/")
    }

    func testRedirectToUndeclaredSubdomainDoesNotForwardSensitiveHeaders() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register(trustedHosts: ["trusted.com"], url: "https://trusted.com/page.jpg")
        var subdomainRedirect = URLRequest(url: URL(string: "https://sub.trusted.com/page.jpg")!)
        subdomainRedirect.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
        subdomainRedirect.setValue("Bearer token", forHTTPHeaderField: "Authorization")
        subdomainRedirect.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
        subdomainRedirect.setValue("https://trusted.com/", forHTTPHeaderField: "Referer")
        var observed: URLRequest?
        fixture.transport.urlSession(.shared, task: transfer.task,
                                     willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.com/page.jpg"),
                                     newRequest: subdomainRedirect) { observed = $0 }
        let sanitized = try XCTUnwrap(observed)
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(sanitized.httpShouldHandleCookies)
        XCTAssertEqual(sanitized.value(forHTTPHeaderField: "Referer"), "https://trusted.com/")
    }

    func testRedirectWithPortChangeStripsSensitiveHeadersAndDisablesCookies() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register(trustedHosts: ["trusted.test"], url: "https://trusted.test/page.jpg")
        var portChangedRedirect = URLRequest(url: URL(string: "https://trusted.test:8443/page.jpg")!)
        portChangedRedirect.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
        portChangedRedirect.setValue("Bearer token", forHTTPHeaderField: "Authorization")
        portChangedRedirect.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
        portChangedRedirect.setValue("https://trusted.test/", forHTTPHeaderField: "Referer")
        var observed: URLRequest?
        fixture.transport.urlSession(.shared, task: transfer.task,
                                     willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.test:8443/hop.jpg"),
                                     newRequest: portChangedRedirect) { observed = $0 }
        let sanitized = try XCTUnwrap(observed)
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(sanitized.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(sanitized.httpShouldHandleCookies)
        XCTAssertEqual(sanitized.value(forHTTPHeaderField: "Referer"), "https://trusted.test/")
    }

    func testRedirectToNonHttpSchemesIsBlocked() throws {
        let fixture = try NativeReaderTransferFixture(limit: 4)
        let transfer = try fixture.register(trustedHosts: ["trusted.test"], url: "https://trusted.test/page.jpg")
        for blockedURL in ["file:///etc/passwd", "data:image/png;base64,AAAA", "ftp://trusted.test/page.jpg"] {
            let redirect = URLRequest(url: URL(string: blockedURL)!)
            var observed: URLRequest? = redirect
            fixture.transport.urlSession(.shared, task: transfer.task,
                                         willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.test/page.jpg"),
                                         newRequest: redirect) { observed = $0 }
            XCTAssertNil(observed, "Non-HTTP(S) redirect scheme must be blocked: \(blockedURL)")
        }
    }

    func testMultiHopRedirectTaintPersistsAfterUntrustedDowngradedOrPortChangedHop() throws {
        let chains: [(String, String)] = [
            ("untrusted-host", "https://evil.test/hop.jpg"),
            ("https-to-http-downgrade", "http://trusted.test/hop.jpg"),
            ("port-change", "https://trusted.test:8443/hop.jpg"),
        ]
        for (label, taintHopURL) in chains {
            let fixture = try NativeReaderTransferFixture(limit: 4)
            let transfer = try fixture.register(trustedHosts: ["trusted.test"], url: "https://trusted.test/page.jpg")

            var hop1 = URLRequest(url: URL(string: taintHopURL)!)
            hop1.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
            hop1.setValue("Bearer token", forHTTPHeaderField: "Authorization")
            hop1.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
            var observedHop1: URLRequest?
            fixture.transport.urlSession(.shared, task: transfer.task,
                                         willPerformHTTPRedirection: fixture.response(status: 302, url: "https://trusted.test/page.jpg"),
                                         newRequest: hop1) { observedHop1 = $0 }
            let sanitizedHop1 = try XCTUnwrap(observedHop1, label)
            XCTAssertNil(sanitizedHop1.value(forHTTPHeaderField: "Cookie"), label)
            XCTAssertFalse(sanitizedHop1.httpShouldHandleCookies, label)

            // Hop 2 bounces back to the original trusted HTTPS host; taint must persist.
            var hop2 = URLRequest(url: URL(string: "https://trusted.test/final.jpg")!)
            hop2.setValue("cf_clearance=secret", forHTTPHeaderField: "Cookie")
            hop2.setValue("Bearer token", forHTTPHeaderField: "Authorization")
            hop2.setValue("Basic proxy", forHTTPHeaderField: "Proxy-Authorization")
            hop2.setValue("https://trusted.test/", forHTTPHeaderField: "Referer")
            var observedHop2: URLRequest?
            fixture.transport.urlSession(.shared, task: transfer.task,
                                         willPerformHTTPRedirection: fixture.response(status: 302, url: taintHopURL),
                                         newRequest: hop2) { observedHop2 = $0 }
            let sanitizedHop2 = try XCTUnwrap(observedHop2, label)
            XCTAssertNil(sanitizedHop2.value(forHTTPHeaderField: "Cookie"), label)
            XCTAssertNil(sanitizedHop2.value(forHTTPHeaderField: "Authorization"), label)
            XCTAssertNil(sanitizedHop2.value(forHTTPHeaderField: "Proxy-Authorization"), label)
            XCTAssertFalse(sanitizedHop2.httpShouldHandleCookies, label)
            XCTAssertEqual(sanitizedHop2.value(forHTTPHeaderField: "Referer"), "https://trusted.test/", label)
        }
    }
}

private final class NativeReaderTransferFixture {
    let files: ReaderTestFiles
    let ownedDirectory: URL
    let transport: ReaderPageTransport

    init(limit: Int64) throws {
        let files = try ReaderTestFiles()
        let directory = files.root.appendingPathComponent("owned", isDirectory: true)
        self.files = files
        ownedDirectory = directory
        transport = ReaderPageTransport(configuration: .ephemeral, policy: ReaderPageBytePolicy(limit: limit), directory: directory)
    }
    deinit { transport.invalidate() }

    func register(trustedHosts: Set<String> = [], url: String = "https://reader.invalid/test-only-suspended-task") throws -> NativeReaderTransfer {
        let outcome = NativeReaderTransferOutcome()
        let request = URLRequest(url: URL(string: url)!)
        let task = try XCTUnwrap(
            transport.task(for: request, trustedHosts: trustedHosts, progress: { _ in }, completion: outcome.append)
                as? URLSessionDownloadTask
        )
        return NativeReaderTransfer(task: task, outcome: outcome)
    }

    func response(status: Int = 200, length: Int? = nil, url: String = "https://reader.invalid/page.jpg") -> HTTPURLResponse {
        HTTPURLResponse(url: URL(string: url)!, statusCode: status,
                        httpVersion: "HTTP/1.1", headerFields: length.map { ["Content-Length": "\($0)"] })!
    }

    func finish(_ transfer: NativeReaderTransfer, error: Error? = nil) {
        transport.urlSession(.shared, task: transfer.task, didCompleteWithError: error)
    }
}

private struct NativeReaderTransfer {
    let task: URLSessionDownloadTask
    let outcome: NativeReaderTransferOutcome
}

private final class NativeReaderTransferOutcome {
    private let condition = NSCondition()
    private var values: [Result<ReaderPageFile, Error>] = []
    var count: Int { condition.lock(); defer { condition.unlock() }; return values.count }
    func append(_ value: Result<ReaderPageFile, Error>) {
        condition.lock()
        values.append(value)
        condition.broadcast()
        condition.unlock()
    }
    func success() throws -> ReaderPageFile { try XCTUnwrap(first()).get() }
    func failure() -> Error? {
        if case .failure(let error)? = first() { return error }
        XCTFail("expected failed transfer")
        return nil
    }
    private func first() -> Result<ReaderPageFile, Error>? {
        condition.lock()
        defer { condition.unlock() }
        let deadline = Date(timeIntervalSinceNow: 5)
        while values.isEmpty {
            if !condition.wait(until: deadline) { return nil }
        }
        return values.first
    }
}
