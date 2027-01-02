import CryptoKit
import Foundation

/// Protocol seam so ReaderImageLoader tests can isolate or inject a bounded LRU disk cache.
protocol ReaderImageDiskCaching: AnyObject {
    /// Returns the cached file URL if present, updating its LRU timestamp on access.
    func cachedFileURL(forKey key: String) -> URL?

    /// Atomically moves `temporaryURL` into the cache under `SHA256(key)` and evicts LRU entries
    /// above the configured byte cap. Returns the persistent cached file URL on success.
    func store(from temporaryURL: URL, forKey key: String) -> URL?

    /// Removes a single cached image entry from disk (e.g. when decode validation fails).
    func remove(forKey key: String)

    /// Removes every cached image file from disk.
    func clear()
}

/// Bounded file-backed LRU disk cache under `Caches/kira_reader_images` for `URLSessionDownloadTask`
/// image files (replacing the ineffective `URLCache` that iOS ignores for download tasks).
///
/// Entries are keyed by `SHA256(readerImageRequestKey)` and moved atomically from transport temp
/// files via `FileManager.moveItem`. Both hits and writes refresh the file's modification timestamp
/// so eviction removes least-recently-used pages first.
final class ReaderImageDiskCache: ReaderImageDiskCaching {
    static let defaultMaxBytes: Int64 = 250 * 1024 * 1024
    static let directoryName = "kira_reader_images"
    static let shared = ReaderImageDiskCache()

    let directory: URL
    let maxBytes: Int64
    private let fileManager: FileManager
    private let lock = NSLock()
    private let nowProvider: () -> Date
    /// Lazily seeded running total of cached bytes; avoids O(N) directory `stat()` scans on every write.
    private var cachedTotalBytes: Int64?

    init(
        directory: URL = ReaderImageDiskCache.defaultDirectory(),
        maxBytes: Int64 = ReaderImageDiskCache.defaultMaxBytes,
        fileManager: FileManager = .default,
        nowProvider: @escaping () -> Date = Date.init
    ) {
        precondition(maxBytes > 0)
        self.directory = directory
        self.maxBytes = maxBytes
        self.fileManager = fileManager
        self.nowProvider = nowProvider
    }

    static func defaultDirectory(fileManager: FileManager = .default) -> URL {
        let base = fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? fileManager.temporaryDirectory
        return base.appendingPathComponent(directoryName, isDirectory: true)
    }

    static func fileName(forKey key: String) -> String {
        let digest = SHA256.hash(data: Data(key.utf8))
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        return "\(hex).img"
    }

    func cachedFileURL(forKey key: String) -> URL? {
        lock.lock()
        defer { lock.unlock() }
        let target = directory.appendingPathComponent(Self.fileName(forKey: key), isDirectory: false)
        guard isRegularNonEmptyFile(target) else { return nil }
        try? fileManager.setAttributes([.modificationDate: nowProvider()], ofItemAtPath: target.path)
        return target
    }

    func store(from temporaryURL: URL, forKey key: String) -> URL? {
        lock.lock()
        defer { lock.unlock() }
        do {
            try ensureDirectory()
            var runningTotal = ensureTotalBytesLocked()
            let target = directory.appendingPathComponent(Self.fileName(forKey: key), isDirectory: false)
            if fileManager.fileExists(atPath: target.path) {
                let previousSize = regularFileSize(target)
                if (try? fileManager.removeItem(at: target)) != nil {
                    runningTotal = max(0, runningTotal - previousSize)
                }
            }
            try fileManager.moveItem(at: temporaryURL, to: target)
            try? fileManager.setAttributes(
                [.posixPermissions: 0o600, .modificationDate: nowProvider()],
                ofItemAtPath: target.path
            )
            runningTotal += regularFileSize(target)
            cachedTotalBytes = runningTotal
            if runningTotal > maxBytes {
                evictIfNeeded(protecting: target.lastPathComponent)
            }
            return target
        } catch {
            cachedTotalBytes = nil
            try? fileManager.removeItem(at: temporaryURL)
            return nil
        }
    }

    func remove(forKey key: String) {
        lock.lock()
        defer { lock.unlock() }
        let target = directory.appendingPathComponent(Self.fileName(forKey: key), isDirectory: false)
        guard fileManager.fileExists(atPath: target.path) else { return }
        let removedSize = regularFileSize(target)
        if (try? fileManager.removeItem(at: target)) != nil, let current = cachedTotalBytes {
            cachedTotalBytes = max(0, current - removedSize)
        }
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        cachedTotalBytes = 0
        guard let entries = try? fileManager.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: nil,
            options: []
        ) else {
            return
        }
        for entry in entries {
            try? fileManager.removeItem(at: entry)
        }
    }

    func totalSizeBytes() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        let total = listEntries().reduce(Int64(0)) { $0 + $1.size }
        cachedTotalBytes = total
        return total
    }

    private func ensureTotalBytesLocked() -> Int64 {
        if let current = cachedTotalBytes { return current }
        let total = listEntries().reduce(Int64(0)) { $0 + $1.size }
        cachedTotalBytes = total
        return total
    }

    private func regularFileSize(_ url: URL) -> Int64 {
        guard let attrs = try? fileManager.attributesOfItem(atPath: url.path),
              attrs[.type] as? FileAttributeType == .typeRegular,
              let size = attrs[.size] as? NSNumber else {
            return 0
        }
        return max(0, size.int64Value)
    }

    private func ensureDirectory() throws {
        try fileManager.createDirectory(
            at: directory,
            withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700]
        )
    }

    private func isRegularNonEmptyFile(_ url: URL) -> Bool {
        guard let attrs = try? fileManager.attributesOfItem(atPath: url.path),
              attrs[.type] as? FileAttributeType == .typeRegular,
              let size = attrs[.size] as? NSNumber else {
            return false
        }
        return size.int64Value > 0
    }

    private struct CacheEntry {
        let url: URL
        let size: Int64
        let modifiedAt: Date
    }

    private func listEntries() -> [CacheEntry] {
        let keys: [URLResourceKey] = [.isRegularFileKey, .fileSizeKey, .contentModificationDateKey]
        guard let urls = try? fileManager.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: keys,
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }
        return urls.compactMap { url in
            guard let values = try? url.resourceValues(forKeys: Set(keys)),
                  values.isRegularFile == true else {
                return nil
            }
            let size = Int64(values.fileSize ?? 0)
            let modified = values.contentModificationDate ?? .distantPast
            return CacheEntry(url: url, size: size, modifiedAt: modified)
        }
    }

    private func evictIfNeeded(protecting protectedFileName: String) {
        let entries = listEntries()
        var total = entries.reduce(Int64(0)) { $0 + $1.size }
        guard total > maxBytes else {
            cachedTotalBytes = total
            return
        }
        let sorted = entries.sorted { lhs, rhs in
            if lhs.modifiedAt != rhs.modifiedAt {
                return lhs.modifiedAt < rhs.modifiedAt
            }
            return lhs.url.lastPathComponent < rhs.url.lastPathComponent
        }
        for entry in sorted where total > maxBytes {
            if entry.url.lastPathComponent == protectedFileName { continue }
            if (try? fileManager.removeItem(at: entry.url)) != nil {
                total -= entry.size
            }
        }
        cachedTotalBytes = max(0, total)
    }
}
