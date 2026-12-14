import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatThreadActionsTests: XCTestCase {
  func testFailedProjectMoveRetriesItsIdentityAndSettlesEarlierFailedMoves() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open()
    defer { await store.close().value }
    fixture.reject("project")
    let failed = await store.moveToProject(
      ThreadActionsFixture.thread, projectID: ThreadActionsFixture.project)
    XCTAssertFalse(failed)
    XCTAssertEqual(store.threadFeedback?.actionTitle, "Retry")
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.projectId, ThreadActionsFixture.project)
    await (try XCTUnwrap(store.threadFeedback)).action()
    try fixture.assertRetried("project")
    let id = try XCTUnwrap(fixture.writes.first?.eventID)
    XCTAssertEqual(id.split(separator: "-")[2].first, "7")
    XCTAssertNil(store.threadFeedback)

    fixture.reject("project")
    await store.moveToProject(
      ThreadActionsFixture.thread, projectID: ThreadActionsFixture.otherProject)
    let moved = await store.moveToProject(ThreadActionsFixture.thread, projectID: nil)
    XCTAssertTrue(moved)
    // A later confirmed choice also settles the earlier move that never persisted.
    fixture.remote(
      kind: "project_updated", extra: ",\"projectId\":\"\(ThreadActionsFixture.project)\"")
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.projectId, ThreadActionsFixture.project)
    XCTAssertEqual(Set(fixture.writes.compactMap(\.eventID)).count, 3)
  }

  func testRenameUpdatesListAndOpenChatBeforeSavingAndReconcilesWithRemoteTitles() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open()
    defer { await store.close().value }
    store.selectChat(ThreadActionsFixture.thread)
    store.list.beginRename(ThreadActionsFixture.thread)
    store.list.renameTitle = "  Focus for this week  "
    func assertTitle(_ expected: String) {
      XCTAssertEqual(store.list.threads.first?.displayTitle, expected)
      XCTAssertEqual(store.selectedConversation?.thread.displayTitle, expected)
    }
    await fixture.intercept(in: self) {
      await store.list.saveRename()
    } whilePending: {
      XCTAssertNil(store.list.renameRequest)
      assertTitle("Focus for this week")
      await store.refresh()
      assertTitle("Focus for this week")
    }
    fixture.remote(kind: "renamed", extra: ",\"title\":\"Updated from another device\"")
    await store.refresh()
    assertTitle("Updated from another device")
  }

  func testMuteDenialAndUnmuteFailureKeepRecoverableState() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open(prepareComposer: true)
    defer { await store.close().value }
    fixture.reject("mute", status: 404)
    await store.setMuted(ThreadActionsFixture.thread, muted: true)
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isMuted)
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isUnread)
    await (try XCTUnwrap(store.threadFeedback)).action()
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isMuted)
    // Undo a mute restores the old unread state, without marking read.
    await (try XCTUnwrap(store.threadFeedback)).action()
    XCTAssertEqual(fixture.writes.map(\.action), ["mute", "mute", "unmute"])
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isUnread)
    await store.setMuted(ThreadActionsFixture.thread, muted: true)
    fixture.reject("unmute", status: 403)
    await store.setMuted(ThreadActionsFixture.thread, muted: false)
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isMuted)
    XCTAssertEqual(store.threadFeedback?.actionTitle, "Retry")
    await (try XCTUnwrap(store.threadFeedback)).action()
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isMuted)
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isUnread)
  }

  func testClosingWorkspaceCancelsMutationsAndDiscardsEditorsFeedbackAndUndo() async throws {
    for operation in ["archive", "mute", "rename"] {
      let fixture = ThreadActionsFixture()
      let store = await fixture.open(prepareComposer: true)
      defer { await store.close().value }
      store.selectChat(ThreadActionsFixture.thread)
      var closing: Task<Void, Never>?
      await fixture.intercept(in: self) {
        switch operation {
        case "archive":
          await store.setArchived(ThreadActionsFixture.thread, archived: true, leaveDetail: true)
        case "mute": await store.setMuted(ThreadActionsFixture.thread, muted: true)
        default:
          store.list.beginRename(ThreadActionsFixture.thread)
          store.list.renameTitle = "Old workspace edit"
          await store.list.saveRename()
        }
      } whilePending: {
        closing = store.close()
      }
      await closing?.value
      XCTAssertNil(store.threadFeedback)
      XCTAssertNil(store.list.renameRequest)
      let freshFixture = ThreadActionsFixture()
      let fresh = await freshFixture.open()
      defer { await fresh.close().value }
      XCTAssertEqual(fresh.list.threads.first?.title, "Planning a useful week")
      XCTAssertFalse(try XCTUnwrap(fresh.list.threads.first).isMuted)
      XCTAssertFalse(try XCTUnwrap(fresh.list.threads.first).isArchived)
      XCTAssertNil(fresh.threadFeedback)
    }
  }
}

@MainActor
final class ChatThreadArchiveTests: XCTestCase {
  func testArchiveDismissesAttentionWhilePreservingUnreadStateAndUndo() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open(prepareComposer: true)
    defer { await store.close().value }
    store.sidebar.select(.unread)
    let before = try XCTUnwrap(store.list.threads.first)
    XCTAssertTrue(before.isUnread)
    XCTAssertTrue(store.list.hasUnreadThreads)

    let archived = await store.setArchived(ThreadActionsFixture.thread, archived: true)

    XCTAssertTrue(archived)
    let archivedThread = try XCTUnwrap(store.list.threads.first)
    XCTAssertTrue(archivedThread.isArchived)
    XCTAssertTrue(archivedThread.isUnread)
    XCTAssertEqual(archivedThread.unreadAt, before.unreadAt)
    XCTAssertFalse(store.list.hasUnreadThreads)
    XCTAssertEqual(fixture.writes.map(\.action), ["archive"])

    let undo = try XCTUnwrap(store.threadFeedback)
    await store.navigationActions.performThreadFeedback(undo.id)
    await store.navigationActions.performThreadFeedback(undo.id)

    XCTAssertEqual(store.threadFeedback?.message, "Undone")
    XCTAssertNil(store.threadFeedback?.actionTitle)
    XCTAssertEqual(store.threadFeedback?.kind, .confirmation)
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isArchived)
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isUnread)
    XCTAssertTrue(store.list.hasUnreadThreads)
    XCTAssertEqual(fixture.writes.map(\.action), ["archive", "unarchive"])
  }

  func testArchiveFailureReturnsToSourceAndRetriesTheOriginalEventWithoutReopeningChat()
    async throws
  {
    let fixture = ThreadActionsFixture(muted: true)
    let store = await fixture.open(prepareComposer: true)
    defer { await store.close().value }
    store.selectChat(ThreadActionsFixture.thread)
    store.sidebarInteraction.setOpen(false)
    fixture.reject("archive")
    let archived = await fixture.intercept(in: self) {
      await store.setArchived(ThreadActionsFixture.thread, archived: true, leaveDetail: true)
    } whilePending: {
      XCTAssertTrue(store.sidebarInteraction.isOpen)
      store.startNewChat()
      store.sidebarInteraction.setOpen(false)
      store.newChatDraft = "A separate task"
    }
    XCTAssertFalse(archived)
    XCTAssertNil(store.threadFeedback)

    store.sidebarInteraction.goBack()
    let retry = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retry.actionTitle, "Retry")
    XCTAssertTrue(retry.message.contains("Planning a useful week"))
    await store.navigationActions.performThreadFeedback(retry.id)
    try fixture.assertRetried("archive")
    let undo = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(undo.actionTitle, "Undo")
    XCTAssertFalse(undo.requiresNavigation)

    fixture.reject("unarchive")
    await store.navigationActions.performThreadFeedback(undo.id)
    let retryUndo = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retryUndo.actionTitle, "Retry")
    XCTAssertTrue(retryUndo.persists)
    await store.navigationActions.performThreadFeedback(retryUndo.id)
    try fixture.assertRetried("unarchive")
    XCTAssertNil(store.threadFeedback?.actionTitle)
    XCTAssertEqual(store.threadFeedback?.message, "Undone")
    XCTAssertTrue(store.sidebarInteraction.isOpen)
    XCTAssertNil(store.selectedThreadID)
    XCTAssertEqual(store.newChatDraft, "A separate task")
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isArchived)
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isMuted)
  }

  func testRetryReconcilesALostArchiveResponseBeforeSendingAnotherWrite() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open()
    defer { await store.close().value }
    let id = ThreadActionsFixture.thread
    store.selectChat(id)
    store.sidebarInteraction.setOpen(false)
    fixture.reject("archive")
    await store.setArchived(id, archived: true, leaveDetail: true)
    let retry = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retry.actionTitle, "Retry")
    fixture.remote(kind: "archived", eventID: try XCTUnwrap(fixture.writes.first?.eventID))
    await store.navigationActions.performThreadFeedback(retry.id)
    XCTAssertEqual(fixture.writes.map(\.action), ["archive"])
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isArchived)
    let undo = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(undo.actionTitle, "Undo")
    XCTAssertTrue(undo.requiresNavigation)

    fixture.reject("unarchive")
    await store.navigationActions.performThreadFeedback(undo.id)
    let retryUndo = try XCTUnwrap(store.threadFeedback)
    fixture.remote(kind: "unarchived", eventID: try XCTUnwrap(fixture.writes.last?.eventID))
    fixture.remote(kind: "archived")
    await store.navigationActions.performThreadFeedback(retryUndo.id)

    XCTAssertEqual(fixture.writes.map(\.action), ["archive", "unarchive"])
    XCTAssertTrue(try XCTUnwrap(store.list.threads.first).isArchived)
    XCTAssertTrue(store.sidebarInteraction.isOpen)
    XCTAssertNil(store.threadFeedback)
  }
}
