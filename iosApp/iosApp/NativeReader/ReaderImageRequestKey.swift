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
    return trustedHosts.contains { declared in
        let normalized = declared.trimmingCharacters(in: .whitespaces).lowercased()
        return !normalized.isEmpty && raw == normalized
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

func readerSanitizedHeaders(_ headers: [String: String], for url: URL, trustedHosts: Set<String>) -> [String: String] {
    if readerIsHostTrusted(url.host, trustedHosts: trustedHosts) { return headers }
    return headers.filter { !readerIsSensitiveHeader($0.key) }
}

func readerSanitizedRedirectRequest(
    _ request: URLRequest,
    from previousURL: URL? = nil,
    originalURL: URL? = nil,
    trustedHosts: Set<String>
) -> URLRequest {
    let downgraded = readerIsSchemeDowngrade(from: previousURL, to: request.url)
        || readerIsSchemeDowngrade(from: originalURL, to: request.url)
    let portChanged: Bool = {
        guard let next = request.url else { return false }
        let nextPort = readerEffectivePort(for: next)
        let prevChanged = previousURL.map { readerEffectivePort(for: $0) != nextPort } ?? false
        let origChanged = originalURL.map { readerEffectivePort(for: $0) != nextPort } ?? false
        return prevChanged || origChanged
    }()
    if !downgraded, !portChanged, let url = request.url, readerIsHostTrusted(url.host, trustedHosts: trustedHosts) {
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

/// Stable ordering also makes duplicate differently-cased HTTP fields deterministic at URLRequest.
func readerSortedHeaders(_ headers: [String: String]) -> [(key: String, value: String)] {
    headers.sorted {
        let lhs = $0.key.lowercased(), rhs = $1.key.lowercased()
        return lhs == rhs ? $0.key < $1.key : lhs < rhs
    }
}
