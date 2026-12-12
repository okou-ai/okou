import ChatData
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatThreadDeleteTests: XCTestCase {
  func testDeletionBetweenDraftReadAndSaveClosesTheComposerWithoutAConflict() async throws {
    let fixture = ThreadActionsFixture()
    let directory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: "owner", workspaceID: "workspace")
    let storage = ChatDraftStorage(scope: scope, directory: directory.url)
    let id = ThreadActionsFixture.thread
    let store = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL,
      cache: directory.cache(scope: scope), draftStorage: storage)
    defer { await store.close().value }
    _ = await store.list.refresh()
    store.selectChat(id)
    let chat = try XCTUnwrap(store.selectedConversation)
    chat.composer.text = "Edited before the chat was removed"
    fixture.state.value.withLock { $0.failNext["draft-save"] = 404 }
    store.setPhase(.active)
    await chat.composer.synchronize()
    XCTAssertNil(store.selectedThreadID)
    XCTAssertFalse(storage.hasThreadDraft(id))
    XCTAssertNil(chat.composer.conflictingRemote)
    XCTAssertNil(chat.composer.syncWarning)
    XCTAssertTrue(store.list.threads.isEmpty)
  }

  func testDeleteRemovesTheChatAtOnceAndLeavesItsOpenDetail() async throws {
    let fixture = ThreadActionsFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
    store.selectChat(ThreadActionsFixture.thread)
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let requested = expectation(description: "Delete reached the HTTP boundary")
    fixture.state.value.withLock {
      $0.nextGate = gate
      $0.nextWriteRequested = { requested.fulfill() }
    }
    let deleting = Task { await store.deleteThread(ThreadActionsFixture.thread) }
    addTeardownBlock {
      deleting.cancel()
      gate.open()
      _ = await deleting.value
    }
    await fulfillment(of: [requested], timeout: 3)

    XCTAssertTrue(store.list.threads.isEmpty)
    XCTAssertNil(store.selectedThreadID)
    gate.open()
    let deleted = await deleting.value

    XCTAssertTrue(deleted)
    XCTAssertNil(store.threadFeedback)
    await store.refresh()
    XCTAssertTrue(store.list.threads.isEmpty)
    XCTAssertEqual(fixture.writes.map(\.action), ["delete"])
  }

  func testUnconfirmedDeleteKeepsTheChatHiddenAndRetriesTheSameEvent() async throws {
    let fixture = ThreadActionsFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
    let chat = try XCTUnwrap(store.conversation(for: ThreadActionsFixture.thread))
    chat.composer.text = "Keep until the deletion is confirmed"
    fixture.state.value.withLock { $0.failNext["delete"] = 503 }

    let deleted = await store.deleteThread(ThreadActionsFixture.thread)

    XCTAssertFalse(deleted)
    XCTAssertTrue(chat.composer.hasContent)
    // Only the persistent event settles the optimistic delete; a failure does not restore it.
    XCTAssertTrue(store.list.threads.isEmpty)
    let retry = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retry.actionTitle, "Retry")
    XCTAssertTrue(retry.persists)
    XCTAssertTrue(store.list.canWrite(ThreadActionsFixture.thread))
    await retry.action()
    XCTAssertFalse(chat.composer.hasContent)
    XCTAssertNil(store.threadFeedback)
    await store.refresh()
    XCTAssertTrue(store.list.threads.isEmpty)
    XCTAssertEqual(fixture.writes.map(\.action), ["delete", "delete"])
    let eventIDs = fixture.writes.compactMap(\.eventID)
    XCTAssertEqual(eventIDs.count, 2)
    XCTAssertEqual(Set(eventIDs).count, 1)
  }
}
