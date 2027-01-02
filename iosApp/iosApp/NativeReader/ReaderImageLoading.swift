import UIKit

/// The native reader uses per-header requests, OS-streamed temporary files, a bounded file-backed
/// LRU disk cache (`ReaderImageDiskCache` under `Caches/kira_reader_images`), and file-backed ImageIO.
/// Duplicate URL/headers/width requests coalesce, but every subscriber has an independent cancel token.
/// Queued decodes retain neither response Data nor a file owner: cancelling their last subscriber
/// releases their file immediately. Active native decodes release ownership when ImageIO returns.
final class ReaderImageLoader: ReaderImageLoading {
    static let shared = ReaderImageLoader()

    private let transport: ReaderPageDownloading
    private let diskCache: ReaderImageDiskCaching?
    private let bytePolicy: ReaderPageBytePolicy
    private let memoryCache = NSCache<NSString, UIImage>()
    private let aspectCache = NSCache<NSString, NSNumber>()
    /// Bounded decode queue (max 3 concurrent native ImageIO slots) — avoids GCD thread explosion
    /// from blocking a `.concurrent` DispatchQueue on a semaphore.
    private let decodeOperationQueue: OperationQueue
    /// Dedicated serial background queue for disk-cache lookups so `cellForItemAt` never stalls the
    /// main thread on filesystem I/O or `ReaderImageDiskCache.lock`.
    private let diskLookupQueue = DispatchQueue(label: "me.manga.kira.reader.disk-lookup", qos: .userInitiated)
    private let allowedLocalRootPrefixes: [String]
    private let fileDecoder: ((URL, CGFloat) -> UIImage?)?
    private let requests = ReaderImageRequests()

    /// Disk bytes awaiting a decode slot, not bytes in an encoded in-memory queue.
    var queuedFileByteCount: Int64 { requests.queuedFileByteCount }

    init(transport: ReaderPageDownloading? = nil,
         diskCache: ReaderImageDiskCaching? = nil,
         bytePolicy: ReaderPageBytePolicy = ReaderPageBytePolicy(),
         decodeQueue: DispatchQueue? = nil,
         allowedLocalRoots: [URL] = ReaderImageLoader.defaultAllowedLocalRoots(),
         fileDecoder: ((URL, CGFloat) -> UIImage?)? = nil) {
        self.bytePolicy = bytePolicy
        self.transport = transport ?? ReaderPageTransport(configuration: Self.defaultConfiguration(), policy: bytePolicy)
        // Use the shared file-backed LRU cache in production; injected fake transports opt into a
        // disk cache explicitly so unit tests remain isolated from host Caches/.
        self.diskCache = diskCache ?? (transport == nil ? ReaderImageDiskCache.shared : nil)
        let opQueue = OperationQueue()
        opQueue.name = "me.manga.kira.reader.decode"
        opQueue.qualityOfService = .userInitiated
        opQueue.maxConcurrentOperationCount = 3
        if let decodeQueue = decodeQueue {
            opQueue.underlyingQueue = decodeQueue
        }
        self.decodeOperationQueue = opQueue
        self.allowedLocalRootPrefixes = allowedLocalRoots.map(Self.canonicalDirectoryPrefix)
        self.fileDecoder = fileDecoder
        configureMemoryCache()
        NotificationCenter.default.addObserver(self, selector: #selector(purgeMemoryCache),
                                               name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        requests.cancelAll()
        decodeOperationQueue.cancelAllOperations()
        // URLSession retains its delegate; explicit invalidation breaks that transport/session cycle.
        transport.invalidate()
    }

    static func defaultAllowedLocalRoots(fileManager: FileManager = .default) -> [URL] {
        var roots: [URL] = []
        if let documents = fileManager.urls(for: .documentDirectory, in: .userDomainMask).first {
            roots.append(documents.appendingPathComponent("manga", isDirectory: true))
            roots.append(documents.appendingPathComponent("downloads", isDirectory: true))
        }
        if let caches = fileManager.urls(for: .cachesDirectory, in: .userDomainMask).first {
            roots.append(caches.appendingPathComponent("cbz_extract", isDirectory: true))
            #if DEBUG
            roots.append(caches.appendingPathComponent("ui_fixtures", isDirectory: true))
            #endif
        }
        #if DEBUG
        roots.append(fileManager.temporaryDirectory)
        #endif
        return roots
    }

    static func defaultConfiguration() -> URLSessionConfiguration {
        let config = URLSessionConfiguration.default
        // URLSessionDownloadTask does not read or populate URLCache; ReaderImageDiskCache is the
        // single bounded 250 MB file-backed LRU disk cache under Caches/kira_reader_images.
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        // Isolate session cookie/credential state so external sources/repos cannot leak cookies
        // into process-global HTTPCookieStorage.shared or poison cache keys.
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.httpCookieAcceptPolicy = .never
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 30
        return config
    }

    private func configureMemoryCache() {
        let memory = ProcessInfo.processInfo.physicalMemory
        let megabytes = memory < 2 * 1024 * 1024 * 1024 ? 64 : (memory <= 4 * 1024 * 1024 * 1024 ? 128 : 256)
        memoryCache.totalCostLimit = megabytes * 1024 * 1024
    }

    @objc private func purgeMemoryCache() { memoryCache.removeAllObjects() }

    /// Clears in-memory bitmaps, cached aspects, and the file-backed LRU disk cache (called by
    /// Settings -> Clear Cache through `ReaderNativeBridge`).
    func clearAllCaches() {
        memoryCache.removeAllObjects()
        aspectCache.removeAllObjects()
        diskCache?.clear()
    }

    /// Header-only aspect for local layout, never media-validation or cache-publication authority.
    func localAspect(_ url: String) -> CGFloat? {
        let key = url as NSString
        if let cached = aspectCache.object(forKey: key) { return CGFloat(cached.doubleValue) }
        if isCbzPageUri(url) {
            guard let slice = parseCbzPageSlice(url),
                  let data = ReaderImageDecode.readByteSlice(
                      fileURL: slice.fileURL,
                      offset: slice.offset,
                      size: slice.size,
                      maxBytes: bytePolicy.limit
                  ),
                  let aspect = ReaderImageDecode.localAspect(data: data) else { return nil }
            aspectCache.setObject(NSNumber(value: Double(aspect)), forKey: key)
            return aspect
        }
        guard let file = localURL(url), (try? bytePolicy.fileSize(file)) != nil else { return nil }
        guard let aspect = ReaderImageDecode.localAspect(fileURL: file) else { return nil }
        aspectCache.setObject(NSNumber(value: Double(aspect)), forKey: key)
        return aspect
    }

    /// Completion is always main-thread. A main-thread memory-cache hit completes synchronously and
    /// returns ""; other loads return an independent subscriber token, including off-main cache hits.
    @discardableResult
    func load(url: String, headers: [String: String], trustedHosts: Set<String> = [], targetWidthPx: CGFloat,
              onProgress: ((Double) -> Void)? = nil, completion: @escaping (UIImage?) -> Void) -> String {
        let effectiveHeaders: [String: String]
        if let remote = URL(string: url),
           let scheme = remote.scheme?.lowercased(),
           scheme == "https" || scheme == "http" {
            effectiveHeaders = readerSanitizedHeaders(headers, for: remote, trustedHosts: trustedHosts)
        } else {
            effectiveHeaders = headers
        }
        let memoryKey = readerImageRequestKey(url: url, headers: effectiveHeaders, width: targetWidthPx)
        if Thread.isMainThread, let cached = memoryCache.object(forKey: memoryKey as NSString) { completion(cached); return "" }
        let registration = requests.register(key: memoryKey, progress: onProgress, completion: completion)
        let owner = registration.token
        guard registration.isOwner else { return "\(owner)" }
        let finish: (UIImage?) -> Void = { [weak self] image in self?.finish(image, key: memoryKey, owner: owner) }
        if let cached = memoryCache.object(forKey: memoryKey as NSString) { finish(cached); return "\(owner)" }
        guard targetWidthPx.isFinite, targetWidthPx > 0 else { finish(nil); return "\(owner)" }
        if isCbzPageUri(url) {
            guard let slice = parseCbzPageSlice(url) else { finish(nil); return "\(owner)" }
            decodeCbzSlice(slice, memoryKey: memoryKey, owner: owner, width: targetWidthPx, finish: finish)
        } else if isLocalPathCandidate(url) {
            guard let file = localURL(url) else { finish(nil); return "\(owner)" }
            decodeLocal(file, memoryKey: memoryKey, owner: owner, width: targetWidthPx, finish: finish)
        } else if let cache = diskCache {
            let diskKey = readerImageDiskCacheKey(url: url, headers: effectiveHeaders)
            let requests = self.requests
            diskLookupQueue.async { [weak self] in
                guard let self = self, requests.isActive(key: memoryKey, owner: owner) else { return }
                if let cachedFile = cache.cachedFileURL(forKey: diskKey) {
                    self.decodeCached(
                        cachedFile, cache: cache, url: url, headers: effectiveHeaders,
                        trustedHosts: trustedHosts, memoryKey: memoryKey, diskKey: diskKey,
                        owner: owner, width: targetWidthPx, finish: finish
                    )
                } else {
                    self.download(
                        url, headers: effectiveHeaders, trustedHosts: trustedHosts,
                        memoryKey: memoryKey, diskKey: diskKey, owner: owner,
                        width: targetWidthPx, finish: finish
                    )
                }
            }
        } else {
            let diskKey = readerImageDiskCacheKey(url: url, headers: effectiveHeaders)
            download(url, headers: effectiveHeaders, trustedHosts: trustedHosts,
                     memoryKey: memoryKey, diskKey: diskKey, owner: owner,
                     width: targetWidthPx, finish: finish)
        }
        return "\(owner)"
    }

    func cancel(token: String) { requests.cancel(token: token) }

    private func download(_ url: String, headers: [String: String], trustedHosts: Set<String>,
                          memoryKey: String, diskKey: String, owner: Int,
                          width: CGFloat, finish: @escaping (UIImage?) -> Void) {
        guard let remote = URL(string: url),
              let scheme = remote.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else { finish(nil); return }
        var request = URLRequest(url: remote)
        let sanitizedHeaders = readerSanitizedHeaders(headers, for: remote, trustedHosts: trustedHosts)
        if scheme != "https" || !readerIsHostTrusted(remote.host, trustedHosts: trustedHosts) {
            request.httpShouldHandleCookies = false
        }
        for (name, value) in readerSortedHeaders(sanitizedHeaders) { request.setValue(value, forHTTPHeaderField: name) }
        let registry = requests
        let task = transport.task(for: request, trustedHosts: trustedHosts, progress: { [weak registry] fraction in
            registry?.reportProgress(fraction, key: memoryKey, owner: owner)
        }, completion: { [weak self] result in
            switch result {
            case .failure: finish(nil)
            case .success(let file):
                guard let self = self, self.requests.store(file: file, key: memoryKey, owner: owner) else { file.discard(); return }
                self.decodePending(memoryKey: memoryKey, diskKey: diskKey, owner: owner, width: width, finish: finish)
            }
        })
        guard let task = task else { finish(nil); return }
        if requests.attach(task: task, key: memoryKey, owner: owner) { task.resume() }
    }

    private func decodePending(memoryKey: String, diskKey: String, owner: Int, width: CGFloat,
                               finish: @escaping (UIImage?) -> Void) {
        let requests = self.requests
        decodeOperationQueue.addOperation { [weak self] in
            guard requests.isActive(key: memoryKey, owner: owner) else { return }
            guard let self = self, let file = requests.takeFile(key: memoryKey, owner: owner) else { return }
            defer { file.discard() }
            // Decode and validate BEFORE persisting into ReaderImageDiskCache so HTML 200 challenges,
            // truncated JPEGs, or corrupt PNGs can never poison the disk cache.
            guard let image = self.decode(file.url, width: width) else {
                finish(nil)
                return
            }
            if let cache = self.diskCache,
               requests.isActive(key: memoryKey, owner: owner),
               let claimed = file.claimForMove() {
                _ = cache.store(from: claimed, forKey: diskKey)
            }
            finish(image)
        }
    }

    private func decodeCached(_ cachedFile: URL, cache: ReaderImageDiskCaching,
                              url: String, headers: [String: String], trustedHosts: Set<String>,
                              memoryKey: String, diskKey: String, owner: Int, width: CGFloat,
                              finish: @escaping (UIImage?) -> Void) {
        let requests = self.requests
        decodeOperationQueue.addOperation { [weak self] in
            guard let self = self, requests.isActive(key: memoryKey, owner: owner) else { return }
            if let image = self.decode(cachedFile, width: width) {
                finish(image)
                return
            }
            // Stale, evicted, or corrupt disk-cache entry: purge it and fall back to network once.
            cache.remove(forKey: diskKey)
            guard requests.isActive(key: memoryKey, owner: owner) else { return }
            self.download(url, headers: headers, trustedHosts: trustedHosts,
                          memoryKey: memoryKey, diskKey: diskKey, owner: owner,
                          width: width, finish: finish)
        }
    }

    private func decodeLocal(_ file: URL, memoryKey: String, owner: Int, width: CGFloat,
                             finish: @escaping (UIImage?) -> Void) {
        let requests = self.requests
        decodeOperationQueue.addOperation { [weak self] in
            guard let self = self, requests.isActive(key: memoryKey, owner: owner) else { return }
            // Downloaded chapter files are borrowed. Never delete them here.
            finish(self.decode(file, width: width))
        }
    }

    private func decodeCbzSlice(_ slice: CbzPageSlice, memoryKey: String, owner: Int, width: CGFloat,
                                finish: @escaping (UIImage?) -> Void) {
        let requests = self.requests
        decodeOperationQueue.addOperation { [weak self] in
            guard let self = self, requests.isActive(key: memoryKey, owner: owner) else { return }
            guard let data = ReaderImageDecode.readByteSlice(
                fileURL: slice.fileURL,
                offset: slice.offset,
                size: slice.size,
                maxBytes: self.bytePolicy.limit
            ) else {
                finish(nil)
                return
            }
            let start = ReaderPerfLog.now()
            var image = ReaderImageDecode.downsample(data: data, targetWidthPx: width)
            #if DEBUG
            if image == nil, self.isDebugFixtureSessionActive() {
                image = UIImage(data: data)
            }
            #endif
            ReaderPerfLog.log("decode.cbz.done", "\(Int(ReaderPerfLog.ms(since: start)))ms")
            finish(image)
        }
    }

    private func decode(_ file: URL, width: CGFloat) -> UIImage? {
        #if DEBUG
        if isDebugFixtureImageFile(file), let fixtureImage = UIImage(contentsOfFile: file.path) {
            return fixtureImage
        }
        #endif
        guard (try? bytePolicy.fileSize(file)) != nil else { return nil }
        let start = ReaderPerfLog.now()
        let image: UIImage?
        if let decoder = fileDecoder { image = decoder(file, width) }
        else { image = ReaderImageDecode.downsample(fileURL: file, targetWidthPx: width) }
        ReaderPerfLog.log("decode.done", "\(Int(ReaderPerfLog.ms(since: start)))ms")
        return image
    }

    #if DEBUG
    private func isDebugFixtureImageFile(_ file: URL) -> Bool {
        guard file.isFileURL else { return false }
        let path = file.standardizedFileURL.resolvingSymlinksInPath().path
        let allowedRoots = [
            URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true),
            FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first,
        ].compactMap { $0 }.map(Self.canonicalDirectoryPrefix)
        return allowedRoots.contains { root in
            let fixturePrefix = root + "ui_fixtures/"
            return path.hasPrefix(fixturePrefix)
        }
    }

    private func isDebugFixtureSessionActive() -> Bool {
        guard let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first else {
            return false
        }
        let marker = caches.appendingPathComponent("ui_fixtures/ready.json")
        return FileManager.default.fileExists(atPath: marker.path)
    }
    #endif

    private struct CbzPageSlice {
        let fileURL: URL
        let offset: UInt64
        let size: Int
    }

    private func isCbzPageUri(_ raw: String) -> Bool {
        raw.hasPrefix("cbz://page?")
    }

    private func parseCbzPageSlice(_ raw: String) -> CbzPageSlice? {
        guard isCbzPageUri(raw),
              let comps = URLComponents(string: raw),
              comps.scheme?.lowercased() == "cbz",
              comps.host?.lowercased() == "page",
              let items = comps.queryItems else { return nil }
        var params: [String: String] = [:]
        for item in items {
            if let value = item.value {
                params[item.name] = value
            }
        }
        guard let rawPath = params["path"], !rawPath.isEmpty,
              rawPath.lowercased().hasSuffix(".cbz"),
              let offsetStr = params["offset"], let offset = UInt64(offsetStr),
              let sizeStr = params["size"], let size = Int(sizeStr),
              size > 0, Int64(size) <= bytePolicy.limit,
              let fileURL = localURL(rawPath) else { return nil }
        return CbzPageSlice(fileURL: fileURL, offset: offset, size: size)
    }

    private func finish(_ image: UIImage?, key: String, owner: Int) {
        requests.finish(key: key, owner: owner, image: image) {
            guard let image = image else { return }
            let bytes = image.size.width * image.size.height * image.scale * image.scale * 4
            guard bytes.isFinite, bytes >= 0, bytes < CGFloat(Int.max) else { return }
            memoryCache.setObject(image, forKey: key as NSString, cost: Int(bytes))
        }
    }

    private func isLocalPathCandidate(_ path: String) -> Bool {
        if path.hasPrefix("/") { return true }
        if let url = URL(string: path), url.isFileURL { return true }
        return false
    }

    private func localURL(_ path: String) -> URL? {
        let candidate: URL
        if path.hasPrefix("/") {
            candidate = URL(fileURLWithPath: path)
        } else if let url = URL(string: path), url.isFileURL {
            candidate = url
        } else {
            return nil
        }
        let resolvedPath = candidate.standardizedFileURL.resolvingSymlinksInPath().path
        guard allowedLocalRootPrefixes.contains(where: { resolvedPath.hasPrefix($0) }) else {
            return nil
        }
        return candidate
    }

    private static func canonicalDirectoryPrefix(_ url: URL) -> String {
        let standardized = url.standardizedFileURL
        let fileManager = FileManager.default
        let resolved: URL
        if fileManager.fileExists(atPath: standardized.path) {
            resolved = standardized.resolvingSymlinksInPath()
        } else {
            var pending: [String] = []
            var cursor = standardized
            while cursor.path != "/" && !fileManager.fileExists(atPath: cursor.path) {
                pending.append(cursor.lastPathComponent)
                cursor.deleteLastPathComponent()
            }
            var rebuilt = cursor.resolvingSymlinksInPath()
            for component in pending.reversed() {
                rebuilt.appendPathComponent(component)
            }
            resolved = rebuilt.standardizedFileURL
        }
        let path = resolved.path
        return path.hasSuffix("/") ? path : "\(path)/"
    }
}
