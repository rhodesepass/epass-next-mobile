import Foundation
import CryptoKit

struct PassIssue: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

func objectJSON(_ data: Data) throws -> [String: Any] {
    guard let result = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
        throw PassIssue("设备返回的数据格式无效")
    }
    return result
}

extension Data {
    var passHex: String { map { String(format: "%02x", $0) }.joined() }
    var passDigest: String { Data(SHA256.hash(data: self)).passHex }

    func leValue(_ offset: Int, _ size: Int) -> Int {
        self[(startIndex + offset)..<(startIndex + offset + size)].reversed().reduce(0) { $0 << 8 | Int($1) }
    }

    mutating func appendLE(_ value: Int, _ size: Int) {
        for i in 0..<size { append(UInt8(truncatingIfNeeded: value >> (i * 8))) }
    }
}

final class DirectSession: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
}

/// Keep the token only for the lifetime of this device's management session.
final class PassHTTP {
    let origin: URL
    private let token: String
    var displayKey: String { token }
    private let session: URLSession

    init(address: String, token: String) throws {
        let raw = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parts = URLComponents(string: raw.contains("://") ? raw : "http://" + raw),
              let url = parts.url, ["http", "https"].contains(parts.scheme),
              let host = parts.host, parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, ["", "/"].contains(parts.path),
              (1...65535).contains(parts.port ?? 80) else { throw PassIssue("请输入有效的局域网设备地址") }
        let ip = host.split(separator: ".").compactMap { UInt8($0) }
        guard ip.count == 4, ip.map(String.init).joined(separator: ".") == host,
              ip[0] == 10 || (ip[0] == 172 && (16...31).contains(ip[1])) ||
              (ip[0] == 192 && ip[1] == 168) else { throw PassIssue("请输入设备的私有 IPv4 地址") }
        guard token.utf8.count == 32, token.allSatisfy(\.isHexDigit) else {
            throw PassIssue("会话令牌应为 32 位十六进制数")
        }
        self.token = token
        origin = url
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.allowsCellularAccess = false
        config.httpMaximumConnectionsPerHost = 1
        config.connectionProxyDictionary = [:]
        session = URLSession(configuration: config, delegate: DirectSession(), delegateQueue: nil)
    }

    @MainActor private(set) var fileBatch = 1
    @MainActor private(set) var fileFrame = 1948

    func invalidate() { session.invalidateAndCancel() }
    deinit { invalidate() }

    func displayUpgradeRequest() -> Data {
        let authority = (origin.host ?? "") + (origin.port.map { ":\($0)" } ?? "")
        return Data("POST /v1/stream/display HTTP/1.1\r\nHost: \(authority)\r\nAuthorization: Bearer \(token)\r\nContent-Length: 0\r\n\r\n".utf8)
    }

    @MainActor func verify(timeout: TimeInterval = 6) async throws {
        let challenge = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        var proof = URLRequest(url: origin.appendingPathComponent("v1/hotspot-proof"), timeoutInterval: timeout)
        proof.cachePolicy = .reloadIgnoringLocalCacheData
        proof.setValue(challenge, forHTTPHeaderField: "X-Epass-Challenge")
        let (result, response) = try await session.data(for: proof)
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              result == Data(Data((token + challenge).utf8).passDigest.utf8) else {
            throw PassIssue("未通过设备身份验证，请检查 Wi-Fi 和会话令牌")
        }
        let caps = try await objectJSON(request("GET", "capabilities", timeout: timeout))
        guard caps["protocol"] as? Int == 1 else { throw PassIssue("设备管理协议不兼容") }
        fileBatch = min(16, max(1, caps["files_batch"] as? Int ?? 1))
        fileFrame = fileBatch == 1 ? 1948 : min(7168, max(1948, caps["files_burst_size"] as? Int ?? 1948))
    }

    func request(_ method: String, _ path: String, _ data: Data? = nil, limit: Int = 8192, timeout: TimeInterval = 65) async throws -> Data {
        var req = URLRequest(url: origin.appendingPathComponent("v1/" + path), timeoutInterval: timeout)
        req.httpMethod = method
        // Leave a socket available for the display upgrade from the ReplayKit process.
        if path == "capabilities" { req.setValue("close", forHTTPHeaderField: "Connection") }
        req.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        if let data {
            req.httpBody = data
            req.setValue(path == "control" ? "text/plain" : "application/octet-stream", forHTTPHeaderField: "Content-Type")
        }
        let (result, response) = try await session.data(for: req)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200...299).contains(code) else { throw PassIssue("设备请求失败，HTTP \(code)") }
        guard result.count <= limit else { throw PassIssue("设备响应过长") }
        return result
    }
}
