import Foundation
import ObjectiveC
import Synchronization

public struct ChatHTTPResponse: Sendable {
  public var status = 200
  fileprivate var didDeliver: (@Sendable () -> Void)?
  public var body: String
  var threadCursor: ThreadSnapshotCursor?
  public var headers = ["Content-Type": "application/json"]

  public init(
    status: Int = 200, body: String,
    headers: [String: String] = ["Content-Type": "application/json"]
  ) {
    self.status = status
    self.body = body
    self.headers = headers
  }

  public init(status: Int, errorCode: String, message: String) {
    struct Failure: Encodable {
      let error: [String: String]
      let minimumSupportedVersion: String?
    }
    let failure = Failure(
      error: ["code": errorCode, "message": message],
      minimumSupportedVersion: status == 426 ? "5.0.0" : nil)
    // All fields are strings, including the compatibility middleware's version.
    try! self.init(status: status, json: failure)
  }
  /// Empty pages are still scoped reads. Reject other operations and unknown cursor fields.
  public static func emptyThreadChanges(_ request: URLRequest) throws -> Self {
    try listEventsResponse(request, path: "/api/chat-threads/events", events: [])
  }

  public static func emptyProjectChanges(_ request: URLRequest) throws -> Self {
    try listEventsResponse(request, path: "/api/projects/events", events: [])
  }

  public static func emptyIndicators(_ request: URLRequest) throws -> Self {
    guard matchesChatRequest(request, method: "GET", path: "/api/indicators")
    else { throw URLError(.unsupportedURL) }
    return Self(body: #"{"threads":{},"unreadAt":{}}"#)
  }

  public static var noReadMarker: Self { Self(body: #"{"lastReadAt":null}"#) }

  public static func createdThread(id: String, createdAt: String) throws -> Self {
    let thread: [String: String?] = [
      "id": id, "createdAt": createdAt, "title": nil, "selectedModel": nil, "serviceTier": nil
    ]
    return try Self(status: 201, json: thread)
  }

  public static func threadMetadata(
    id: String, title: String? = nil, selectedModel: String? = nil,
    modelSettings: [String: [String: String]] = [:],
    computerUseHostID: String? = nil, cloudBrowserEnabled: Bool = false
  ) -> Self {
    let metadata: [String: Any] = [
      "id": id, "title": title as Any? ?? NSNull(),
      "selectedModel": selectedModel as Any? ?? NSNull(), "modelSettings": modelSettings,
      "serviceTier": NSNull(), "pinnedAt": NSNull(), "archived": false, "muted": false,
      "workspace": NSNull(), "computerUseHostId": computerUseHostID as Any? ?? NSNull(),
      "cloudBrowserEnabled": cloudBrowserEnabled
    ]
    // Only strings, booleans, nulls and string-keyed dictionaries are serialized.
    return Self(body: try! JSONSerialization.string(withJSONObject: metadata))
  }

  public static func accessFailure(_ status: Int, message: String) throws -> Self {
    let code: String
    switch status {
    case 401: code = "UNAUTHORIZED"
    case 403: code = "FORBIDDEN"
    case 404: code = "NOT_FOUND"
    case 426: code = "IOS_UPDATE_REQUIRED"
    default: throw URLError(.unsupportedURL)
    }
    return Self(status: status, errorCode: code, message: message)
  }

  public init<Value: Encodable>(
    status: Int = 200, didDeliver: (@Sendable () -> Void)? = nil, json: Value,
    headers: [String: String] = ["Content-Type": "application/json"]
  ) throws {
    let body = try JSONEncoder().encodeString(json)
    self.init(status: status, body: body, headers: headers)
    self.didDeliver = didDeliver
  }
}

/// HTTP boundary fixture. Production decoding, pagination, and commands remain real.
public final class ChatHTTPFixture: Sendable {
  public static let userID = "user_fixture"
  public static let workspaceID = "org_fixture"

  public typealias Handler = @Sendable (URLRequest) async throws -> ChatHTTPResponse
  public let baseURL: URL
  public let clientVersion: String
  public let session: URLSession

  /// Enforce the credential boundary before a route can mutate or return server state.
  /// Signed downloads share the session but must not receive first-party headers.
  public static func scopedAPI(
    version: String,
    acceptsBearer: @escaping @Sendable (String) -> Bool = { $0 == "Bearer local-test-session" },
    handler: @escaping Handler
  ) -> Handler {
    { request in
      let authorization = request.value(forHTTPHeaderField: "Authorization")
      let client = request.value(forHTTPHeaderField: "X-Client-Type")
      let build = request.value(forHTTPHeaderField: "X-Client-Version")
      guard let url = request.url else { throw URLError(.unsupportedURL) }
      if url.path.hasPrefix("/api/") {
        guard let authorization, acceptsBearer(authorization), client == "iOS", build == version
        else { throw URLError(.unsupportedURL) }
      } else {
        guard authorization == nil, client == nil, build == nil,
          request.value(forHTTPHeaderField: "X-Client-Session-Id") == nil
        else { throw URLError(.unsupportedURL) }
      }
      return try await handler(request)
    }
  }

  public init(
    clientVersion: String = "1.2.3",
    onUnhandledRequest: @escaping @Sendable (String) -> Void,
    onHandledRequest: (@Sendable (URLRequest) -> Void)? = nil, handler: @escaping Handler
  ) {
    self.clientVersion = clientVersion
    let fixtureHost = UUID().uuidString.lowercased() + ".example.invalid"
    baseURL = URL(string: "https://" + fixtureHost)!
    ChatFixtureURLProtocol.handlers.withLock {
      $0[fixtureHost] = ChatFixtureURLProtocol.Route(
        handler: Self.servingThreadSnapshots(version: clientVersion, handler: handler),
        report: onUnhandledRequest, onHandled: onHandledRequest)
    }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ChatFixtureURLProtocol.self]
    configuration.httpAdditionalHeaders = [ChatFixtureURLProtocol.ownerHeader: fixtureHost]
    session = URLSession(configuration: configuration)
    let lifetimeKey = UnsafeRawPointer(
      bitPattern: UInt(bitPattern: ObjectIdentifier(ChatFixtureSessionLifetime.self)))!
    objc_setAssociatedObject(
      session, lifetimeKey, ChatFixtureSessionLifetime(host: fixtureHost),
      .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
  }

  deinit {
    session.invalidateAndCancel()
  }
}

private final class ChatFixtureSessionLifetime: Sendable {
  let host: String

  init(host: String) { self.host = host }

  deinit {
    // A retained invalidated session can still construct a deferred protocol.
    // Its route belongs to the session's lifetime, not its invalidation callback.
    _ = ChatFixtureURLProtocol.handlers.withLock { $0.removeValue(forKey: host) }
  }
}

// URLProtocol's SDK conformance is unchecked; all mutable shared state is behind Mutex.
private final class ChatFixtureURLProtocol: URLProtocol, @unchecked Sendable {
  struct Route: Sendable {
    let handler: ChatHTTPFixture.Handler
    let report: @Sendable (String) -> Void
    let onHandled: (@Sendable (URLRequest) -> Void)?
  }
  static let ownerHeader = "X-Okou-Test-Fixture"
  static let handlers = Mutex<[String: Route]>([:])
  private struct Loading: Sendable {
    var task: Task<Void, Never>?
    var stopped = false
  }
  private let loading = Mutex(Loading())
  private let owner: String
  private let route: Route?

  override init(
    request: URLRequest, cachedResponse: CachedURLResponse?, client: URLProtocolClient?
  ) {
    let owner = request.value(forHTTPHeaderField: Self.ownerHeader) ?? request.url?.host ?? ""
    self.owner = owner
    route = Self.handlers.withLock { $0[owner] }
    super.init(request: request, cachedResponse: cachedResponse, client: client)
  }

  override static func canInit(with request: URLRequest) -> Bool {
    guard let url = request.url, let scheme = url.scheme, ["http", "https"].contains(scheme) else {
      return false
    }
    return !ChatFileHTTPServer.owns(url)
  }

  override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }

  override func startLoading() {
    // Retain request ownership from protocol creation, before deferred loading
    // can race session invalidation. Cancellation and task publication are atomic.
    loading.withLock { state in
      guard !state.stopped else { return }
      state.task = Task { @Sendable [self] in
        await deliverResponse(owner: owner, route: route)
      }
    }
  }

  private func deliverResponse(owner: String, route: Route?) async {
    guard !Task.isCancelled else { return }
    let description =
      "Unhandled fixture request: \(request.httpMethod ?? "GET") \(request.url?.absoluteString ?? "<missing URL>")"
    do {
      guard let url = request.url, let route, url.host == owner else {
        if let route {
          route.report(description + " [fixture owner \(owner); URL origin mismatch]")
        } else {
          for (registeredHost, registeredRoute) in Self.handlers.withLock({ Array($0) }) {
            registeredRoute.report(
              description
                + " [no live route for owner \(owner); reported to fixture \(registeredHost)]")
          }
        }
        throw URLError(.unsupportedURL, userInfo: [NSLocalizedDescriptionKey: description])
      }
      var forwarded = request
      forwarded.setValue(nil, forHTTPHeaderField: Self.ownerHeader)
      let result: ChatHTTPResponse
      do {
        let validated = try validatedFixtureAPIRequest(forwarded)
        result = try await route.handler(validated)
        do {
          try validateFixtureHistoryResponse(result, to: validated)
        } catch {
          route.report(description + " [history response violates the requested page]")
          throw error
        }
        route.onHandled?(validated)
      } catch let error as URLError where error.code == .unsupportedURL {
        route.report(description + " [owned handler rejected request for fixture \(owner)]")
        throw error
      }
      try Task.checkCancellation()
      guard
        let response = HTTPURLResponse(
          url: url, statusCode: result.status,
          httpVersion: "HTTP/1.1", headerFields: result.headers)
      else { throw URLError(.badServerResponse) }
      guard let client else { return }
      client.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client.urlProtocol(self, didLoad: Data(result.body.utf8))
      client.urlProtocolDidFinishLoading(self)
      result.didDeliver?()
    } catch {
      guard !Task.isCancelled else { return }
      client?.urlProtocol(self, didFailWithError: error)
    }
  }

  override func stopLoading() {
    let task = loading.withLock { state in
      state.stopped = true
      let task = state.task
      state.task = nil
      return task
    }
    task?.cancel()
  }
}

/// Match the operation and its complete query before serving a response or advancing test state.
public func matchesChatRequest(
  _ request: URLRequest, method: String, path: String, query: [String: String] = [:]
) -> Bool {
  guard request.httpMethod == method, let url = request.url, url.path == path,
    let parts = URLComponents(url: url, resolvingAgainstBaseURL: false)
  else { return false }
  let items = parts.queryItems ?? []
  return items.count == query.count
    && query.allSatisfy { name, value in
      items.contains(URLQueryItem(name: name, value: value))
    }
}

public func requireListSnapshotRead(_ request: URLRequest) throws {
  guard matchesChatRequest(request, method: "GET", path: "/api/chat-threads/snapshot") else {
    throw URLError(.unsupportedURL)
  }
}

public func runUsageRequestIDs(
  _ request: URLRequest, threadID: String, allowedIDs: Set<String>? = nil
) throws -> [String] {
  guard matchesChatRequest(request, method: "POST", path: "/api/chat-threads/\(threadID)/usage"),
    let body = try? JSONDecoder().decode([String: [String]].self, from: chatRequestBody(request)),
    body.count == 1, let ids = body["chatEventIds"], (1...100).contains(ids.count),
    !ids.contains(""), ids == Set(ids).sorted(),
    allowedIDs.map({ Set(ids).isSubset(of: $0) }) ?? true
  else { throw URLError(.unsupportedURL) }
  return ids
}

public func requireRunUsageRequest(
  _ request: URLRequest, threadID: String, runIDs: [String]
) throws {
  guard try runUsageRequestIDs(request, threadID: threadID) == runIDs else {
    throw URLError(.unsupportedURL)
  }
}

public func chatRequestBody(_ request: URLRequest) -> Data {
  if let data = request.httpBody { return data }
  guard let stream = request.httpBodyStream else { return Data() }
  stream.open()
  defer { stream.close() }
  var result = Data()
  var buffer = [UInt8](repeating: 0, count: 4096)
  while stream.hasBytesAvailable {
    let count = stream.read(&buffer, maxLength: buffer.count)
    if count <= 0 { break }
    result.append(contentsOf: buffer.prefix(count))
  }
  return result
}

/// The follow-up API accepts a single UUID in an authenticated POST to the owning thread.
public func followupRequestEventID(_ request: URLRequest, threadID: String) throws -> String {
  guard matchesChatRequest(request, method: "POST", path: "/api/chat-threads/\(threadID)/followup"),
    request.value(forHTTPHeaderField: "Authorization") == "Bearer local-test-session",
    let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
    body.count == 1, let id = body["userEventId"]
  else { throw URLError(.unsupportedURL) }
  guard isAPIUUID(id) else { throw URLError(.unsupportedURL) }
  return id
}

/// A chat event fixture may only acknowledge writes to the conversation it serves.
public func requireChatEventTarget(_ request: URLRequest, threadID: String) throws {
  struct Target: Decodable { let threadId: String }
  guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
    let target = try? JSONDecoder().decode(Target.self, from: chatRequestBody(request)),
    target.threadId == threadID
  else { throw URLError(.unsupportedURL) }
}

/// The API accepts RFC UUIDs, including the nil and max UUIDs.
public func isAPIUUID(_ id: String) -> Bool {
  let value = id.lowercased()
  return value == "00000000-0000-0000-0000-000000000000"
    || value == "ffffffff-ffff-ffff-ffff-ffffffffffff"
    || value.wholeMatch(
      of: #/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil
}

public func unavailableFollowupResponse(_ request: URLRequest, threadID: String) throws
  -> ChatHTTPResponse
{
  let id = try followupRequestEventID(request, threadID: threadID)
  return ChatHTTPResponse(body: #"{"userEventId":"\#(id)","followup":null,"status":"unavailable"}"#)
}

/// A connected personal-subscription row in a `/api/v2/models` response.
public struct SubscriptionRunModel {
  public let model: String
  public let providerType: String
  public var serviceTier: String?
  public var availability = "available"

  public init(
    model: String, providerType: String, serviceTier: String? = nil,
    availability: String = "available"
  ) {
    self.model = model
    self.providerType = providerType
    self.serviceTier = serviceTier
    self.availability = availability
  }
}

/// `/api/v2/models` fixture: saved preference plus Auto and connected subscription rows.
public func userModelsResponse(
  preference: String =
    #"{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null}"#,
  subscriptions: [SubscriptionRunModel] = []
) -> ChatHTTPResponse {
  let auto = #"{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"}"#
  let rows = subscriptions.map { row -> String in
    let provider: String
    switch row.providerType {
    case "claude-code-oauth-token": provider = "claude"
    case "codex-oauth-token": provider = "codex"
    case "antigravity": provider = "antigravity"
    case "grok": provider = "grok"
    default: provider = "built-in"
    }
    let availability =
      row.availability == "available" ? "" : #","availability":"\#(row.availability)""#
    let tiers = row.serviceTier.map { #","tiers":["\#($0)"]"# } ?? ""
    return """
      {"id":"\(row.model)","name":"\(row.model)","shortName":"\(row.model)","provider":"\(provider)"\(availability),\
      "efforts":["low","medium","high"],"defaultEffort":"medium"\(tiers)}
      """
  }
  return ChatHTTPResponse(
    body: "{\"preference\":\(preference),\"models\":[\(([auto] + rows).joined(separator: ","))]}"
  )
}

/// Holds one HTTP response until the caller releases it or the request is cancelled.
/// Finishing the stream before wait starts also releases the waiter.
public final class HTTPResponseGate: Sendable {
  private let signal = AsyncStream<Void>.makeStream()
  public init() {}

  public func open() { signal.continuation.finish() }

  public func wait() async {
    for await _ in signal.stream { return }
  }
}
