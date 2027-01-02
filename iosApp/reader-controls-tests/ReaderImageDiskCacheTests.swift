import Foundation
import XCTest

final class ReaderImageDiskCacheTests: XCTestCase {
    private var rootDir: URL!

    override func setUpWithError() throws {
        try super.setUpWithError()
        rootDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kira-disk-cache-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: rootDir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let rootDir = rootDir {
            try? FileManager.default.removeItem(at: rootDir)
        }
        try super.tearDownWithError()
    }

    func testStoreHitAndClearRoundTrip() throws {
        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("cache"), maxBytes: 1024)
        let key = readerImageRequestKey(url: "https://cdn.example/p1.jpg", headers: [:], width: 800)

        XCTAssertNil(cache.cachedFileURL(forKey: key))

        let tempFile = try writeTempFile(name: "download-1.partial", byteCount: 128, fill: 0x2A)
        let stored = cache.store(from: tempFile, forKey: key)
        XCTAssertNotNil(stored)
        XCTAssertFalse(FileManager.default.fileExists(atPath: tempFile.path), "store must move temp file atomically")

        let hit = cache.cachedFileURL(forKey: key)
        XCTAssertEqual(hit?.path, stored?.path)
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(hit)).count, 128)
        XCTAssertEqual(cache.totalSizeBytes(), 128)

        cache.clear()
        XCTAssertNil(cache.cachedFileURL(forKey: key))
        XCTAssertEqual(cache.totalSizeBytes(), 0)
    }

    func testLruEvictionRefreshesRecencyOnAccessAndEvictsLeastRecentlyUsed() throws {
        var now = Date(timeIntervalSince1970: 1_000)
        let cache = ReaderImageDiskCache(
            directory: rootDir.appendingPathComponent("lru"),
            maxBytes: 250,
            nowProvider: {
                now = now.addingTimeInterval(10)
                return now
            }
        )

        let keyA = "key-a"
        let keyB = "key-b"
        let keyC = "key-c"

        XCTAssertNotNil(cache.store(from: try writeTempFile(name: "a.tmp", byteCount: 100, fill: 1), forKey: keyA))
        XCTAssertNotNil(cache.store(from: try writeTempFile(name: "b.tmp", byteCount: 100, fill: 2), forKey: keyB))
        XCTAssertEqual(cache.totalSizeBytes(), 200)

        // Touch A so B becomes the least-recently-used entry.
        XCTAssertNotNil(cache.cachedFileURL(forKey: keyA))

        // Storing C (100 bytes) pushes total to 300 > 250 -> B must be evicted, A and C retained.
        XCTAssertNotNil(cache.store(from: try writeTempFile(name: "c.tmp", byteCount: 100, fill: 3), forKey: keyC))

        XCTAssertNotNil(cache.cachedFileURL(forKey: keyA), "recently accessed entry A must survive eviction")
        XCTAssertNil(cache.cachedFileURL(forKey: keyB), "least-recently-used entry B must be evicted")
        XCTAssertNotNil(cache.cachedFileURL(forKey: keyC), "newly stored entry C must survive")
        XCTAssertEqual(cache.totalSizeBytes(), 200)
    }

    @MainActor
    func testReaderImageLoaderServesSubsequentLoadFromDiskCacheWithoutRedownloading() throws {
        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("loader"), maxBytes: 4096)
        let files = try ReaderTestFiles()
        let transport = ReaderFakePageTransport()
        let image = readerTestImage()
        let loader = ReaderImageLoader(transport: transport, diskCache: cache, fileDecoder: { _, _ in image })

        let firstDone = expectation(description: "first download")
        loader.load(url: "https://reader.test/p1.jpg", headers: [:], targetWidthPx: 100) { result in
            XCTAssertTrue(result === image)
            firstDone.fulfill()
        }
        XCTAssertTrue(transport.waitForTaskCount(1))
        transport.complete(0, with: try files.owned())
        wait(for: [firstDone], timeout: 5)
        XCTAssertEqual(transport.taskCount, 1)

        // Create a fresh loader backed by the same disk cache (simulating cold restart / memory purge).
        let secondTransport = ReaderFakePageTransport()
        let secondLoader = ReaderImageLoader(transport: secondTransport, diskCache: cache, fileDecoder: { _, _ in image })
        let diskHit = expectation(description: "disk cache hit")
        secondLoader.load(url: "https://reader.test/p1.jpg", headers: [:], targetWidthPx: 100) { result in
            XCTAssertTrue(result === image)
            diskHit.fulfill()
        }
        wait(for: [diskHit], timeout: 5)
        XCTAssertEqual(secondTransport.taskCount, 0, "disk cache hit must not issue a network download")
    }

    func testRemoveDeletesEntryAndUpdatesTotalBytes() throws {
        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("remove"), maxBytes: 1024)
        let keyA = "remove-a"
        let keyB = "remove-b"
        XCTAssertNotNil(cache.store(from: try writeTempFile(name: "ra.tmp", byteCount: 100, fill: 1), forKey: keyA))
        XCTAssertNotNil(cache.store(from: try writeTempFile(name: "rb.tmp", byteCount: 150, fill: 2), forKey: keyB))
        XCTAssertEqual(cache.totalSizeBytes(), 250)

        cache.remove(forKey: keyA)
        XCTAssertNil(cache.cachedFileURL(forKey: keyA))
        XCTAssertNotNil(cache.cachedFileURL(forKey: keyB))
        XCTAssertEqual(cache.totalSizeBytes(), 150)
    }

    @MainActor
    func testHtmlOrCorruptDownloadDoesNotPoisonDiskCache() throws {
        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("no-poison"), maxBytes: 4096)
        let files = try ReaderTestFiles()
        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport, diskCache: cache)

        let firstFailed = expectation(description: "html 200 fails decode")
        loader.load(url: "https://reader.test/challenge.jpg", headers: [:], targetWidthPx: 100) { result in
            XCTAssertNil(result)
            firstFailed.fulfill()
        }
        XCTAssertTrue(transport.waitForTaskCount(1))
        transport.complete(0, with: try files.owned(Data("<html>challenge</html>".utf8)))
        wait(for: [firstFailed], timeout: 5)
        XCTAssertEqual(cache.totalSizeBytes(), 0, "invalid HTML response must never be persisted to disk cache")

        // Retry must hit the network and succeed when valid image bytes arrive.
        let retrySucceeded = expectation(description: "retry downloads valid image")
        loader.load(url: "https://reader.test/challenge.jpg", headers: [:], targetWidthPx: 100) { result in
            XCTAssertNotNil(result)
            retrySucceeded.fulfill()
        }
        XCTAssertTrue(transport.waitForTaskCount(2))
        transport.complete(1, with: try files.owned(ReaderTestFiles.png))
        wait(for: [retrySucceeded], timeout: 5)
        XCTAssertGreaterThan(cache.totalSizeBytes(), 0)
    }

    @MainActor
    func testCorruptDiskCacheEntryIsEvictedAndFallsBackToNetworkOnce() throws {
        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("corrupt-fallback"), maxBytes: 4096)
        let files = try ReaderTestFiles()
        let url = "https://reader.test/corrupt.jpg"
        let diskKey = readerImageDiskCacheKey(url: url, headers: [:])
        let corruptTmp = rootDir.appendingPathComponent("corrupt.partial")
        try Data("<html>stale-corrupt</html>".utf8).write(to: corruptTmp)
        XCTAssertNotNil(cache.store(from: corruptTmp, forKey: diskKey))

        let transport = ReaderFakePageTransport()
        let loader = ReaderImageLoader(transport: transport, diskCache: cache)
        let recovered = expectation(description: "falls back to network on corrupt disk hit")
        loader.load(url: url, headers: [:], targetWidthPx: 100) { result in
            XCTAssertNotNil(result)
            recovered.fulfill()
        }
        XCTAssertTrue(transport.waitForTaskCount(1), "corrupt disk hit must evict and fall back to network")
        transport.complete(0, with: try files.owned(ReaderTestFiles.png))
        wait(for: [recovered], timeout: 5)
        XCTAssertEqual(transport.taskCount, 1)

        // Fresh loader must now get a valid disk hit without hitting the network.
        let secondTransport = ReaderFakePageTransport()
        let secondLoader = ReaderImageLoader(transport: secondTransport, diskCache: cache)
        let diskHit = expectation(description: "repaired disk cache hit")
        secondLoader.load(url: url, headers: [:], targetWidthPx: 100) { result in
            XCTAssertNotNil(result)
            diskHit.fulfill()
        }
        wait(for: [diskHit], timeout: 5)
        XCTAssertEqual(secondTransport.taskCount, 0)
    }

    @MainActor
    func testDiskCacheKeyIsWidthIndependentSoZoomAndRotationReuseCachedFile() throws {
        let url = "https://reader.test/zoomable.jpg"
        let headers = ["Referer": "https://reader.test/"]
        XCTAssertEqual(
            readerImageDiskCacheKey(url: url, headers: headers),
            readerImageDiskCacheKey(url: url, headers: ["referer": "https://reader.test/"])
        )
        XCTAssertNotEqual(
            readerImageRequestKey(url: url, headers: headers, width: 400),
            readerImageRequestKey(url: url, headers: headers, width: 1000)
        )

        let cache = ReaderImageDiskCache(directory: rootDir.appendingPathComponent("width-sharing"), maxBytes: 4096)
        let files = try ReaderTestFiles()
        let transport1 = ReaderFakePageTransport()
        let image = readerTestImage()
        let loader1 = ReaderImageLoader(transport: transport1, diskCache: cache, fileDecoder: { _, _ in image })

        let initialDone = expectation(description: "initial width 400 download")
        loader1.load(url: url, headers: headers, targetWidthPx: 400) { result in
            XCTAssertTrue(result === image)
            initialDone.fulfill()
        }
        XCTAssertTrue(transport1.waitForTaskCount(1))
        transport1.complete(0, with: try files.owned())
        wait(for: [initialDone], timeout: 5)
        XCTAssertEqual(transport1.taskCount, 1)

        let transport2 = ReaderFakePageTransport()
        let loader2 = ReaderImageLoader(transport: transport2, diskCache: cache, fileDecoder: { _, _ in image })
        let zoomedDone = expectation(description: "zoomed width 1000 reuses disk file")
        loader2.load(url: url, headers: headers, targetWidthPx: 1000) { result in
            XCTAssertTrue(result === image)
            zoomedDone.fulfill()
        }
        wait(for: [zoomedDone], timeout: 5)
        XCTAssertEqual(transport2.taskCount, 0, "changing targetWidthPx must reuse the cached raw file")
    }

    private func writeTempFile(name: String, byteCount: Int, fill: UInt8) throws -> URL {
        let url = rootDir.appendingPathComponent(name)
        try Data(repeating: fill, count: byteCount).write(to: url)
        return url
    }
}
