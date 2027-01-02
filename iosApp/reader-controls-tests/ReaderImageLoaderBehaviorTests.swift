import UIKit
import XCTest

final class ReaderImageLoaderBehaviorTests: XCTestCase {
    @MainActor
    func testCoalescedSubscribersKeepIndependentCancellationAndHeadersSeparateRepresentations() throws {
        let files = try ReaderTestFiles()
        let transport = ReaderFakePageTransport()
        let image = readerTestImage()
        let loader = ReaderImageLoader(transport: transport, fileDecoder: { _, _ in image })
        var abandonedCalls = 0
        let owner = loader.load(url: "https://reader.test/page.jpg", headers: ["Cookie": "old"], trustedHosts: ["reader.test"], targetWidthPx: 100) { _ in abandonedCalls += 1 }
        let completed = expectation(description: "surviving subscribers")
        completed.expectedFulfillmentCount = 2
        let survivor = loader.load(url: "https://reader.test/page.jpg", headers: ["cookie": "old"], trustedHosts: ["reader.test"], targetWidthPx: 100) { result in
            XCTAssertTrue(result === image)
            completed.fulfill()
        }
        loader.cancel(token: owner)
        XCTAssertEqual(transport.taskCount, 1)
        XCTAssertEqual(transport.transfer(0).task.cancelCount, 0, "one cancelled subscriber cannot cancel its survivor")
        XCTAssertNotEqual(owner, survivor)
        loader.load(url: "https://reader.test/page.jpg", headers: ["Cookie": "new", "Referer": "https://reader.test/"], trustedHosts: ["reader.test"], targetWidthPx: 100) { result in
            XCTAssertTrue(result === image)
            completed.fulfill()
        }
        XCTAssertEqual(transport.taskCount, 2)
        XCTAssertEqual(transport.transfer(1).request.value(forHTTPHeaderField: "Cookie"), "new")
        XCTAssertEqual(transport.transfer(1).request.value(forHTTPHeaderField: "Referer"), "https://reader.test/")
        XCTAssertEqual(transport.transfer(0).task.resumeCount, 1)
        transport.complete(0, with: try files.owned())
        transport.complete(1, with: try files.owned())
        wait(for: [completed], timeout: 5)
        XCTAssertEqual(abandonedCalls, 0)
    }

    @MainActor
    func testOffMainCacheDeliveryCanStillBeCancelledAndMainHitStaysSynchronous() throws {
        let files = try ReaderTestFiles()
        let transport = ReaderFakePageTransport()
        let image = readerTestImage()
        let loader = ReaderImageLoader(transport: transport, fileDecoder: { _, _ in image })
        let warm = expectation(description: "cache warmed")
        loader.load(url: "https://reader.test/cache", headers: [:], targetWidthPx: 100) { _ in warm.fulfill() }
        transport.complete(0, with: try files.owned())
        wait(for: [warm], timeout: 5)
        let ready = DispatchSemaphore(value: 0)
        let token = ReaderLockedValue("")
        let offMainCalls = ReaderLockedValue(0)
        DispatchQueue.global().async {
            token.set(loader.load(url: "https://reader.test/cache", headers: [:], targetWidthPx: 100) { _ in
                offMainCalls.set(offMainCalls.get() + 1)
            })
            ready.signal()
        }
        // Hold main delivery until the background load returns its independently cancellable token.
        XCTAssertEqual(ready.wait(timeout: .now() + 5), .success)
        XCTAssertFalse(token.get().isEmpty)
        loader.cancel(token: token.get())
        readerDrainMain()
        XCTAssertEqual(offMainCalls.get(), 0)
        var synchronous = false
        XCTAssertEqual(loader.load(url: "https://reader.test/cache", headers: [:], targetWidthPx: 100) { result in
            synchronous = true
            XCTAssertTrue(result === image)
        }, "")
        XCTAssertTrue(synchronous)
        XCTAssertEqual(transport.taskCount, 1)
    }

    @MainActor
    func testAQueuedProgressDeliveryIsCancelledPerSubscriber() {
        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport)
        var firstProgress: [Double] = [], secondProgress: [Double] = []
        let first = loader.load(url: "https://reader.test/progress", headers: [:], targetWidthPx: 100,
                                onProgress: { firstProgress.append($0) }) { _ in }
        let second = loader.load(url: "https://reader.test/progress", headers: [:], targetWidthPx: 100,
                                 onProgress: { secondProgress.append($0) }) { _ in }
        transport.progress(0, 0.5)
        loader.cancel(token: first)
        readerDrainMain()
        XCTAssertTrue(firstProgress.isEmpty)
        XCTAssertEqual(secondProgress, [0.5])
        loader.cancel(token: second)
        XCTAssertEqual(transport.transfer(0).task.cancelCount, 1)
    }

    @MainActor
    func testLateTransportFileAfterAllSubscribersCancelIsDiscardedWithoutDecode() throws {
        let files = try ReaderTestFiles()
        let file = try files.owned()
        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport, fileDecoder: { _, _ in XCTFail("late file decoded"); return nil })
        let token = loader.load(url: "https://reader.test/late", headers: [:], targetWidthPx: 100) { _ in XCTFail("late completion") }
        loader.cancel(token: token)
        transport.complete(0, with: file)
        XCTAssertFalse(files.exists(file.url))
        XCTAssertEqual(loader.queuedFileByteCount, 0)
    }

    func testHeaderHashIsCanonicalDelimitedAndDoesNotExposeHeaders() {
        let first = readerImageRequestKey(url: "https://reader.test/page", headers: ["Cookie": "private-value", "Accept": "image/*"], width: 100)
        let reordered = readerImageRequestKey(url: "https://reader.test/page", headers: ["accept": "image/*", "cookie": "private-value"], width: 100)
        XCTAssertEqual(first, reordered)
        XCTAssertEqual(first.count, 64)
        XCTAssertFalse(first.contains("private-value"))
        XCTAssertNotEqual(first, readerImageRequestKey(url: "https://reader.test/page", headers: ["cookie": "changed", "accept": "image/*"], width: 100))
        XCTAssertNotEqual(first, readerImageRequestKey(url: "https://reader.test/page", headers: ["cookie": "private-value", "accept": "image/*"], width: 200))
        XCTAssertNotEqual(readerImageRequestKey(url: "x", headers: ["ab": "c"], width: 1),
                          readerImageRequestKey(url: "x", headers: ["a": "bc"], width: 1))
    }

    func testDefaultCacheConfigurationDisablesDeadUrlCacheInFavorOfDiskCache() {
        let configuration = ReaderImageLoader.defaultConfiguration()
        XCTAssertEqual(configuration.requestCachePolicy, .reloadIgnoringLocalCacheData)
        XCTAssertNil(configuration.urlCache)
        XCTAssertFalse(configuration.httpShouldSetCookies)
        XCTAssertNil(configuration.httpCookieStorage)
        XCTAssertEqual(configuration.httpCookieAcceptPolicy, .never)
        XCTAssertNil(configuration.urlCredentialStorage)
        XCTAssertEqual(configuration.timeoutIntervalForRequest, 30)
        XCTAssertEqual(ReaderImageDiskCache.defaultMaxBytes, 250 * 1024 * 1024)
    }

    @MainActor
    func testUntrustedHostStripsSensitiveHeadersWhileKeepingSafeHeaders() {
        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport)
        let headers = [
            "Cookie": "cf_clearance=secret",
            "Authorization": "Bearer secret",
            "Proxy-Authorization": "Basic secret",
            "Referer": "https://trusted.test/",
            "User-Agent": "KiraTest/1.0",
        ]
        loader.load(url: "https://evil.test/page.jpg", headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
        let foreignRequest = transport.transfer(0).request
        XCTAssertNil(foreignRequest.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(foreignRequest.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(foreignRequest.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(foreignRequest.httpShouldHandleCookies)
        XCTAssertEqual(foreignRequest.value(forHTTPHeaderField: "Referer"), "https://trusted.test/")
        XCTAssertEqual(foreignRequest.value(forHTTPHeaderField: "User-Agent"), "KiraTest/1.0")

        loader.load(url: "https://sub.trusted.test/page.jpg", headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
        let subdomainRequest = transport.transfer(1).request
        XCTAssertNil(subdomainRequest.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(subdomainRequest.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(subdomainRequest.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(subdomainRequest.httpShouldHandleCookies)

        loader.load(url: "https://trusted.test/page.jpg", headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
        let trustedRequest = transport.transfer(2).request
        XCTAssertEqual(trustedRequest.value(forHTTPHeaderField: "Cookie"), "cf_clearance=secret")
        XCTAssertEqual(trustedRequest.value(forHTTPHeaderField: "Authorization"), "Bearer secret")
        XCTAssertEqual(trustedRequest.value(forHTTPHeaderField: "Proxy-Authorization"), "Basic secret")
    }

    @MainActor
    func testUppercaseSchemeAndCleartextHttpHeaderSanitization() {
        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport)
        let headers = [
            "Cookie": "cf_clearance=secret",
            "Authorization": "Bearer secret",
            "Proxy-Authorization": "Basic secret",
            "Referer": "https://trusted.test/",
            "User-Agent": "KiraTest/1.0",
        ]

        loader.load(url: "HTTPS://trusted.test/page.jpg", headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
        let upperHttpsTrusted = transport.transfer(0).request
        XCTAssertEqual(upperHttpsTrusted.value(forHTTPHeaderField: "Cookie"), "cf_clearance=secret")
        XCTAssertEqual(upperHttpsTrusted.value(forHTTPHeaderField: "Authorization"), "Bearer secret")
        XCTAssertEqual(upperHttpsTrusted.value(forHTTPHeaderField: "Proxy-Authorization"), "Basic secret")

        loader.load(url: "HTTPS://evil.test/page.jpg", headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
        let upperHttpsUntrusted = transport.transfer(1).request
        XCTAssertNil(upperHttpsUntrusted.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(upperHttpsUntrusted.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(upperHttpsUntrusted.value(forHTTPHeaderField: "Proxy-Authorization"))
        XCTAssertFalse(upperHttpsUntrusted.httpShouldHandleCookies)

        for cleartextURL in ["http://trusted.test/page.jpg", "HTTP://trusted.test/page-2.jpg"] {
            let idx = transport.taskCount
            loader.load(url: cleartextURL, headers: headers, trustedHosts: ["trusted.test"], targetWidthPx: 100) { _ in }
            let req = transport.transfer(idx).request
            XCTAssertNil(req.value(forHTTPHeaderField: "Cookie"), cleartextURL)
            XCTAssertNil(req.value(forHTTPHeaderField: "Authorization"), cleartextURL)
            XCTAssertNil(req.value(forHTTPHeaderField: "Proxy-Authorization"), cleartextURL)
            XCTAssertFalse(req.httpShouldHandleCookies, cleartextURL)
            XCTAssertEqual(req.value(forHTTPHeaderField: "Referer"), "https://trusted.test/", cleartextURL)
            XCTAssertEqual(req.value(forHTTPHeaderField: "User-Agent"), "KiraTest/1.0", cleartextURL)
        }
    }

    @MainActor
    func testLocalURLConfinesReadsToAllowedLocalRoots() throws {
        let files = try ReaderTestFiles()
        let allowedDir = files.root.appendingPathComponent("allowed", isDirectory: true)
        let forbiddenDir = files.root.appendingPathComponent("forbidden", isDirectory: true)
        try files.manager.createDirectory(at: allowedDir, withIntermediateDirectories: true)
        try files.manager.createDirectory(at: forbiddenDir, withIntermediateDirectories: true)

        let allowedFile = allowedDir.appendingPathComponent("page.png")
        let forbiddenFile = forbiddenDir.appendingPathComponent("secret.png")
        let symlinkEscape = allowedDir.appendingPathComponent("escape.png")
        try ReaderTestFiles.png.write(to: allowedFile)
        try ReaderTestFiles.png.write(to: forbiddenFile)
        try files.manager.createSymbolicLink(at: symlinkEscape, withDestinationURL: forbiddenFile)

        let transport = ReaderFakePageTransport()
        let image = readerTestImage()
        let loader = ReaderImageLoader(transport: transport, allowedLocalRoots: [allowedDir]) { url, _ in
            XCTAssertEqual(url.standardizedFileURL.resolvingSymlinksInPath().path,
                           allowedFile.standardizedFileURL.resolvingSymlinksInPath().path,
                           "decoder must never receive a file outside allowedLocalRoots")
            return image
        }

        XCTAssertNotNil(loader.localAspect(allowedFile.path))
        let allowedDone = expectation(description: "allowed local image loads")
        loader.load(url: allowedFile.absoluteString, headers: [:], targetWidthPx: 100) { result in
            XCTAssertTrue(result === image)
            allowedDone.fulfill()
        }
        wait(for: [allowedDone], timeout: 5)

        let traversalPath = allowedDir.path + "/../forbidden/secret.png"
        let rejectedPaths = [
            forbiddenFile.path,
            forbiddenFile.absoluteString,
            traversalPath,
            symlinkEscape.path,
            symlinkEscape.absoluteString,
        ]
        for rejected in rejectedPaths {
            XCTAssertNil(loader.localAspect(rejected), "localAspect must reject \(rejected)")
            let done = expectation(description: "reject \(rejected)")
            loader.load(url: rejected, headers: [:], targetWidthPx: 100) { result in
                XCTAssertNil(result, "load must reject \(rejected)")
                done.fulfill()
            }
            wait(for: [done], timeout: 5)
        }
        XCTAssertEqual(transport.taskCount, 0)
    }

    @MainActor
    func testCbzPageUriDecodesStoreSliceDirectlyAndEnforcesRootConfinement() throws {
        let files = try ReaderTestFiles()
        let allowedDir = files.root.appendingPathComponent("manga", isDirectory: true)
        let forbiddenDir = files.root.appendingPathComponent("outside", isDirectory: true)
        try files.manager.createDirectory(at: allowedDir, withIntermediateDirectories: true)
        try files.manager.createDirectory(at: forbiddenDir, withIntermediateDirectories: true)

        let prefix = Data(repeating: 0x50, count: 64)
        let payload = ReaderTestFiles.png
        let suffix = Data(repeating: 0x00, count: 32)
        var archiveData = Data()
        archiveData.append(prefix)
        archiveData.append(payload)
        archiveData.append(suffix)

        let allowedCbz = allowedDir.appendingPathComponent("chapter_1.cbz")
        let forbiddenCbz = forbiddenDir.appendingPathComponent("secret.cbz")
        let notCbz = allowedDir.appendingPathComponent("raw.bin")
        try archiveData.write(to: allowedCbz)
        try archiveData.write(to: forbiddenCbz)
        try archiveData.write(to: notCbz)

        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport, allowedLocalRoots: [allowedDir])

        func cbzUri(_ url: URL, offset: Int = prefix.count, size: Int = payload.count) -> String {
            var comps = URLComponents()
            comps.scheme = "cbz"
            comps.host = "page"
            comps.queryItems = [
                URLQueryItem(name: "path", value: url.path),
                URLQueryItem(name: "entry", value: "001.png"),
                URLQueryItem(name: "offset", value: "\(offset)"),
                URLQueryItem(name: "size", value: "\(size)"),
                URLQueryItem(name: "mime", value: "image/png"),
            ]
            return comps.string!
        }

        let validUri = cbzUri(allowedCbz)
        XCTAssertNotNil(loader.localAspect(validUri))
        let loaded = expectation(description: "valid cbz slice decodes")
        loader.load(url: validUri, headers: [:], targetWidthPx: 100) { result in
            XCTAssertNotNil(result)
            loaded.fulfill()
        }
        wait(for: [loaded], timeout: 5)

        let rejectedUris = [
            cbzUri(forbiddenCbz),
            cbzUri(notCbz),
            cbzUri(allowedCbz, offset: archiveData.count + 10, size: 10),
            cbzUri(allowedCbz, offset: 0, size: 0),
        ]
        for rejected in rejectedUris {
            XCTAssertNil(loader.localAspect(rejected), "localAspect must reject \(rejected)")
            let done = expectation(description: "reject \(rejected)")
            loader.load(url: rejected, headers: [:], targetWidthPx: 100) { result in
                XCTAssertNil(result, "load must reject \(rejected)")
                done.fulfill()
            }
            wait(for: [done], timeout: 5)
        }
        XCTAssertEqual(transport.taskCount, 0)
    }
}
