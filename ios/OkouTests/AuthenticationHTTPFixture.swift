import ChatDataTestSupport
import Foundation
import Network
import Synchronization
import XCTest

@testable import ClerkKit
@testable import Okou

/// Isolated Clerk HTTP; SDK session restoration, decoding, and native routing stay real.
final class AuthenticationHTTPFixture: Sendable {
  private let issued = Mutex<Set<String>>([])

  func recognizes(_ authorization: String) -> Bool {
    issued.withLock { $0.contains(authorization) }
  }

  struct State {
    var userID = "user_startup_" + UUID().uuidString
    var sessionID = "sess_startup_" + UUID().uuidString
    var retiredSessionID: String?
    var activeWorkspaceID: String? = "org_one"
    var workspaceIDs = ["org_one"]
    var workspaceImages: [String: String] = [:]
    var pending = false
    var signedOut = false
    var failMemberships = false
    var failActivation = false
    var canCreateWorkspace = true
    var hasInvitation = false
    var createdWorkspaces = 0
  }

  let identityOverride = Mutex<(@Sendable (URLRequest) throws -> ChatHTTPResponse?)?>(nil)
  let pendingRequestDisconnected = Mutex<(@Sendable (URLRequest) -> Void)?>(nil)
  let state = Mutex(State())
  private let scopedClientRequests = Mutex<[String: Int]>([:])
  let memberships = AuthenticationRequestGate()
  let activation = AuthenticationRequestGate()
  let clientReads = AuthenticationRequestGate()
  let api = ChatHTTPFixture { request in
    switch (request.httpMethod ?? "GET", request.url?.path ?? "") {
    case ("GET", "/api/feature-switches/enabled"):
      return ChatHTTPResponse(body: "{\"enabled\":[]}")
    case ("GET", "/api/chat-threads/snapshot"):
      return ChatHTTPResponse(
        body: "{\"chatThreads\":[],\"latestEventId\":null,\"latestSeqId\":null}")
    case ("GET", "/api/chat-threads/events"):
      return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
    case ("GET", "/api/indicators"):
      return ChatHTTPResponse(body: "{\"threads\":{},\"unreadAt\":{}}")
    case ("GET", "/api/v2/models"):
      return userModelsResponse()
    case ("GET", "/api/realtime/token"):
      // Exercise startup without authorizing a connection to the external realtime service.
      return ChatHTTPResponse(
        status: 403, body: "{\"error\":{\"message\":\"No live updates in this fixture\"}}")
    default:
      throw URLError(.unsupportedURL)
    }
  }
  let host = "startup-" + UUID().uuidString.lowercased() + ".example.invalid"
  var publishableKey: String { "pk_test_" + Data((host + "$").utf8).base64EncodedString() }

  @MainActor private var configuredClerk: Clerk?
  @MainActor private var restoredService: AuthenticationService?
  private let listener: NWListener
  private let connections = Mutex<[NWConnection]>([])
  private let tasks = Mutex<[Task<Void, Never>]>([])
  private let startup = Mutex<CheckedContinuation<URL, Error>?>(nil)
  private let queue = DispatchQueue(label: "ai.okou.tests.authentication")

  private let reportUnhandled: @Sendable (String) -> Void

  init(onUnhandledRequest: @escaping @Sendable (String) -> Void = { XCTFail($0) }) throws {
    reportUnhandled = onUnhandledRequest
    let parameters = NWParameters.tcp
    parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
    listener = try NWListener(using: parameters)
  }

  @MainActor
  func authentication(restoredAccessGroup: String? = nil)
    async throws -> AuthenticationService
  {
    let url = try await withCheckedThrowingContinuation { continuation in
      startup.withLock { $0 = continuation }
      listener.stateUpdateHandler = { [weak self] state in
        guard let self else { return }
        switch state {
        case .ready:
          let port = listener.port!.rawValue
          finish(.success(URL(string: "http://127.0.0.1:\(port)")!))
        case .failed(let error), .waiting(let error): finish(.failure(error))
        case .cancelled: finish(.failure(CancellationError()))
        default: break
        }
      }
      listener.newConnectionHandler = { [weak self] connection in
        guard let self else {
          connection.cancel()
          return
        }
        connections.withLock { $0.append(connection) }
        connection.start(queue: queue)
        receive(connection, bytes: Data())
      }
      listener.start(queue: queue)
    }
    let snapshot = state.withLock { value in
      let snapshot = value
      value.failActivation = false
      return snapshot
    }
    let clerk = configure(proxy: url)
    _ = try await clerk.auth.signInWithPassword(
      identifier: "startup@example.invalid", password: "synthetic-password")
    state.withLock { $0 = snapshot }
    try await clerk.refreshClient()
    try await clerk.refreshEnvironment()
    await retire(clerk)
    // Recreate the SDK with its real persisted session, as on a cold launch.
    let restored = configure(proxy: url, accessGroup: restoredAccessGroup)
    XCTAssertEqual(
      restored.session?.id, snapshot.signedOut ? nil : snapshot.sessionID,
      "The SDK must restore the committed session in its configured access group")
    let service = AuthenticationService(clerk: restored)
    restoredService = service
    return service
  }

  @MainActor
  private func configure(proxy: URL, accessGroup: String? = nil) -> Clerk {
    let middleware = AuthenticationRequestMiddleware()
    let options = Clerk.Options(
      telemetryEnabled: false,
      keychainConfig: .init(service: "ai.okou.tests." + host, accessGroup: accessGroup),
      proxyUrl: proxy.absoluteString, middleware: .init(request: [middleware]))
    // SDK polling tasks inherit the owner that created them. An app request
    // outside configure still goes through the normal HTTP contract.
    let clerk = AuthenticationRequestScope.$runtime.withValue(middleware.runtime) {
      Clerk.configure(publishableKey: publishableKey, options: options)
    }
    configuredClerk = clerk
    return clerk
  }

  @MainActor
  func clientRequests(during operation: @MainActor () async -> Void) async throws -> Int {
    let id = UUID().uuidString
    scopedClientRequests.withLock { $0[id] = 0 }
    defer { scopedClientRequests.withLock { $0[id] = nil } }
    await AuthenticationRequestScope.$id.withValue(id) { await operation() }
    return try scopedClientRequests.withLock { try XCTUnwrap($0[id]) }
  }

  private func finish(_ result: Result<URL, Error>) {
    startup.withLock { value in
      value?.resume(with: result)
      value = nil
    }
  }

  private func receive(_ connection: NWConnection, bytes: Data) {
    connection.receive(
      minimumIncompleteLength: 1, maximumLength: 16_384
    ) { [weak self] data, _, complete, error in
      guard let self else {
        connection.cancel()
        return
      }
      var bytes = bytes
      if let data { bytes.append(data) }
      guard error == nil, bytes.count < 65_536 else {
        connection.cancel()
        return
      }
      if let separator = bytes.range(of: Data("\r\n\r\n".utf8)),
        let headers = String(data: bytes[..<separator.lowerBound], encoding: .utf8),
        let first = headers.components(separatedBy: "\r\n").first
      {
        let parts = first.split(separator: " ")
        let url = URL(string: "http://127.0.0.1" + parts[1])!
        var request = URLRequest(url: url)
        request.httpMethod = String(parts[0])
        for line in headers.components(separatedBy: "\r\n").dropFirst() {
          guard let colon = line.firstIndex(of: ":") else { continue }
          request.setValue(
            String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces),
            forHTTPHeaderField: String(line[..<colon]))
        }
        let body = Data(bytes[separator.upperBound...])
        let length = Int(request.value(forHTTPHeaderField: "Content-Length") ?? "0") ?? 0
        if body.count < length {
          receive(connection, bytes: bytes)
          return
        }
        request.httpBody = body
        let received = request
        let responded = Mutex(false)
        // Observe the client's original HTTP cancellation while its server reply is held.
        // Normal responses mark completion before closing their connection.
        connection.receive(
          minimumIncompleteLength: 1, maximumLength: 1
        ) { [weak self] _, _, complete, error in
          if complete || error != nil, !responded.withLock({ $0 }) {
            self?.pendingRequestDisconnected.withLock { $0 }?(received)
          }
        }
        let task = Task { @Sendable [self] in
          do {
            let result = try await response(received)
            try Task.checkCancellation()
            let body = Data(result.body.utf8)
            var headers = result.headers
            headers["Content-Length"] = String(body.count)
            headers["Connection"] = "close"
            let header = headers.map { "\($0.key): \($0.value)\r\n" }.joined()
            var bytes = Data("HTTP/1.1 \(result.status) Response\r\n\(header)\r\n".utf8)
            bytes.append(body)
            responded.withLock { $0 = true }
            connection.send(
              content: bytes, completion: .contentProcessed { [self] _ in close(connection) })
          } catch { connection.cancel() }
        }
        tasks.withLock { $0.append(task) }
      } else if complete {
        connection.cancel()
      } else {
        receive(connection, bytes: bytes)
      }
    }
  }

  private func close(_ connection: NWConnection) {
    connection.cancel()
    connections.withLock { $0.removeAll { $0 === connection } }
  }

  func close() async {
    await memberships.releaseAll()
    await activation.releaseAll()
    await clientReads.releaseAll()
    await memberships.finishObservations()
    await activation.finishObservations()
    await clientReads.finishObservations()
    await closeIdentity()
    listener.cancel()
    connections.withLock {
      for connection in $0 { connection.cancel() }
      $0.removeAll()
    }
    let pending = tasks.withLock { value in
      let pending = value
      value.removeAll()
      return pending
    }
    for task in pending { task.cancel() }
    for task in pending { await task.value }
  }

  // Retire the identity before cancelling its poll and token work. Only the durable
  // cache writes need to finish before the next SDK instance reads the keychain.
  @MainActor
  private func retire(_ clerk: Clerk) async {
    clerk.runtime.state.retire()
    clerk.runtime.stop()
    await SessionTokenFetcher.shared.reset()
    await clerk.runtime.dependencies.cacheWrites.waitForPendingWrites()
  }

  @MainActor
  func closeIdentity() async {
    guard let clerk = configuredClerk else { return }
    configuredClerk = nil
    defer { restoredService = nil }
    // End SDK-owned session work while its HTTP provider can still answer it.
    // Clear only this fixture's currently configured identity, after queued writes drain.
    guard Clerk.shared === clerk else { return }
    identityOverride.withLock { $0 = nil }
    do {
      if clerk.session != nil {
        if let restoredService {
          try await restoredService.signOut()
        } else {
          try await clerk.auth.signOut()
        }
      }
      try await Clerk.clearAllKeychainItemsAndWait()
    } catch {
      XCTFail("Cannot close the fixture's Clerk session: \(error)")
    }
    await retire(clerk)
  }

  private static var expired: ChatHTTPResponse {
    ChatHTTPResponse(
      status: 401, body: #"{"errors":[{"code":"session_ended","message":"Session ended"}]}"#)
  }

  func response(_ request: URLRequest) async throws -> ChatHTTPResponse {
    do {
      let identity = state.withLock { $0 }
      // The SDK may already have dispatched a poll when the account was replaced.
      if let retired = identity.retiredSessionID, request.httpMethod == "POST",
        request.url?.path == "/v1/client/sessions/\(retired)/tokens"
      {
        return Self.expired
      }
      let operation = try AuthenticationFixtureRequest(
        request, sessionID: identity.sessionID, workspaces: identity.workspaceIDs)
      return try await response(to: operation, request: request)
    } catch let error as URLError where error.code == .unsupportedURL {
      reportUnhandled(
        "Unhandled Clerk HTTP request: \(request.httpMethod ?? "GET") \(request.url!)")
      throw error
    }
  }

  private func response(to operation: AuthenticationFixtureRequest, request: URLRequest)
    async throws
    -> ChatHTTPResponse
  {
    if case .client = operation,
      let id = request.value(forHTTPHeaderField: AuthenticationRequestScope.header)
    {
      scopedClientRequests.withLock {
        if let count = $0[id] { $0[id] = count + 1 }
      }
    }
    if let override = identityOverride.withLock({ $0 }), let response = try override(request) {
      return response
    }
    switch operation {
    case .environment:
      var response = try json(Clerk.Environment.mock)
      response.headers.removeValue(forKey: "Authorization")
      return response
    case .signIn:
      var signIn = SignIn.mock
      signIn.status = .complete
      signIn.createdSessionId = state.withLock { $0.sessionID }
      return try json(SignInEnvelope(response: signIn, client: client()))
    case .client:
      await clientReads.enter()
      return try json(ClientEnvelope(response: client()))
    case .invitations:
      let rows = state.withLock { $0.hasInvitation ? [UserOrganizationInvitation.mock] : [] }
      return try json(ResponseEnvelope(response: PageEnvelope(data: rows, totalCount: rows.count)))
    case .acceptInvitation:
      let invitation = UserOrganizationInvitation.mock
      try state.withLock {
        guard $0.hasInvitation else { throw URLError(.unsupportedURL) }
        $0.hasInvitation = false
        $0.workspaceIDs.append(invitation.publicOrganizationData.id)
      }
      return try json(ResponseEnvelope(response: invitation))
    case .createWorkspace:
      var organization = Organization.mock
      organization.id = "org_created"
      try state.withLock {
        guard $0.canCreateWorkspace else { throw URLError(.unsupportedURL) }
        $0.createdWorkspaces += 1
        $0.workspaceIDs.append(organization.id)
      }
      return try json(ResponseEnvelope(response: organization))
    case .memberships(let offset, let limit):
      let snapshot = state.withLock { $0 }
      await memberships.enter()
      if snapshot.failMemberships {
        return failure("Memberships unavailable", status: 400)
      }
      let rows = snapshot.workspaceIDs.dropFirst(offset).prefix(limit).map { id in
        var membership = OrganizationMembership.mockWithoutUserData
        membership.id = "membership_" + id
        membership.organization.id = id
        membership.organization.name = id == "org_one" ? "First workspace" : "Second workspace"
        membership.organization.hasImage = snapshot.workspaceImages[id] != nil
        if let image = snapshot.workspaceImages[id] { membership.organization.imageUrl = image }
        return membership
      }
      return try json(
        ResponseEnvelope(
          response: PageEnvelope(data: rows, totalCount: snapshot.workspaceIDs.count)))
    case .activate(let workspaceID):
      await activation.enter()
      if state.withLock({ $0.failActivation }) { return failure("Activation unavailable") }
      state.withLock {
        $0.activeWorkspaceID = workspaceID
        $0.pending = false
      }
      let client = client()
      return try json(ActivationEnvelope(response: client.sessions[0], client: client))
    case .signOut:
      state.withLock { $0.signedOut = true }
      return try json(ClientEnvelope(response: client()))
    case .token: return try issueToken(for: request)
    case .nativeAuth:
      throw URLError(.unsupportedURL)
    }
  }

  private func issueToken(for request: URLRequest) throws -> ChatHTTPResponse {
    let identity = state.withLock { $0 }
    guard !identity.signedOut,
      request.url?.path == "/v1/client/sessions/\(identity.sessionID)/tokens"
    else { return Self.expired }
    var claims: [String: Any] = [
      "exp": 4_102_444_800, "iat": 1_792_540_800,
      "sid": identity.sessionID, "sub": identity.userID
    ]
    if let workspace = identity.activeWorkspaceID { claims["o"] = ["id": workspace] }
    let payload = try JSONSerialization.data(withJSONObject: claims).base64EncodedString()
      .replacingOccurrences(of: "=", with: "")
    let token = "eyJhbGciOiJub25lIn0.\(payload).signature"
    _ = issued.withLock { $0.insert("Bearer " + token) }
    return try ChatHTTPResponse(json: ["jwt": token])
  }

  private func client() -> Client {
    let snapshot = state.withLock { $0 }
    var user = User.mock
    user.id = snapshot.userID
    user.createOrganizationEnabled = snapshot.canCreateWorkspace
    user.firstName = snapshot.userID.hasPrefix("user_startup_") ? "Startup" : "Replacement"
    user.hasImage = false
    user.imageUrl = ""
    var session = Session.mock
    session.id = snapshot.sessionID
    session.user = user
    session.status = snapshot.pending ? .pending : .active
    session.tasks = snapshot.pending ? [.chooseOrganization] : []
    session.lastActiveOrganizationId = snapshot.activeWorkspaceID
    return Client(
      id: "client_startup", sessions: snapshot.signedOut ? [] : [session],
      lastActiveSessionId: snapshot.signedOut ? nil : session.id, updatedAt: .now)
  }

  private func json(_ value: some Encodable) throws -> ChatHTTPResponse {
    let encoder = JSONEncoder()
    encoder.keyEncodingStrategy = .convertToSnakeCase
    encoder.dateEncodingStrategy = .millisecondsSince1970
    return ChatHTTPResponse(
      body: try encoder.encodeString(value),
      headers: [
        "Content-Type": "application/json", "Authorization": "synthetic-startup-device"
      ])
  }

  private func failure(_ message: String, status: Int = 400) -> ChatHTTPResponse {
    ChatHTTPResponse(
      status: status,
      body:
        "{\"errors\":[{\"code\":\"fixture_unavailable\",\"message\":\"\(message)\",\"long_message\":\"\(message)\"}]}"
    )
  }

  private struct ResponseEnvelope<Value: Encodable>: Encodable { let response: Value }
  private struct SignInEnvelope: Encodable {
    let response: SignIn
    let client: Client
  }
  private struct ClientEnvelope: Encodable { let response: Client }
  private struct ActivationEnvelope: Encodable {
    let response: Session
    let client: Client
  }
  private struct PageEnvelope<Element: Encodable>: Encodable {
    let data: [Element]
    let totalCount: Int
  }
}

private enum AuthenticationRequestScope {
  @TaskLocal static var id: String?
  @TaskLocal static var runtime: UUID?
  static let header = "X-Okou-Lifecycle-Test"
}

private struct AuthenticationRequestMiddleware: ClerkRequestMiddleware {
  let runtime = UUID()

  func prepare(_ request: inout URLRequest) async throws {
    // Session.getToken uses the shared Clerk transport. A cancelled worker
    // from a retired runtime must never send through its replacement.
    if let origin = AuthenticationRequestScope.runtime, origin != runtime {
      throw CancellationError()
    }
    if let id = AuthenticationRequestScope.id {
      request.setValue(id, forHTTPHeaderField: AuthenticationRequestScope.header)
    }
  }
}

actor AuthenticationRequestGate {
  private var requests = 0
  private var open = true
  private var blocked: [Int: CheckedContinuation<Void, Never>] = [:]
  private var observers: [UUID: AsyncStream<Int>.Continuation] = [:]

  func hold() { open = false }
  func count() -> Int { requests }

  func observeRequests() -> (id: UUID, arrivals: AsyncStream<Int>) {
    let id = UUID()
    let (arrivals, continuation) = AsyncStream<Int>.makeStream(bufferingPolicy: .bufferingOldest(1))
    observers[id] = continuation
    return (id, arrivals)
  }

  func stopObserving(_ id: UUID) {
    observers.removeValue(forKey: id)?.finish()
  }

  func finishObservations() {
    let pending = observers.values
    observers.removeAll()
    for continuation in pending { continuation.finish() }
  }

  func enter() async {
    requests += 1
    let request = requests
    for continuation in observers.values { continuation.yield(request) }
    if !open {
      await withCheckedContinuation { blocked[request] = $0 }
    }
  }
  func release(_ request: Int) { blocked.removeValue(forKey: request)?.resume() }
  func releaseAll() {
    open = true
    let pending = blocked.values
    blocked.removeAll()
    for continuation in pending { continuation.resume() }
  }
}
