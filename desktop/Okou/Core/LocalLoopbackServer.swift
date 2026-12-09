import CryptoKit
import Foundation
@preconcurrency import Network
import Security

public struct LocalLoopbackEndpoint: Equatable, Sendable {
  public let port: Int
  public let token: String

  public init(port: Int, token: String) {
    self.port = port
    self.token = token
  }
}

/// Loopback-only HTTP server on 127.0.0.1 for zero-hop same-machine directory browsing
/// and `@` workspace file search from the Okou web app.
public actor LocalLoopbackServer {
  private static let preferredPort: UInt16 = 43_127
  private static let maxRequestBytes = 32 * 1024

  private let directories: DirectoryBrowser
  private let fileIndex: WorkspaceFileIndex
  private let appVersion: String
  private let queue = DispatchQueue(label: "ai.okou.desktop.loopback-server")

  private var listener: NWListener?
  private var endpoint: LocalLoopbackEndpoint?
  private var hostId: String?
  private var workspacePathsById: [String: String] = [:]

  public init(
    directories: DirectoryBrowser,
    fileIndex: WorkspaceFileIndex,
    appVersion: String
  ) {
    self.directories = directories
    self.fileIndex = fileIndex
    self.appVersion = appVersion
  }

  public func start() async -> LocalLoopbackEndpoint? {
    if let endpoint {
      return endpoint
    }
    let token = Self.generateToken()
    if let started = await startListener(preferredPort: Self.preferredPort, token: token) {
      self.endpoint = started
      return started
    }
    if let started = await startListener(preferredPort: nil, token: token) {
      self.endpoint = started
      return started
    }
    return nil
  }

  public func stop() async {
    listener?.cancel()
    listener = nil
    endpoint = nil
    hostId = nil
    workspacePathsById.removeAll()
    await fileIndex.stopAll()
  }

  public func currentEndpoint() -> LocalLoopbackEndpoint? {
    endpoint
  }

  public func setHostId(_ id: String?) {
    hostId = id
  }

  public func updateWorkspaces(_ mapping: [String: String]) {
    workspacePathsById = mapping
  }

  private func startListener(
    preferredPort: UInt16?,
    token: String
  ) async -> LocalLoopbackEndpoint? {
    let parameters = NWParameters.tcp
    parameters.requiredLocalEndpoint = NWEndpoint.hostPort(
      host: .ipv4(.loopback),
      port: preferredPort.flatMap(NWEndpoint.Port.init(rawValue:)) ?? .any
    )
    guard let listener = try? NWListener(using: parameters) else {
      return nil
    }

    let readyPort: Int? = await withCheckedContinuation { continuation in
      final class ResumeOnce: @unchecked Sendable {
        private let lock = NSLock()
        private var resumed = false
        private let continuation: CheckedContinuation<Int?, Never>
        init(_ continuation: CheckedContinuation<Int?, Never>) {
          self.continuation = continuation
        }
        func resume(_ value: Int?) {
          lock.lock()
          defer { lock.unlock() }
          guard !resumed else { return }
          resumed = true
          continuation.resume(returning: value)
        }
      }
      let gate = ResumeOnce(continuation)
      listener.stateUpdateHandler = { state in
        switch state {
        case .ready:
          gate.resume(listener.port.map { Int($0.rawValue) })
        case .failed, .cancelled:
          gate.resume(nil)
        default:
          break
        }
      }
      listener.newConnectionHandler = { [weak self] connection in
        Task { await self?.handleConnection(connection) }
      }
      listener.start(queue: queue)
    }

    guard let readyPort else {
      listener.cancel()
      return nil
    }
    self.listener = listener
    return LocalLoopbackEndpoint(port: readyPort, token: token)
  }

  private func handleConnection(_ connection: NWConnection) {
    connection.start(queue: queue)
    connection.receive(minimumIncompleteLength: 1, maximumLength: Self.maxRequestBytes) {
      [weak self] data, _, _, error in
      guard let self, error == nil, let data, !data.isEmpty else {
        connection.cancel()
        return
      }
      Task {
        let responseData = await self.processRequest(data)
        connection.send(
          content: responseData,
          completion: .contentProcessed { _ in
            connection.cancel()
          })
      }
    }
  }

  private func processRequest(_ data: Data) async -> Data {
    guard let parsed = Self.parseHTTPRequest(data) else {
      return Self.httpResponse(status: 400, origin: nil, body: .object(["error": .string("bad_request")]))
    }
    guard let origin = parsed.headers["origin"], Self.isAllowedOrigin(origin) else {
      return Self.httpResponse(status: 403, origin: nil, body: .object(["error": .string("origin_forbidden")]))
    }

    if parsed.method == "OPTIONS" {
      return Self.preflightResponse(origin: origin)
    }
    guard parsed.method == "GET" else {
      return Self.httpResponse(status: 405, origin: origin, body: .object(["error": .string("method_not_allowed")]))
    }

    guard
      let expectedToken = endpoint?.token,
      let authHeader = parsed.headers["authorization"],
      authHeader.hasPrefix("Bearer "),
      Self.constantTimeEquals(String(authHeader.dropFirst(7)), expectedToken)
    else {
      return Self.httpResponse(status: 401, origin: origin, body: .object(["error": .string("unauthorized")]))
    }

    switch parsed.path {
    case "/ping":
      return Self.httpResponse(
        status: 200,
        origin: origin,
        body: .object([
          "hostId": hostId.map(JSONValue.string) ?? .null,
          "appVersion": .string(appVersion),
        ])
      )

    case "/directories":
      let rawPath = parsed.query["path"]
      let result = await directories.list(path: rawPath, budget: 10)
      if result["status"].string == "succeeded", let listing = result["result"].object {
        return Self.httpResponse(status: 200, origin: origin, body: .object(listing))
      }
      let code = result["error"]["code"].string ?? "failed"
      let message = result["error"]["message"].string ?? "Unable to list directory"
      let status = code == "permission_denied" ? 403 : code == "invalid_arguments" ? 404 : 500
      return Self.httpResponse(
        status: status,
        origin: origin,
        body: .object(["error": .object(["code": .string(code), "message": .string(message)])])
      )

    case "/files/search":
      guard let workspaceId = parsed.query["workspaceId"], !workspaceId.isEmpty else {
        return Self.httpResponse(
          status: 400,
          origin: origin,
          body: .object(["error": .string("missing_workspace_id")])
        )
      }
      guard let workspacePath = workspacePathsById[workspaceId] else {
        return Self.httpResponse(
          status: 404,
          origin: origin,
          body: .object(["error": .string("workspace_not_found")])
        )
      }
      let query = parsed.query["q"] ?? ""
      let limit = parsed.query["limit"].flatMap(Int.init) ?? 30
      let result = await fileIndex.search(workspacePath: workspacePath, query: query, limit: limit)
      return Self.httpResponse(status: 200, origin: origin, body: result.jsonValue)

    default:
      return Self.httpResponse(status: 404, origin: origin, body: .object(["error": .string("not_found")]))
    }
  }

  private struct ParsedHTTPRequest {
    let method: String
    let path: String
    let query: [String: String]
    let headers: [String: String]
  }

  private static func parseHTTPRequest(_ data: Data) -> ParsedHTTPRequest? {
    guard let text = String(data: data, encoding: .utf8) else { return nil }
    let lines = text.components(separatedBy: "\r\n")
    guard let requestLine = lines.first else { return nil }
    let parts = requestLine.split(separator: " ")
    guard parts.count >= 2 else { return nil }
    let method = String(parts[0])
    let target = String(parts[1])

    var headers: [String: String] = [:]
    for line in lines.dropFirst() {
      if line.isEmpty { break }
      guard let colon = line.firstIndex(of: ":") else { continue }
      let key = String(line[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
      let value = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
      headers[key] = value
    }

    guard let components = URLComponents(string: "http://127.0.0.1" + target) else {
      return nil
    }
    var query: [String: String] = [:]
    for item in components.queryItems ?? [] {
      query[item.name] = item.value ?? ""
    }
    return ParsedHTTPRequest(
      method: method,
      path: components.path,
      query: query,
      headers: headers
    )
  }

  private static func isAllowedOrigin(_ origin: String) -> Bool {
    guard let url = URL(string: origin), let scheme = url.scheme?.lowercased(),
      let host = url.host?.lowercased()
    else {
      return false
    }
    if scheme == "https" {
      if host == "app.okou.ai" || host == "okou.ai" || host.hasSuffix(".okou.ai")
        || host.hasSuffix(".vm0.ai") || host.hasSuffix(".vm0.dev")
      {
        return true
      }
      return false
    }
    if scheme == "http" && (host == "localhost" || host == "127.0.0.1") {
      return true
    }
    return false
  }

  private static func preflightResponse(origin: String) -> Data {
    let response = [
      "HTTP/1.1 204 No Content",
      "Access-Control-Allow-Origin: \(origin)",
      "Access-Control-Allow-Methods: GET, OPTIONS",
      "Access-Control-Allow-Headers: Authorization, Content-Type",
      "Access-Control-Allow-Private-Network: true",
      "Access-Control-Max-Age: 600",
      "Vary: Origin",
      "Connection: close",
      "",
      "",
    ].joined(separator: "\r\n")
    return Data(response.utf8)
  }

  private static func httpResponse(status: Int, origin: String?, body: JSONValue) -> Data {
    let reason: String
    switch status {
    case 200: reason = "OK"
    case 400: reason = "Bad Request"
    case 401: reason = "Unauthorized"
    case 403: reason = "Forbidden"
    case 404: reason = "Not Found"
    case 405: reason = "Method Not Allowed"
    default: reason = "Internal Server Error"
    }
    let bodyData = (try? JSONEncoder().encode(body)) ?? Data("{}".utf8)
    var headers = [
      "HTTP/1.1 \(status) \(reason)",
      "Content-Type: application/json; charset=utf-8",
      "Content-Length: \(bodyData.count)",
      "Cache-Control: no-store",
      "Connection: close",
    ]
    if let origin {
      headers.append("Access-Control-Allow-Origin: \(origin)")
      headers.append("Access-Control-Allow-Private-Network: true")
      headers.append("Vary: Origin")
    }
    var out = Data((headers.joined(separator: "\r\n") + "\r\n\r\n").utf8)
    out.append(bodyData)
    return out
  }

  private static func generateToken() -> String {
    var bytes = [UInt8](repeating: 0, count: 32)
    _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
    return bytes.map { String(format: "%02x", $0) }.joined()
  }

  private static func constantTimeEquals(_ lhs: String, _ rhs: String) -> Bool {
    let a = Array(lhs.utf8)
    let b = Array(rhs.utf8)
    guard a.count == b.count else { return false }
    var diff: UInt8 = 0
    for index in 0..<a.count {
      diff |= a[index] ^ b[index]
    }
    return diff == 0
  }
}
