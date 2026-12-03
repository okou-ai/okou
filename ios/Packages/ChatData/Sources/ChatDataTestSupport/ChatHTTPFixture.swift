import Foundation
import ObjectiveC
import Synchronization

public struct ChatHTTPResponse: Sendable {
  public var status = 200
  public var body: String
  public var headers = ["Content-Type": "application/json"]

  public init(
    status: Int = 200, body: String,
    headers: [String: String] = ["Content-Type": "application/json"]
  ) {
    self.status = status
    self.body = body
    self.headers = headers
  }

  public init<Value: Encodable>(
    status: Int = 200, json: Value,
    headers: [String: String] = ["Content-Type": "application/json"]
  ) throws {
    let body = try JSONEncoder().encodeString(json)
    self.init(status: status, body: body, headers: headers)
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

  public init(
    clientVersion: String = "1.2.3",
    onUnhandledRequest: @escaping @Sendable (String) -> Void, handler: @escaping Handler
  ) {
    self.clientVersion = clientVersion
    let fixtureHost = UUID().uuidString.lowercased() + ".example.invalid"
    baseURL = URL(string: "https://" + fixtureHost)!
    ChatFixtureURLProtocol.handlers.withLock {
      $0[fixtureHost] = ChatFixtureURLProtocol.Route(handler: handler, report: onUnhandledRequest)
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
        result = try await route.handler(forwarded)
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
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(result.body.utf8))
      client?.urlProtocolDidFinishLoading(self)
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
  guard request.httpMethod == "POST", request.url?.path == "/api/chat-threads/\(threadID)/followup",
    request.value(forHTTPHeaderField: "Authorization") == "Bearer local-test-session",
    let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
    body.count == 1, let id = body["userEventId"]
  else { throw URLError(.unsupportedURL) }
  let value = id.lowercased()
  guard
    value == "00000000-0000-0000-0000-000000000000"
      || value == "ffffffff-ffff-ffff-ffff-ffffffffffff"
      || value.wholeMatch(
        of: #/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil
  else { throw URLError(.unsupportedURL) }
  return id
}

public func unavailableFollowupResponse(_ request: URLRequest, threadID: String) throws
  -> ChatHTTPResponse
{
  let id = try followupRequestEventID(request, threadID: threadID)
  return ChatHTTPResponse(body: #"{"userEventId":"\#(id)","followup":null,"status":"unavailable"}"#)
}

/// `/api/model-catalog` fixture with one retired model.
public func modelCatalogResponse() -> ChatHTTPResponse {
  struct Entry {
    let model: String
    let displayName: String
    let replacedBy: String?
  }
  let entries = [
    Entry(model: "okou-1.0", displayName: "Auto", replacedBy: nil),
    Entry(model: "gpt-5.6-sol", displayName: "GPT-5.6 Sol", replacedBy: nil),
    Entry(model: "claude-opus-5-5", displayName: "Claude Opus 5.5", replacedBy: nil),
    Entry(model: "claude-opus-4-8", displayName: "Claude Opus 4.8", replacedBy: "claude-opus-5-5")
  ]
  let models = entries.enumerated().map { index, entry -> String in
    let replacement = entry.replacedBy.map { "\"\($0)\"" } ?? "null"
    return """
      {"model":"\(entry.model)","displayName":"\(entry.displayName)","sortOrder":\(index),\
      "replacedBy":\(replacement),"resolvedModel":"\(entry.replacedBy ?? entry.model)"}
      """
  }
  return ChatHTTPResponse(
    body:
      "{\"systemDefaultModel\":\"okou-1.0\",\"models\":[\(models.joined(separator: ","))],\"routes\":[]}"
  )
}

/// A connected personal-subscription row in a `/api/run-models` response.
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

/// `/api/run-models` fixture: Auto plus the member's connected subscription rows.
public func runModelsResponse(_ subscriptions: [SubscriptionRunModel] = []) -> ChatHTTPResponse {
  let auto = """
    {"model":null,"modelLabel":"Auto","modelProviderId":null,\
    "memberEffective":{"providerType":"built-in","runtimeProviderType":"openrouter-codex",\
    "credentialScope":"org","availability":"available","accountSelection":"not_applicable"}}
    """
  let rows = subscriptions.map { row -> String in
    let tier = row.serviceTier.map { "\"\($0)\"" } ?? "null"
    return """
      {"model":"\(row.model)","modelLabel":"\(row.model)","modelProviderId":null,\
      "memberEffective":{"providerType":"\(row.providerType)","runtimeProviderType":"\(row.providerType)",\
      "credentialScope":"member","availability":"\(row.availability)","accountSelection":"capture_required"},\
      "subscriptionOptions":{"efforts":["low","medium","high"],"serviceTier":\(tier)}}
      """
  }
  return ChatHTTPResponse(
    body:
      "{\"models\":[\(([auto] + rows).joined(separator: ","))]}"
  )
}
