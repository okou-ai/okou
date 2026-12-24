import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RemoteDeviceApprovalCardTests: XCTestCase {
  private let thread = "3d22632a-46aa-41eb-a5f7-ee65bcce5a45"
  private let device = "4cedcb1c-296a-4d25-a4f4-3bd97eaa45b4"
  private let id = "76f75c58-eaf5-4358-bad2-f68c05149dcc"

  func testExternalGrantRequiresAnExplicitContinuationWithTheOriginalIdentity() async throws {
    let scope = try setup()
    try await scope.expect(.requested)
    scope.server.state.withLock { $0.access = "allow" }
    scope.card.resources.refresh()
    try await scope.expect(.allowed)
    XCTAssertEqual(scope.writes, [])

    await scope.card.confirm(.allowed)
    try await scope.expect(.continued)
    XCTAssertEqual(scope.writes, ["Continue build"])
  }

  func testLocalApprovalContinuesAfterSuccessAndRecoversFromALostResponse() async throws {
    let normal = try setup()
    await normal.card.confirm(.requested)
    try await normal.expect(.continued)
    XCTAssertEqual(normal.writes, ["approve", "Continue build"])

    let lost = try setup(Server(loseApproval: true))
    await lost.card.confirm(.requested)
    try await lost.expect(.allowed)
    XCTAssertEqual(lost.writes, ["approve"])
    await lost.card.confirm(.allowed)
    XCTAssertEqual(lost.writes, ["approve", "Continue build"])
  }

  func testAReceiptDiscoveredOnContinueOrInHistoryPreventsResubmission() async throws {
    let scope = try setup(Server(access: "allow"))
    try await scope.expect(.allowed)
    scope.server.state.withLock { $0.status = "queued" }
    await scope.card.confirm(.allowed)
    try await scope.expect(.continued)
    XCTAssertEqual(scope.writes, [])

    let history = try setup(Server(access: "allow", failLookup: true))
    history.projection.confirmHistory(try continuationHistory())
    try await history.expect(.continued)
    await history.card.confirm(.allowed)
    XCTAssertEqual(history.writes, [])
  }

  func testRejectedAndRevokedContinuationsCannotBeResentFromAStaleButton() async throws {
    for (status, expected): (String, RemoteDeviceApprovalStore.Outcome) in [
      ("rejected", .rejected), ("revoked", .revoked)
    ] {
      let scope = try setup(Server(access: "allow"))
      try await scope.expect(.allowed)
      scope.server.state.withLock { $0.status = status }
      await scope.card.confirm(.allowed)
      try await scope.expect(expected)
      XCTAssertEqual(scope.writes, [])
    }
  }

  func testHistoryCorrectsContinuationAfterRejectionOrRecallWithoutAnotherWrite() async throws {
    for (event, expected): (ChatEventType, RemoteDeviceApprovalStore.Outcome) in [
      (.inputRejected, .rejected), (.controlRevoke, .revoked)
    ] {
      let scope = try setup(Server(access: "allow"))
      await scope.card.confirm(.allowed)
      try await scope.expect(.continued)
      scope.server.state.withLock { $0.failLookup = true }
      scope.projection.confirmHistory(try continuationHistory(replacement: event))
      try await scope.expect(expected)
      await scope.card.confirm(.allowed)
      XCTAssertEqual(scope.writes, ["Continue build"])

      let reopened = try setup(Server(access: "allow", failLookup: true))
      reopened.projection.confirmHistory(try continuationHistory(replacement: event))
      try await reopened.expect(expected)
      XCTAssertEqual(reopened.writes, [])
    }
  }

  private func continuationHistory(replacement: ChatEventType? = nil) throws -> ChatHistory {
    let payload = ChatEvent.Payload(
      userMessage: .init(parts: [.init(type: "text", text: "Continue build")]))
    var rows = [ChatEvent(id: id, createdAt: .now, eventType: .inputPrompt, payload: payload)]
    if let replacement {
      rows.append(
        ChatEvent(
          id: UUID().uuidString.lowercased(), revokesEventId: id, createdAt: .now,
          eventType: replacement, payload: replacement == .inputRejected ? payload : nil,
          inputError: replacement == .inputRejected ? "Rejected" : nil))
    }
    return try ChatEventProjection.history(rows: rows)
  }

  func testStaleButtonsNeverSwitchBetweenGrantingAndContinuing() async throws {
    let scope = try setup()
    try await scope.expect(.requested)
    scope.server.state.withLock { $0.access = "allow" }
    await scope.card.confirm(.requested)
    try await scope.expect(.allowed)

    scope.server.state.withLock { $0.access = "ask" }
    await scope.card.confirm(.allowed)
    try await scope.expect(.requested)
    XCTAssertEqual(scope.writes, [])
  }

  func testReceiptFailureCanOnlyRetryTheRead() async throws {
    let scope = try setup(Server(access: "allow", failLookup: true))
    do {
      _ = try await scope.graph.get(scope.card.outcome).value
      XCTFail("An unknown receipt must not authorize a continuation")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 503)
    }
    scope.server.state.withLock { $0.failLookup = false }
    scope.card.retry()
    try await scope.expect(.allowed)
    XCTAssertEqual(scope.writes, [])
  }

  private struct Server {
    var access = "ask"
    var loseApproval = false
    var status = "unavailable"
    var failLookup = false
    var writes: [String] = []
  }

  private final class Responses: Sendable {
    let state: Mutex<Server>
    init(_ initial: Server) { state = Mutex(initial) }
  }

  private struct Scope {
    let graph: CCState.Store
    let card: RemoteDeviceApprovalStore
    let server: Responses
    let projection: ConversationProjection
    var writes: [String] { server.state.withLock { $0.writes } }

    @MainActor func expect(
      _ outcome: RemoteDeviceApprovalStore.Outcome, file: StaticString = #filePath,
      line: UInt = #line
    ) async throws {
      let result = try await graph.get(card.outcome).value
      XCTAssertEqual(result, outcome, file: file, line: line)
    }
  }

  private func setup(_ initial: Server = Server()) throws -> Scope {
    let server = Responses(initial)
    let thread = thread
    let device = device
    let id = id
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/remote-devices/directory") {
        let access = server.state.withLock { $0.access }
        return ChatHTTPResponse(
          body: """
            {"devices":[{"id":"\(device)","displayName":"Build Mac","connections":[],
              "services":[{"service":"exec","action":"\(access)","expiresAt":null},
                {"service":"forward","action":"ask","expiresAt":null}]}]}
            """)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(thread)/inputs/\(id)/status")
      {
        let state = server.state.withLock { $0 }
        if state.failLookup {
          return ChatHTTPResponse(status: 503, errorCode: "UNAVAILABLE", message: "Please retry")
        }
        let input =
          state.status != "unavailable"
          ? #"{"eventId":"\#(id)","seqId":1,"createdAt":"2026-10-20T00:00:00Z"}"# : "null"
        let replacement =
          state.status == "rejected" || state.status == "revoked"
          ? #"{"eventId":"b02bafcc-7681-4427-9392-d6a94647b877","seqId":2,"createdAt":"2026-10-20T00:00:01Z"}"#
          : "null"
        return ChatHTTPResponse(
          body: """
            {"threadId":"\(thread)","eventId":"\(id)","status":"\(state.status)",
             "input":\(input),"replacement":\(replacement),"runId":null,"terminal":null}
            """)
      }
      if matchesChatRequest(
        request, method: "PUT", path: "/api/remote-devices/\(device)/service-access")
      {
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body["threadId"]?.lowercased(), thread)
        XCTAssertEqual(body["service"], "control")
        XCTAssertEqual(body["action"], "approve")
        let lost = server.state.withLock {
          $0.access = "allow"
          $0.writes.append("approve")
          return $0.loseApproval
        }
        if lost { throw URLError(.networkConnectionLost) }
        return ChatHTTPResponse(status: 204, body: "")
      }
      try requireChatEventTarget(request, threadID: thread)
      let event = try JSONDecoder().decode(
        [String: MessageJSON].self, from: chatRequestBody(request))
      XCTAssertEqual(event["clientEventId"], .string(id))
      XCTAssertEqual(event["chatThreadSortEventId"], .string(id))
      let prompt = try XCTUnwrap(event["prompt"]?.string)
      server.state.withLock {
        $0.writes.append(prompt)
        $0.status = "queued"
      }
      return ChatHTTPResponse(status: 201, body: #"{"threadId":"\#(thread)"}"#)
    }
    let graph = makeTestWorkspaceGraph()
    let tasks = LifecycleTasks()
    let resources = RemoteDeviceResources(
      client: fixture.client, graph: graph, lifetime: CCState.State(true), lifecycleTasks: tasks,
      sleep: { _ in throw CancellationError() })
    let sync = ChatSync(client: fixture.client)
    let projection = ConversationProjection(store: graph)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: thread, title: "Build", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: fixture.client, sync: sync), sync: sync, graph: graph,
      inputReceipts: projection.inputReceipts, remoteDevices: resources,
      didFail: { error in
        if initial.loseApproval, (error as? URLError)?.code == .networkConnectionLost { return }
        XCTFail("\(error)")
      }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      projection.close()
      resources.close()
      await tasks.close().value
      fixture.session.invalidateAndCancel()
    }
    registry.activate()
    let link =
      "/chats/\(thread)?remoteConnectionApproval=\(device)&remoteService=control&reason=Build&actionId=\(id)&callbackPrompt=Continue+build&threadId=\(thread)"
    let action = try XCTUnwrap(
      ChatRemoteDeviceApprovalAction.parse(link, webURL: fixture.baseURL, threadID: thread))
    return Scope(
      graph: graph, card: try XCTUnwrap(registry.remoteDevice(action)), server: server,
      projection: projection)
  }
}
