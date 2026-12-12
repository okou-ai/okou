import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class SSHAuthorizationTests: XCTestCase {
  func testSSHAccessAndContinuationReconcileSeparatelyBeforeRevocation() async throws {
    enum Outcome: CaseIterable { case accepted, responseLost, continuationFailed }
    for outcome in Outcome.allCases {
      let server = SSHAuthorizationFixture()
      server.state.withLock {
        $0.loseResponse = outcome == .responseLost
        $0.failContinuation = outcome == .continuationFailed
      }
      let card = try server.card()
      defer { card.close() }
      card.activate()
      await card.decide(.approve)
      let grant = try await card.read()
      XCTAssertEqual(grant.status, .approved)
      XCTAssertEqual(grant.continuationPending, outcome == .continuationFailed)
      if outcome == .continuationFailed {
        XCTAssertNotNil(card.error)
        server.state.withLock { $0.failContinuation = false }
      }
      await card.decide(.approve)
      server.state.withLock { $0.expired = true }
      await card.refresh()
      let settled = try await card.read()
      XCTAssertEqual(settled.status, .approved)
      XCTAssertEqual(settled.effectiveStatus(at: .now), .approved)
      XCTAssertFalse(settled.continuationPending)
      XCTAssertEqual(settled.target, "staging@mac.example.com:22")
      XCTAssertEqual(server.state.withLock { $0.grants }, 1)
      XCTAssertEqual(server.state.withLock { $0.continuations }, 1)
      await card.decide(.revoke)
      let revoked = try await card.read()
      XCTAssertEqual(revoked.status, .revoked)
      XCTAssertFalse(revoked.enabled)
    }
  }

  func testBlockedOrForeignSSHRequestsCannotGrantOrResume() async throws {
    for blocker in ["wrong chat", "expired", "stale", "permissions_required", "run_active"] {
      let server = SSHAuthorizationFixture()
      server.state.withLock {
        switch blocker {
        case "wrong chat": $0.threadID = UUID().uuidString
        case "expired": $0.expired = true
        case "stale": $0.status = blocker
        default: $0.blocker = blocker
        }
      }
      let card = try server.card()
      defer { card.close() }
      card.activate()
      await card.decide(.approve)
      XCTAssertNotNil(card.error, blocker)
      XCTAssertEqual(server.state.withLock { $0.grants }, 0, blocker)
      XCTAssertEqual(server.state.withLock { $0.continuations }, 0, blocker)
    }
  }

  func testRetiringTheConversationCancelsItsOriginalRead() async throws {
    let gate = HTTPResponseGate()
    let began = expectation(description: "Read reached the API")
    let cancelled = expectation(description: "Original read cancelled")
    let fixture = SSHAuthorizationFixture { request in
      if request.httpMethod == "GET" {
        await withTaskCancellationHandler {
          began.fulfill()
          await gate.wait()
        } onCancel: {
          cancelled.fulfill()
        }
      }
    }
    let card = try fixture.card()
    card.activate()
    let pending = Task { try await card.read() }
    addTeardownBlock { @MainActor in
      card.close()
      gate.open()
      _ = await pending.result
    }
    await fulfillment(of: [began], timeout: 3)
    card.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    guard case .failure(let error) = await pending.result else {
      return XCTFail("A retired conversation cannot publish authorization data")
    }
    XCTAssertTrue(error is CancellationError)
  }
}

private final class SSHAuthorizationFixture: Sendable {
  static let threadID = "73000000-0000-4000-8000-000000000001"
  static let requestID = "73000000-0000-4000-8000-000000000002"

  struct State: Sendable {
    var status = "pending"
    var threadID = SSHAuthorizationFixture.threadID
    var expired = false
    var blocker: String?
    var pendingContinuation = false
    var failContinuation = false
    var loseResponse = false
    var grants = 0
    var continuations = 0
  }
  final class ServerState: Sendable {
    private let value = Mutex(State())
    func withLock<T>(_ action: (inout State) throws -> T) rethrows -> T {
      try value.withLock { try action(&$0) }
    }
  }
  let state = ServerState()
  let http: ChatHTTPFixture

  init(beforeRequest: @escaping @Sendable (URLRequest) async -> Void = { _ in }) {
    let state = state
    let base = "/api/ssh/authorizations/\(Self.requestID)"
    http = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      guard
        (request.httpMethod == "GET" && path == base)
          || (request.httpMethod == "POST" && [base + "/approve", base + "/revoke"].contains(path))
      else { throw URLError(.unsupportedURL) }
      await beforeRequest(request)
      try Task.checkCancellation()
      return state.withLock { value in
        if request.httpMethod == "POST" {
          XCTAssertEqual(String(data: chatRequestBody(request), encoding: .utf8), "{}")
          if path.hasSuffix("/revoke") {
            value.status = "revoked"
          } else {
            if value.status == "pending" {
              value.grants += 1
              value.status = "approved"
              value.pendingContinuation = true
            }
            if value.failContinuation {
              return ChatHTTPResponse(
                status: 503, body: "{\"error\":{\"message\":\"Continuation unavailable\"}}")
            }
            value.pendingContinuation = false
            value.continuations += 1
            if value.loseResponse {
              value.loseResponse = false
              return ChatHTTPResponse(
                status: 503, body: "{\"error\":{\"message\":\"Response lost\"}}")
            }
          }
        }
        let blocked = value.blocker.map { "\"\($0)\"" } ?? "null"
        return ChatHTTPResponse(
          body: """
            {"id":"\(Self.requestID)","chatThreadId":"\(value.threadID)",
            "connectionId":"73000000-0000-4000-8000-000000000003",
            "displayName":"staging Mac","username":"staging","host":"mac.example.com","port":22,
            "reason":"Build and test the lifecycle fix","status":"\(value.status)",
            "requestExpiresAt":"\(value.expired ? "2020-01-01T00:00:00Z" : "2099-01-01T00:00:00Z")",
            "enabled":\(value.status == "approved"),"continuationPending":\(value.pendingContinuation),
            "approvalBlockedReason":\(blocked),"requiredPermissions":[]}
            """)
      }
    }
  }

  @MainActor func action() throws -> ChatSSHAuthorizationAction {
    try XCTUnwrap(
      ChatSSHAuthorizationAction.parse(
        "/ssh/authorize/\(Self.requestID)", webURL: http.baseURL, threadID: Self.threadID))
  }

  @MainActor func card() throws -> SSHAuthorizationStore {
    SSHAuthorizationStore(
      action: try action(), threadID: Self.threadID, client: http.client,
      graph: makeTestWorkspaceGraph(), didFail: { _ in }, didContinue: {})
  }
}
