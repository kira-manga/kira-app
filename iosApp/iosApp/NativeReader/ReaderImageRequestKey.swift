import CryptoKit
import Foundation

private let readerSensitiveHeaderNames: Set<String> = [
    "cookie",
    "authorization",
    "proxy-authorization",
]

func readerIsSensitiveHeader(_ name: String) -> Bool {
    readerSensitiveHeaderNames.contains(name.trimmingCharacters(in: .whitespaces).lowercased())
}

func readerIsHostTrusted(_ host: String?, trustedHosts: Set<String>) -> Bool {
    guard let raw = host?.trimmingCharacters(in: .whitespaces).lowercased(), !raw.isEmpty else { return false }
    let normalizedHost = raw.hasSuffix(".") ? String(raw.dropLast()) : raw
    guard !normalizedHost.isEmpty else { return false }
    return trustedHosts.contains { declared in
        let trimmed = declared.trimmingCharacters(in: .whitespaces).lowercased()
        let normalized = trimmed.hasSuffix(".") ? String(trimmed.dropLast()) : trimmed
        return !normalized.isEmpty && normalizedHost == normalized
    }
}

func readerIsHostMatchingSuffix(_ host: String?, suffixes: Set<String>) -> Bool {
    guard let raw = host?.trimmingCharacters(in: .whitespaces).lowercased(), !raw.isEmpty else { return false }
    let normalizedHost = raw.hasSuffix(".") ? String(raw.dropLast()) : raw
    guard !normalizedHost.isEmpty else { return false }
    return suffixes.contains { suffix in
        let trimmed = suffix.trimmingCharacters(in: .whitespaces).lowercased()
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
        guard !trimmed.isEmpty, trimmed.contains(".") else { return false }
        return normalizedHost == trimmed || normalizedHost.hasSuffix(".\(trimmed)")
    }
}

private func readerEffectivePort(for url: URL) -> Int? {
    if let port = url.port { return port }
    switch url.scheme?.lowercased() {
    case "https": return 443
    case "http": return 80
    default: return nil
    }
}

private func readerIsSchemeDowngrade(from previousURL: URL?, to nextURL: URL?) -> Bool {
    guard let prevScheme = previousURL?.scheme?.lowercased(), prevScheme == "https" else {
        return false
    }
    return nextURL?.scheme?.lowercased() != "https"
}

func readerSanitizedHeaders(
    _ headers: [String: String],
    for url: URL,
    trustedHosts: Set<String>,
    tierBTrustedSuffixes: Set<String> = []
) -> [String: String] {
    let isHttps = url.scheme?.lowercased() == "https"
    if isHttps && readerIsHostTrusted(url.host, trustedHosts: trustedHosts) {
        return headers
    }
    _ = tierBTrustedSuffixes
    return headers.filter { !readerIsSensitiveHeader($0.key) }
}

func readerRedirectHopIsTainted(
    _ request: URLRequest,
    from previousURL: URL? = nil,
    originalURL: URL? = nil,
    trustedHosts: Set<String>
) -> Bool {
    guard let url = request.url else { return true }
    if url.scheme?.lowercased() != "https" { return true }
    let downgraded = readerIsSchemeDowngrade(from: previousURL, to: url)
        || readerIsSchemeDowngrade(from: originalURL, to: url)
    if downgraded { return true }
    let nextPort = readerEffectivePort(for: url)
    let prevChanged = previousURL.map { readerEffectivePort(for: $0) != nextPort } ?? false
    let origChanged = originalURL.map { readerEffectivePort(for: $0) != nextPort } ?? false
    if prevChanged || origChanged { return true }
    return !readerIsHostTrusted(url.host, trustedHosts: trustedHosts)
}

func readerSanitizedRedirectRequest(
    _ request: URLRequest,
    from previousURL: URL? = nil,
    originalURL: URL? = nil,
    trustedHosts: Set<String>,
    tainted: Bool = false,
    tierBTrustedSuffixes: Set<String> = []
) -> URLRequest {
    _ = tierBTrustedSuffixes
    let isTainted = tainted || readerRedirectHopIsTainted(
        request,
        from: previousURL,
        originalURL: originalURL,
        trustedHosts: trustedHosts
    )
    if !isTainted {
        return request
    }
    var sanitized = request
    if let fields = sanitized.allHTTPHeaderFields {
        for key in fields.keys where readerIsSensitiveHeader(key) {
            sanitized.setValue(nil, forHTTPHeaderField: key)
        }
    }
    sanitized.setValue(nil, forHTTPHeaderField: "Cookie")
    sanitized.setValue(nil, forHTTPHeaderField: "Authorization")
    sanitized.setValue(nil, forHTTPHeaderField: "Proxy-Authorization")
    sanitized.httpShouldHandleCookies = false
    return sanitized
}

/// Auth/header changes are a different representation, even for an unchanged URL and decode width.
/// Length-prefixes avoid delimiter collisions; only the digest enters the cache, never raw headers.
func readerImageRequestKey(url: String, headers: [String: String], width: CGFloat) -> String {
    var hash = SHA256()
    func append(_ value: String) {
        let bytes = Data(value.utf8)
        hash.update(data: Data("\(bytes.count):".utf8))
        hash.update(data: bytes)
    }
    append(url)
    append(String(Double(width)))
    for (name, value) in readerSortedHeaders(headers) {
        append(name.lowercased())
        append(value)
    }
    return hash.finalize().map { String(format: "%02x", $0) }.joined()
}

/// Disk cache stores the raw downloaded file independent of decode width so pinch-zoom, rotation,
/// and reading-mode switches reuse the cached file without re-downloading.
func readerImageDiskCacheKey(url: String, headers: [String: String]) -> String {
    var hash = SHA256()
    func append(_ value: String) {
        let bytes = Data(value.utf8)
        hash.update(data: Data("\(bytes.count):".utf8))
        hash.update(data: bytes)
    }
    append(url)
    for (name, value) in readerSortedHeaders(headers) {
        append(name.lowercased())
        append(value)
    }
    return hash.finalize().map { String(format: "%02x", $0) }.joined()
}

/// Stable ordering also makes duplicate differently-cased HTTP fields deterministic at URLRequest.
func readerSortedHeaders(_ headers: [String: String]) -> [(key: String, value: String)] {
    headers.sorted {
        let lhs = $0.key.lowercased(), rhs = $1.key.lowercased()
        return lhs == rhs ? $0.key < $1.key : lhs < rhs
    }
}
