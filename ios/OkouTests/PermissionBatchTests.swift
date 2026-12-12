import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class PermissionBatchTests: XCTestCase {
  private typealias FixtureData = PermissionBatchHTTPFixture

  func testConfirmSavesMissingGrantsAndContinuesOnce() async throws {
    let fixture = fixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    card.duration = .week
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertTrue(card.allAllowed)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permissions" })
    await card.confirm()
    await card.refresh()
    let saved = try await ChatBatchPermissions(client: fixture.http.client).load(card.action)
    XCTAssertTrue(saved.allAllowed)
    let requests = fixture.state.withLock { $0.requests }
    XCTAssertEqual(requests.filter { $0.httpMethod == "PUT" }.count, 2)
    XCTAssertEqual(requests.filter { $0.url!.path == "/api/chat/events" }.count, 1)
  }

  func testPartialSaveReadsBackAndOnlyRetriesMissingConnector() async throws {
    var state = FixtureData.State()
    state.failConnector = "google-drive"
    let fixture = fixture(state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertEqual(card.snapshot?.allowedCount, 2)
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    fixture.state.withLock { $0.failConnector = nil }
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertTrue(card.allAllowed)
    let writes = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } }
    let targets = try writes.map { request in
      let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as! [String: Any]
      return (body["target"] as! [String: String])["connectorSlug"]!
    }
    XCTAssertEqual(targets, ["gmail", "google-drive", "google-drive"])
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permissions" })
  }

  func testLostBatchReceiptRechecksRevocationBeforeContinuing() async throws {
    for revoke in [false, true] {
      var state = FixtureData.State()
      state.loseResponseForConnector = "google-drive"
      let fixture = fixture(state)
      let (conversation, card) = try await setup(fixture)
      defer { conversation.close() }
      await card.confirm()
      XCTAssertTrue(card.allAllowed)
      XCTAssertTrue(card.needsContinuation)
      XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
      if revoke {
        fixture.state.withLock { $0.grants.removeAll { $0.permission == "mail.send" } }
        await card.confirm()
        XCTAssertNotNil(card.error)
        XCTAssertFalse(card.allAllowed)
        XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
        XCTAssertEqual(
          fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 2)
      }
      await card.confirm()
      XCTAssertNil(card.error)
      XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permissions" })
      let requests = fixture.state.withLock { $0.requests }
      XCTAssertEqual(requests.filter { $0.httpMethod == "PUT" }.count, revoke ? 3 : 2)
      XCTAssertEqual(requests.filter { $0.url?.path == "/api/chat/events" }.count, 1)
    }
  }

  func testLostContinuationReceiptReadsEventBeforeRetryingAndDoesNotRegrant() async throws {
    var state = FixtureData.State()
    state.loseResumeResponseOnce = true
    let fixture = fixture(state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertTrue(card.needsContinuation)
    let owner = UUID()
    conversation.permissionActions.activate(owner: owner)
    conversation.permissionActions.deactivate()
    for _ in 0..<80 {
      let action = try XCTUnwrap(
        ChatPermissionBatchAction(
          value: FixtureData.actionURL(callback: false), webURL: fixture.http.baseURL,
          threadID: UUID().uuidString))
      _ = conversation.permissionActions.resources.read(action)
    }
    conversation.permissionActions.activate(owner: UUID())
    await card.loadIfNeeded()
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertFalse(card.needsContinuation)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permissions" })
    let requests = fixture.state.withLock { $0.requests }
    XCTAssertEqual(requests.filter { $0.httpMethod == "PUT" }.count, 2)
    XCTAssertEqual(requests.filter { $0.url!.path == "/api/chat/events" }.count, 1)
  }

  func testClosingConversationDuringWriteCannotContinueOrWriteAgain() async throws {
    let gate = HTTPResponseGate()
    let started = expectation(description: "Batch write started")
    let fixture = FixtureData(
      onUnhandledRequest: { XCTFail($0) },
      beforeRequest: { request in
        if request.httpMethod == "PUT" {
          started.fulfill()
          await gate.wait()
        }
      })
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
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    XCTAssertFalse(card.canConfirm)
    let count = fixture.state.withLock { $0.requests.count }
    await card.confirm()
    await card.refresh()
    XCTAssertEqual(fixture.state.withLock { $0.requests.count }, count)
  }

  private func fixture(_ state: FixtureData.State = .init()) -> FixtureData {
    FixtureData(initial: state, onUnhandledRequest: { XCTFail($0) })
  }

  private func setup(_ fixture: FixtureData) async throws -> (
    ConversationStore, PermissionBatchStore
  ) {
    let action = try XCTUnwrap(
      ChatPermissionBatchAction(
        value: fixture.link, webURL: fixture.http.baseURL, threadID: FixtureData.threadID
      ))
    let conversation = fixture.http.approvalConversation(threadID: FixtureData.threadID)
    conversation.permissionActions.activate(owner: UUID())
    let card = conversation.permissionActions.card(action)
    await card.refresh()
    return (conversation, card)
  }
}
