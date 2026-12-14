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
    fixture.reject("draft-save", status: 404)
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
    let store = await fixture.open(prepareComposer: true)
    defer { await store.close().value }
    store.selectChat(ThreadActionsFixture.thread)
    let deleted = await fixture.intercept(in: self) {
      await store.deleteThread(ThreadActionsFixture.thread)
    } whilePending: {
      XCTAssertTrue(store.list.threads.isEmpty)
      XCTAssertNil(store.selectedThreadID)
    }

    XCTAssertTrue(deleted)
    XCTAssertNil(store.threadFeedback)
    await store.refresh()
    XCTAssertTrue(store.list.threads.isEmpty)
    XCTAssertEqual(fixture.writes.map(\.action), ["delete"])
  }

  func testUnconfirmedDeleteKeepsTheChatHiddenAndRetriesTheSameEvent() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open(prepareComposer: true)
    defer { await store.close().value }
    let chat = try XCTUnwrap(store.conversation(for: ThreadActionsFixture.thread))
    chat.composer.text = "Keep until the deletion is confirmed"
    fixture.reject("delete")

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
    try fixture.assertRetried("delete")
  }
}
