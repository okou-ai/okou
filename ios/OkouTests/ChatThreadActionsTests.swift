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
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh()
    fixture.state.value.withLock { $0.failNext["project"] = 503 }
    let failed = await store.moveToProject(
      ThreadActionsFixture.thread, projectID: ThreadActionsFixture.project)
    XCTAssertFalse(failed)
    XCTAssertEqual(store.threadFeedback?.actionTitle, "Retry")
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.projectId, ThreadActionsFixture.project)
    await (try XCTUnwrap(store.threadFeedback)).action()
    let ids = fixture.writes.compactMap(\.eventID)
    XCTAssertEqual(ids.count, 2)
    XCTAssertEqual(ids.first, ids.last)
    XCTAssertEqual(try XCTUnwrap(ids.first).split(separator: "-")[2].first, "7")
    XCTAssertNil(store.threadFeedback)

    fixture.state.value.withLock { $0.failNext["project"] = 503 }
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
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh()
    store.selectChat(ThreadActionsFixture.thread)
    store.list.beginRename(ThreadActionsFixture.thread)
    store.list.renameTitle = "  Focus for this week  "
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let requested = expectation(description: "Write reached the HTTP boundary")
    fixture.state.value.withLock {
      $0.nextGate = gate
      $0.nextWriteRequested = { requested.fulfill() }
    }
    let saving = Task { await store.list.saveRename() }
    addTeardownBlock { @MainActor in
      saving.cancel()
      gate.open()
      await saving.value
    }
    await fulfillment(of: [requested], timeout: 3)
    XCTAssertNil(store.list.renameRequest)
    XCTAssertEqual(store.list.threads.first?.displayTitle, "Focus for this week")
    XCTAssertEqual(store.selectedConversation?.thread.displayTitle, "Focus for this week")

    // An old server snapshot must not replace the title while its write is pending.
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.displayTitle, "Focus for this week")
    XCTAssertEqual(store.selectedConversation?.thread.displayTitle, "Focus for this week")
    gate.open()
    await saving.value
    fixture.remote(kind: "renamed", extra: ",\"title\":\"Updated from another device\"")
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.displayTitle, "Updated from another device")
    XCTAssertEqual(store.selectedConversation?.thread.displayTitle, "Updated from another device")
  }

  func testMuteDenialAndUnmuteFailureKeepRecoverableState() async throws {
    let fixture = ThreadActionsFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
    fixture.state.value.withLock { $0.failNext["mute"] = 404 }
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
    fixture.state.value.withLock { $0.failNext["unmute"] = 403 }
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
      let store = fixture.workspace()
      defer { await store.close().value }
      await store.prepareWorkspaceComposer()
      await store.refresh()
      store.selectChat(ThreadActionsFixture.thread)
      let gate = HTTPResponseGate()
      defer { gate.open() }
      let requested = expectation(description: "Write reached the HTTP boundary")
      fixture.state.value.withLock {
        $0.nextGate = gate
        $0.nextWriteRequested = { requested.fulfill() }
      }
      let pending = Task {
        switch operation {
        case "archive":
          await store.setArchived(ThreadActionsFixture.thread, archived: true, leaveDetail: true)
        case "mute": await store.setMuted(ThreadActionsFixture.thread, muted: true)
        default:
          store.list.beginRename(ThreadActionsFixture.thread)
          store.list.renameTitle = "Old workspace edit"
          await store.list.saveRename()
        }
      }
      addTeardownBlock { @MainActor in
        pending.cancel()
        gate.open()
        await pending.value
      }
      await fulfillment(of: [requested], timeout: 3)
      let closing = store.close()
      gate.open()
      await pending.value
      await closing.value
      XCTAssertNil(store.threadFeedback)
      XCTAssertNil(store.list.renameRequest)
      let freshFixture = ThreadActionsFixture()
      let fresh = freshFixture.workspace()
      defer { await fresh.close().value }
      await fresh.refresh()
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
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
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
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
    store.selectChat(ThreadActionsFixture.thread)
    store.sidebarInteraction.setOpen(false)
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let requested = expectation(description: "Archive reached HTTP")
    fixture.state.value.withLock {
      $0.failNext["archive"] = 503
      $0.nextGate = gate
      $0.nextWriteRequested = { requested.fulfill() }
    }
    let archiving = Task {
      await store.setArchived(ThreadActionsFixture.thread, archived: true, leaveDetail: true)
    }
    addTeardownBlock {
      gate.open()
      _ = await archiving.value
    }
    await fulfillment(of: [requested], timeout: 3)
    XCTAssertTrue(store.sidebarInteraction.isOpen)
    store.startNewChat()
    store.sidebarInteraction.setOpen(false)
    store.newChatDraft = "A separate task"
    gate.open()
    let archived = await archiving.value
    XCTAssertFalse(archived)
    XCTAssertNil(store.threadFeedback)

    store.sidebarInteraction.goBack()
    let retry = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retry.actionTitle, "Retry")
    XCTAssertTrue(retry.message.contains("Planning a useful week"))
    await store.navigationActions.performThreadFeedback(retry.id)
    let archiveIDs = fixture.writes.filter { $0.action == "archive" }.compactMap(\.eventID)
    XCTAssertEqual(archiveIDs, Array(repeating: try XCTUnwrap(archiveIDs.first), count: 2))
    let undo = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(undo.actionTitle, "Undo")
    XCTAssertFalse(undo.requiresNavigation)

    fixture.state.value.withLock { $0.failNext["unarchive"] = 503 }
    await store.navigationActions.performThreadFeedback(undo.id)
    let retryUndo = try XCTUnwrap(store.threadFeedback)
    XCTAssertEqual(retryUndo.actionTitle, "Retry")
    XCTAssertTrue(retryUndo.persists)
    await store.navigationActions.performThreadFeedback(retryUndo.id)
    let undoIDs = fixture.writes.filter { $0.action == "unarchive" }.compactMap(\.eventID)
    XCTAssertEqual(undoIDs, Array(repeating: try XCTUnwrap(undoIDs.first), count: 2))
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
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh()
    let id = ThreadActionsFixture.thread
    store.selectChat(id)
    store.sidebarInteraction.setOpen(false)
    fixture.state.value.withLock { $0.failNext["archive"] = 503 }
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

    fixture.state.value.withLock { $0.failNext["unarchive"] = 503 }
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
