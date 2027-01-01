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

    private func writeTempFile(name: String, byteCount: Int, fill: UInt8) throws -> URL {
        let url = rootDir.appendingPathComponent(name)
        try Data(repeating: fill, count: byteCount).write(to: url)
        return url
    }
}
