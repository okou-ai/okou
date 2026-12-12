import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComputerAuthorizationTests: XCTestCase {
  func testGrantContinuesOnlyWhenRequestedAndKeepsTheServerIdentity() async throws {
    for kind in ChatComputerAuthorizationAction.Kind.allCasesForTesting {
      for callback in [false, true] {
        let server = ComputerAuthorizationFixture(kind: kind)
        let card = try server.card(callback: callback)
        defer { card.close() }
        card.activate()
        await card.decide(.approve)
        await card.decide(.approve)
        await card.refresh()
        let request = try await card.read()
        XCTAssertEqual(request.status, .approved)
        XCTAssertEqual(server.state.withLock { $0.grantWrites }, 1)
        let messages = server.state.withLock { $0.inputs }
        XCTAssertEqual(messages.count, callback ? 1 : 0)
        guard callback else { continue }
        let message = try XCTUnwrap(messages.first)
        for field in ["clientEventId", "chatThreadSortEventId"] {
          XCTAssertEqual(message[field]?.string, ComputerAuthorizationFixture.requestID)
        }
        XCTAssertEqual(message["prompt"]?.string, "Continue + screenshot")
        XCTAssertNil(message["cloudBrowserEnabled"])
        XCTAssertNil(message["computerUseHostId"])
      }
    }
  }

  func testDenialRevocationAndExpiryNeverContinueAnAccessRequest() async throws {
    for kind in ChatComputerAuthorizationAction.Kind.allCasesForTesting {
      let server = ComputerAuthorizationFixture(kind: kind)
      server.state.withLock { $0.expired = true }
      let card = try server.card(callback: true)
      defer { card.close() }
      card.activate()
      await card.decide(.approve)
      let request = try await card.read()
      XCTAssertEqual(request.effectiveStatus(at: .now), .expired)
      XCTAssertEqual(server.state.withLock { $0.grantWrites }, 0)
      XCTAssertTrue(server.state.withLock { $0.inputs.isEmpty })
    }
    let server = ComputerAuthorizationFixture(kind: .shell)
    let card = try server.card(callback: true)
    defer { card.close() }
    card.activate()
    await card.decide(.deny)
    let denied = try await card.read()
    XCTAssertEqual(denied.status, .denied)
    server.state.withLock { $0.status = "approved" }
    await card.decide(.revoke)
    let revoked = try await card.read()
    XCTAssertEqual(revoked.status, .revoked)
    XCTAssertTrue(server.state.withLock { $0.inputs.isEmpty })
  }

  func testGrantRequiresBothTheAddressedChatAndAnAvailableHost() async throws {
    for suffix in ["", "&threadId=other-chat"] {
      let server = ComputerAuthorizationFixture(kind: .browser)
      let card = try server.card(callback: true, querySuffix: suffix)
      defer { card.close() }
      card.activate()
      if suffix.isEmpty { server.state.withLock { $0.threadID = UUID().uuidString } }
      await card.decide(.approve)
      XCTAssertNotNil(card.error)
      XCTAssertTrue(server.state.withLock { $0.grantWrites == 0 && $0.inputs.isEmpty })
    }
    let server = ComputerAuthorizationFixture(kind: .computerUse)
    server.state.withLock { $0.online = false }
    let card = try server.card(callback: true)
    defer { card.close() }
    card.activate()
    await card.decide(.approve)
    XCTAssertTrue(server.state.withLock { $0.grantWrites == 0 && $0.inputs.isEmpty })
    server.state.withLock { $0.online = true }
    await card.decide(.approve)
    let granted = try await card.read()
    XCTAssertEqual(granted.status, .approved)
    XCTAssertEqual(server.state.withLock { $0.appliedHostID }, ComputerAuthorizationFixture.hostID)
  }

  func testLostGrantAndContinuationReceiptsReconcileWithoutRepeatingEitherAction() async throws {
    for lostGrant in [false, true] {
      let server = ComputerAuthorizationFixture(kind: lostGrant ? .computerUse : .shell)
      server.state.withLock {
        $0.loseGrantResponse = lostGrant
        $0.loseInputResponse = !lostGrant
      }
      let card = try server.card(callback: true)
      defer { card.close() }
      card.activate()
      await card.decide(.approve)
      if lostGrant {
        let grant = try await card.read()
        XCTAssertEqual(grant.status, .approved)
        XCTAssertTrue(server.state.withLock { $0.inputs.isEmpty })
      } else {
        XCTAssertNotNil(card.error)
      }
      await card.decide(.approve)
      XCTAssertEqual(server.state.withLock { $0.inputs.count }, 1)
      XCTAssertEqual(server.state.withLock { $0.grantWrites }, 1)
    }
  }

  func testClosingDuringAuthorizationCannotContinueARetiredChat() async throws {
    let gate = HTTPResponseGate()
    let started = expectation(description: "Grant request reached the API")
    let fixture = ComputerAuthorizationFixture(kind: .browser) { request in
      if request.url!.path.hasSuffix("/apply") {
        started.fulfill()
        await gate.wait()
      }
    }
    let card = try fixture.card(callback: true)
    card.activate()
    defer {
      gate.open()
      card.close()
    }
    let attempt = Task { await card.decide(.approve) }
    await fulfillment(of: [started], timeout: 3)
    card.close()
    gate.open()
    await attempt.value
    XCTAssertTrue(fixture.state.withLock { $0.inputs.isEmpty })
  }

  func testDetailRetirementCancelsOriginalHTTPAndFencesItsOldWaiter() async throws {
    let began = expectation(description: "Original authorization HTTP began")
    let cancelled = expectation(description: "Original authorization HTTP cancelled")
    let gate = HTTPResponseGate()
    let reads = Mutex(0)
    let fixture = ComputerAuthorizationFixture(kind: .browser) { request in
      guard request.httpMethod == "GET",
        request.url?.path.contains("authorization-requests") == true
      else { return }
      let first = reads.withLock { count in
        count += 1
        return count == 1
      }
      if first {
        await withTaskCancellationHandler {
          began.fulfill()
          await gate.wait()
        } onCancel: {
          cancelled.fulfill()
        }
      }
    }
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let owner = UUID()
    conversation.setDetailVisible(true, owner: owner)
    let card = conversation.approvals.computer(try fixture.action(callback: true))
    let pending = Task { try await card.read() }
    addTeardownBlock { @MainActor in
      pending.cancel()
      gate.open()
      _ = await pending.result
    }
    await fulfillment(of: [began], timeout: 3)
    conversation.setDetailVisible(false, owner: owner)
    await fulfillment(of: [cancelled], timeout: 3)
    fixture.state.withLock { $0.status = "approved" }
    conversation.setDetailVisible(true, owner: UUID())
    let fresh = try await card.read()
    XCTAssertEqual(fresh.status, .approved)
    gate.open()
    guard case .failure(let error) = await pending.result else {
      return XCTFail("The old detail cannot publish into the new visit")
    }
    XCTAssertTrue(error is CancellationError)
  }
}

extension ChatComputerAuthorizationAction.Kind {
  fileprivate static var allCasesForTesting: [Self] { [.computerUse, .browser, .shell] }
}

private final class ComputerAuthorizationFixture: Sendable {
  static let threadID = "71000000-0000-4000-8000-000000000001"
  static let requestID = "71000000-0000-4000-8000-000000000003"
  static let hostID = "71000000-0000-4000-8000-000000000004"
  static let secondHostID = "71000000-0000-4000-8000-000000000005"

  struct State: Sendable {
    var threadID = ComputerAuthorizationFixture.threadID
    var status = "pending"
    var online = true
    var expired = false
    var readStatus = 200
    var hasSecondHost = false
    var grantWrites = 0
    var appliedHostID: String?
    var loseGrantResponse = false
    var loseInputResponse = false
    var inputs: [[String: MessageJSON]] = []
  }
  final class ServerState: Sendable {
    private let storage = Mutex(State())
    func withLock<T>(_ operation: (inout State) throws -> T) rethrows -> T {
      try storage.withLock { try operation(&$0) }
    }
  }
  let state = ServerState()
  let kind: ChatComputerAuthorizationAction.Kind
  let http: ChatHTTPFixture

  init(
    kind: ChatComputerAuthorizationAction.Kind,
    beforeRequest: @escaping @Sendable (URLRequest) async -> Void = { _ in }
  ) {
    self.kind = kind
    let state = state
    let authorizationPath: String
    switch kind {
    case .computerUse:
      authorizationPath = "/api/computer-use/authorization-requests/preview_token"
    case .browser:
      authorizationPath = "/api/browser/authorization-requests/preview_token"
    case .shell:
      authorizationPath = "/api/computer-use/shell/authorizations/\(Self.requestID)"
    }
    let approvalPath = authorizationPath + (kind == .shell ? "/approve" : "/apply")
    let threadPath = "/api/chat-threads/\(Self.threadID)"
    http = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      let isAuthorizationRead = request.httpMethod == "GET" && path == authorizationPath
      let isAuthorizationWrite =
        request.httpMethod == "POST"
        && (path == approvalPath
          || (kind == .shell
            && [authorizationPath + "/deny", authorizationPath + "/revoke"].contains(path)))
      guard
        isAuthorizationRead || isAuthorizationWrite
          || (request.httpMethod == "GET"
            && [
              threadPath, threadPath + "/metadata", threadPath + "/event-snapshot",
              threadPath + "/event-rows"
            ]
            .contains(path))
          || (request.httpMethod == "POST" && path == "/api/chat/events")
      else { throw URLError(.unsupportedURL) }
      var input: [String: MessageJSON]?
      var history: ChatHTTPResponse?
      if path == "/api/chat/events" {
        guard
          let body = try? JSONDecoder().decode(
            [String: MessageJSON].self, from: chatRequestBody(request)),
          body["threadId"]?.string == Self.threadID,
          body["clientEventId"]?.string?.lowercased() == Self.requestID,
          body["chatThreadSortEventId"]?.string?.lowercased() == Self.requestID,
          body["userMessage"] != nil
        else { throw URLError(.unsupportedURL) }
        input = body
      } else if path == threadPath + "/event-rows" {
        let rows = try state.withLock { value in
          try value.inputs.enumerated().map { index, input in
            try JSONEncoder().encodeString([
              "id": input["clientEventId"]!, "chatThreadId": .string(Self.threadID),
              "seqId": .number(Decimal(index + 1)), "createdAt": .string("2026-11-10T00:00:00Z"),
              "eventType": .string("input.prompt"),
              "payload": .object(["userMessage": input["userMessage"]!])
            ])
          }
        }
        history = try chatEventRowsResponse(request, threadID: Self.threadID, rows: rows)
      }
      await beforeRequest(request)
      try Task.checkCancellation()
      return try state.withLock { value in
        if isAuthorizationRead, value.readStatus != 200 {
          return ChatHTTPResponse(
            status: value.readStatus,
            body: "{\"error\":{\"message\":\"Authorization read denied\"}}")
        }
        if isAuthorizationRead || isAuthorizationWrite {
          return try Self.authorizationResponse(
            request, authorizationPath: authorizationPath, kind: kind,
            isAuthorizationWrite: isAuthorizationWrite, state: &value)
        }
        if path == threadPath {
          return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
        }
        if path == threadPath + "/metadata" {
          return ChatHTTPResponse(
            body:
              "{\"id\":\"\(Self.threadID)\",\"computerUseHostId\":\(kind == .browser ? "null" : "\"\(Self.hostID)\""),\"cloudBrowserEnabled\":\(kind == .browser)}"
          )
        }
        if path == threadPath + "/event-snapshot" {
          return ChatHTTPResponse(
            status: 404,
            body:
              "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}"
          )
        }
        if let history { return history }
        if let input {
          if !value.inputs.contains(where: { $0["clientEventId"] == input["clientEventId"] }) {
            value.inputs.append(input)
          }
          if value.loseInputResponse {
            value.loseInputResponse = false
            return ChatHTTPResponse(
              status: 503, body: "{\"error\":{\"message\":\"Input response lost\"}}")
          }
          return ChatHTTPResponse(body: "{\"threadId\":\"\(Self.threadID)\"}")
        }
        throw URLError(.unsupportedURL)
      }
    }
  }

  private static func authorizationResponse(
    _ request: URLRequest, authorizationPath: String, kind: ChatComputerAuthorizationAction.Kind,
    isAuthorizationWrite: Bool, state value: inout State
  ) throws -> ChatHTTPResponse {
    let path = request.url?.path ?? ""
    let approved = value.status == "approved"
    let expiration = value.expired ? "2020-01-01T00:00:00Z" : "2099-01-01T00:00:00Z"
    if isAuthorizationWrite {
      if path == authorizationPath + "/deny" {
        value.status = "denied"
      } else if path == authorizationPath + "/revoke" {
        value.status = "revoked"
      } else {
        value.grantWrites += 1
        value.status = "approved"
        let body = try JSONDecoder().decode(
          [String: MessageJSON].self, from: chatRequestBody(request))
        value.appliedHostID = body["computerUseHostId"]?.string
        if value.loseGrantResponse {
          value.loseGrantResponse = false
          return ChatHTTPResponse(
            status: 503, body: "{\"error\":{\"message\":\"Grant response lost\"}}")
        }
      }
      if kind != .shell { return ChatHTTPResponse(body: "{}") }
    }
    let common = "\"id\":\"\(Self.requestID)\",\"chatThreadId\":\"\(value.threadID)\""
    let host = "\"computerUseHostId\":\"\(value.appliedHostID ?? Self.hostID)\""
    if kind == .shell {
      return ChatHTTPResponse(
        body:
          "{\(common),\(host),\"computerName\":\"Preview Mac\",\"reason\":\"Build and screenshot\",\"status\":\"\(value.status)\",\"approvalBlockedReason\":null,\"requestExpiresAt\":\"\(expiration)\",\"grantExpiresAt\":\"\(expiration)\"}"
      )
    }
    let completion = approved ? "\"2026-11-10T00:00:00Z\"" : "null"
    if kind == .browser {
      return ChatHTTPResponse(
        body:
          "{\(common),\"expiresAt\":\"\(expiration)\",\"completedAt\":\(completion),\"cloudBrowserEnabled\":\(approved)}"
      )
    }
    let secondHost =
      value.hasSecondHost
      ? ",{\"id\":\"\(Self.secondHostID)\",\"displayName\":\"Another Preview Mac\",\"status\":\"online\"}"
      : ""
    return ChatHTTPResponse(
      body:
        "{\(common),\(host),\"source\":\"chat\",\"expiresAt\":\"\(expiration)\",\"completedAt\":\(completion),\"hosts\":[{\"id\":\"\(Self.hostID)\",\"displayName\":\"Preview Mac\",\"status\":\"\(value.online ? "online" : "offline")\"}\(secondHost)]}"
    )
  }

  @MainActor func card(callback: Bool, querySuffix: String = "") throws
    -> ComputerAuthorizationStore
  {
    let action = try action(callback: callback, querySuffix: querySuffix)
    let sync = ChatSync(client: http.client)
    let commands = ChatCommands(client: http.client, sync: sync)
    let thread = ChatThread(
      id: Self.threadID, title: "Access", createdAt: .now,
      updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
    return ComputerAuthorizationStore(
      action: action, thread: thread, commands: commands, sync: sync,
      graph: makeTestWorkspaceGraph(), didFail: { _ in }, didContinue: {})
  }

  @MainActor func action(
    callback: Bool, querySuffix: String = "", identifier: String = "preview_token"
  ) throws -> ChatComputerAuthorizationAction {
    let path: String
    switch kind {
    case .computerUse: path = "/computer-use/authorize/\(identifier)"
    case .browser: path = "/browser/authorize/\(identifier)"
    case .shell: path = "/computer-use/shell/authorize/\(Self.requestID)"
    }
    let query =
      callback
      ? "?callbackPrompt=Continue+%2B+screenshot&threadId=\(Self.threadID)" : ""
    return try XCTUnwrap(
      ChatComputerAuthorizationAction.parse(
        path + query + querySuffix, webURL: http.baseURL, threadID: Self.threadID))
  }

  @MainActor func conversation() -> ConversationStore {
    http.approvalConversation(threadID: Self.threadID)
  }
}
