import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class PermissionActionTests: XCTestCase {
  func testConfirmRevalidatesTheConversationAfterLoadingTheCard() async throws {
    let fixture = PermissionHTTPFixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    let reviewed = fixture.state.withLock { $0.requests.count }
    fixture.state.withLock { $0.metadataThreadID = UUID().uuidString }
    await card.confirm()
    XCTAssertNotNil(card.error)
    let reads = fixture.state.withLock { $0.requests }
    XCTAssertTrue(reads.allSatisfy { $0.httpMethod == "GET" })
    XCTAssertTrue(
      reads.dropFirst(reviewed).contains {
        $0.url?.path == "/api/chat-threads/\(PermissionHTTPFixture.threadID)/metadata"
      })
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
  }

  func testClosingDuringAWriteCancelsItWithoutContinuingTheChat() async throws {
    let gate = HTTPResponseGate()
    let started = expectation(description: "Permission write started")
    let fixture = PermissionHTTPFixture { request in
      if request.httpMethod == "PUT" {
        started.fulfill()
        await gate.wait()
      }
    }
    let (conversation, card) = try await setup(fixture)
    defer {
      gate.open()
      conversation.close()
    }
    let operation = Task { await card.confirm() }
    await fulfillment(of: [started], timeout: 3)
    conversation.close()
    gate.open()
    await operation.value
    // Canceling an HTTP request cannot roll back a write the server already accepted.
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    XCTAssertFalse(card.canConfirm)
    let (reopened, refreshed) = try await setup(fixture)
    defer { reopened.close() }
    XCTAssertEqual(refreshed.applied, fixture.state.withLock { $0.grants != "[]" })
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
  }

  func testExplicitAllowSavesAndContinuesOnceAndRefreshDoesNotRepeatIt() async throws {
    let fixture = PermissionHTTPFixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    card.duration = .week
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertTrue(card.applied)
    let refreshed = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(refreshed.grants.first?.action, .allow)
    await card.confirm()
    await conversation.refresh()
    try assertContinuation(fixture.state.withLock { $0.requests }, grantWrites: 1)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
  }

  func testUncertainResumeReadsAcceptedEventBeforeExplicitRetry() async throws {
    var state = PermissionHTTPFixture.State()
    state.loseResumeResponseOnce = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertTrue(card.needsContinuation)
    let owner = UUID()
    conversation.permissionActions.activate(owner: owner)
    conversation.permissionActions.deactivate()
    for _ in 0..<80 {
      let url = try XCTUnwrap(
        URL(
          string: PermissionHTTPFixture.actionURL(callback: false), relativeTo: fixture.http.baseURL
        ))
      let action = try XCTUnwrap(
        ChatPermissionAction(
          url: url, threadID: UUID().uuidString))
      _ = conversation.permissionActions.resources.read(action)
    }
    conversation.permissionActions.activate(owner: UUID())
    await card.loadIfNeeded()
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertFalse(card.needsContinuation)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
    try assertContinuation(fixture.state.withLock { $0.requests }, grantWrites: 1)
  }

  func testUpgradeDuringReadbackStopsTheWorkspaceWithoutReplayingTheGrant() async throws {
    var initial = PermissionHTTPFixture.State()
    initial.loseApplyResponseOnce = true
    let fixture = PermissionHTTPFixture(initial: initial)
    let workspace = fixture.http.workspace()
    defer { await workspace.close().value }
    let (conversation, card) = try await setup(fixture, didFail: workspace.reportWorkspaceFailure)
    defer { conversation.close() }
    fixture.state.withLock { $0.metadataStatus = 426 }
    await card.confirm()
    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertNotNil(card.error)
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod != "GET" }.map(\.httpMethod) },
      ["PUT"])
  }

  func testLostGrantReceiptRequiresASeparateDecisionWhenAccessChanges() async throws {
    for revoke in [false, true] {
      var initial = PermissionHTTPFixture.State()
      initial.loseApplyResponseOnce = true
      let fixture = PermissionHTTPFixture(initial: initial)
      let (conversation, card) = try await setup(fixture)
      defer { conversation.close() }
      await card.confirm()
      XCTAssertNotNil(card.error)
      XCTAssertTrue(card.applied)
      XCTAssertTrue(card.needsContinuation)
      XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
      if revoke {
        fixture.state.withLock { $0.grants = "[]" }
        await card.confirm()
        XCTAssertNotNil(card.error)
        XCTAssertFalse(card.applied)
        XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
        XCTAssertEqual(
          fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 1)
        await card.refresh()
      }
      await card.confirm()
      XCTAssertNil(card.error)
      XCTAssertTrue(card.applied)
      XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
      let requests = fixture.state.withLock { $0.requests }
      XCTAssertEqual(requests.filter { $0.httpMethod == "PUT" }.count, revoke ? 2 : 1)
      XCTAssertEqual(requests.filter { $0.url?.path == "/api/chat/events" }.count, 1)
    }
  }

  func testDetailRetirementCancelsOriginalHTTPAndReentryRejectsTheOldResult() async throws {
    for close in [false, true] {
      let began = expectation(description: "Original permission HTTP began")
      let cancelled = expectation(description: "Original permission HTTP cancelled")
      let gate = HTTPResponseGate()
      let attempts = Mutex(0)
      let fixture = PermissionHTTPFixture { request in
        if request.url!.path == "/api/connector-catalog/gmail/permissions" {
          let attempt = attempts.withLock {
            $0 += 1
            return $0
          }
          if attempt == 1 {
            await gate.wait(started: began, cancelled: cancelled)
          }
        }
      }
      let conversation = fixture.http.approvalConversation(threadID: PermissionHTTPFixture.threadID)
      let owner = UUID()
      conversation.setDetailVisible(true, owner: owner)
      let card = conversation.permissionActions.card(try descriptor(fixture))
      let pending = Task { await card.loadIfNeeded() }
      addTeardownBlock { @MainActor in
        conversation.close()
        pending.cancel()
        gate.open()
        await pending.value
      }
      await fulfillment(of: [began], timeout: 3)
      if close { conversation.close() } else { conversation.setDetailVisible(false, owner: owner) }
      await fulfillment(of: [cancelled], timeout: 3)
      await card.refresh()
      XCTAssertFalse(card.canConfirm)
      if !close {
        fixture.state.withLock { $0.grants = PermissionHTTPFixture.grant() }
        conversation.setDetailVisible(true, owner: UUID())
        await card.loadIfNeeded()
        XCTAssertTrue(card.applied)
      }
      gate.open()
      await pending.value
      XCTAssertEqual(card.applied, !close)
      XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    }
  }

  private func setup(
    _ fixture: PermissionHTTPFixture, action: String = "allow", callback: Bool = true,
    didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) async throws
    -> (ConversationStore, PermissionActionStore)
  {
    let descriptor = try descriptor(fixture, action: action, callback: callback)
    let conversation = fixture.http.approvalConversation(
      threadID: PermissionHTTPFixture.threadID, didFail: didFail)
    await conversation.refresh()
    // Exercise the production permission scope without starting unrelated chat summary demand.
    conversation.permissionActions.activate(owner: UUID())
    let card = conversation.permissionActions.card(descriptor)
    await card.refresh()
    XCTAssertNil(card.error)
    return (conversation, card)
  }

  private func descriptor(
    _ fixture: PermissionHTTPFixture, action: String = "allow", callback: Bool = true
  ) throws -> ChatPermissionAction {
    let url = try XCTUnwrap(
      URL(
        string: PermissionHTTPFixture.actionURL(action: action, callback: callback),
        relativeTo: fixture.http.baseURL)
    )
    return try XCTUnwrap(
      ChatPermissionAction(
        url: url, threadID: PermissionHTTPFixture.threadID))
  }
}

// Check the complete mutation sequence for both single and batch approvals.
func assertContinuation(
  _ requests: [URLRequest], grantWrites: Int, file: StaticString = #filePath, line: UInt = #line
) throws {
  let writes = requests.filter { $0.httpMethod != "GET" }
  let expected =
    Array(repeating: "PUT /api/connector-permissions", count: grantWrites) + [
      "POST /api/chat/events"
    ]
  XCTAssertEqual(
    writes.map { ($0.httpMethod ?? "") + " " + ($0.url?.path ?? "") }, expected, file: file,
    line: line)
  let sent = try XCTUnwrap(writes.last, file: file, line: line)
  let body = try XCTUnwrap(
    JSONSerialization.jsonObject(with: chatRequestBody(sent)) as? [String: Any])
  XCTAssertEqual(
    body["threadId"] as? String, PermissionHTTPFixture.threadID, file: file, line: line)
  XCTAssertNil(body["cloudBrowserEnabled"], file: file, line: line)
  XCTAssertNil(body["computerUseHostId"], file: file, line: line)
}
