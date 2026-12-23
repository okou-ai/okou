import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class WorkspaceDraftStartupTests: XCTestCase {
  func testTypingDuringCacheRestoreWinsOverDiskAndKeepsTheCloudConflict() async throws {
    let directory = CacheTestDirectory(owner: self)
    var document = ChatDraftDocument()
    document.replaceText("Other device")
    let remote = ComposerDraft(document: document)
    let fixture = startupFixture(remote: remote)
    let scope = fixture.memberScope
    let store = try await cachedWorkspace(fixture, in: directory, draft: "Older device draft")
    defer { await store.close().value }
    store.setPhase(.active)
    // The first cached row is published while startup still owns the readiness gate.
    var typed = false
    let rows = try store.graph.watch(store.list.threadsValue) {
      guard !typed, !store.list.threads.isEmpty else { return }
      typed = true
      XCTAssertFalse(store.openNewChatFromSystem())
      store.newChatDraft = "First keystrokes"
    }
    defer { try! rows.cancel() }
    let shell = try store.graph.watch(store.shellValue) {
      if store.canOpenNewChatFromSystem { XCTAssertEqual(store.newChatDraft, "First keystrokes") }
    }
    defer { try! shell.cancel() }
    await store.start(userID: scope.userID, workspaceID: scope.workspaceID)
    XCTAssertTrue(store.canOpenNewChatFromSystem)
    try await waitForBusinessResult(watching: store.newComposer) {
      store.newComposer.conflictingRemote == remote
    }
    await store.sendNewChat()
    XCTAssertEqual(store.newChatDraft, "First keystrokes")
    XCTAssertNil(store.selectedThreadID)
    store.newComposer.useRemote()
    XCTAssertEqual(store.newChatDraft, "Other device")
  }

  func testCancelledStartupKeepsTheDraftScopedToItsWorkspaceOnRelaunch() async throws {
    let directory = CacheTestDirectory(owner: self)
    let fixture = startupFixture()
    let scope = fixture.memberScope
    let text = String(repeating: "Keep this draft. ", count: 1_024)
    do {
      let store = try await cachedWorkspace(fixture, in: directory, draft: text)
      store.setPhase(.active)
      let startup = Task { await store.start(userID: scope.userID, workspaceID: scope.workspaceID) }
      defer {
        startup.cancel()
        await startup.value
        await store.close().value
      }
      let rows = try store.graph.watch(store.list.threadsValue) { startup.cancel() }
      defer { try! rows.cancel() }
      await startup.value
      XCTAssertEqual(store.list.threads.first?.title, "Cached chat")
      XCTAssertFalse(store.openNewChatFromSystem())
      XCTAssertEqual(store.newChatDraft, "")
    }

    let otherScope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: scope.userID, workspaceID: "other")
    let other = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL,
      draftStorage: ChatDraftStorage(scope: otherScope, directory: directory.url))
    await other.prepareWorkspaceComposer()
    XCTAssertEqual(other.newChatDraft, "")
    other.newChatDraft = "Separate workspace"
    await other.close().value

    let reopened = fixture.workspace(draftsIn: directory)
    defer { await reopened.close().value }
    await reopened.start(userID: scope.userID, workspaceID: scope.workspaceID)
    XCTAssertEqual(reopened.newChatDraft, text)
  }

  func testUnreadableWorkspaceDraftBlocksSyncAndSubmissionWithoutReplacingTheFile() async throws {
    let directory = CacheTestDirectory(owner: self)
    let fixture = startupFixture()
    let scope = fixture.memberScope
    let storage = ChatDraftStorage(scope: scope, directory: directory.url)
    let key = ChatDraftTarget.workspace.key
    try storage.save("Unreadable record", key: key)
    let store = fixture.workspace(draftsIn: directory)
    store.setPhase(.active)
    await store.start(userID: scope.userID, workspaceID: scope.workspaceID)
    XCTAssertTrue(store.hasRestoredSidebar)
    XCTAssertTrue(store.newComposer.hasLocalFailure)
    store.newChatDraft = "Keep in memory"
    await store.newComposer.synchronize()
    await store.sendNewChat()
    XCTAssertEqual(store.newChatDraft, "Keep in memory")
    XCTAssertFalse(store.newComposer.canSend)
    await store.close().value
    XCTAssertEqual(try storage.load(key, as: String.self), "Unreadable record")
  }

  func testStartupRestoresOneAttachmentAndDoesNotInsertAConsumedVoiceClipAgain() async throws {
    let directory = CacheTestDirectory(owner: self)
    let file = ChatAttachment(id: "file", filename: "notes.txt", contentType: "text/plain", size: 5)
    let document = ChatDraftDocument(parts: [
      .object([
        "type": .string("file"), "fileId": .string(file.id),
        "filenameSnapshot": .string(file.filename), "contentType": .string(file.contentType)
      ])
    ])
    let fixture = startupFixture(
      remote: ComposerDraft(
        document: document, attachments: [.init(attachment: file, url: "artifact://file")]))
    let recording = UUID()
    do {
      let previous = fixture.workspace(draftsIn: directory)
      defer { await previous.close().value }
      previous.setPhase(.active)
      await previous.prepareWorkspaceComposer()
      try await waitForBusinessResult(watching: previous.newComposer) {
        previous.newAttachmentDraft.uploaded.map(\.id) == [file.id]
      }
      previous.setPhase(.inactive)
      previous.newComposer.insertVoiceClip("clip", recordingID: recording)
    }

    let store = fixture.workspace(draftsIn: directory)
    defer { await store.close().value }
    let scope = fixture.memberScope
    await store.start(userID: scope.userID, workspaceID: scope.workspaceID)
    XCTAssertEqual(store.newComposer.document.voiceClipIDs, ["clip"])
    store.newComposer.insertVoiceClip("clip", recordingID: recording)
    try await waitForBusinessResult(watching: store.newComposer) {
      store.newAttachmentDraft.isReady
    }
    XCTAssertEqual(store.newAttachmentDraft.uploaded.map(\.id), [file.id])
    XCTAssertEqual(store.newComposer.value.draftAttachments?.map(\.id), [file.id])
    XCTAssertEqual(store.newComposer.document.voiceClipIDs, ["clip"])
  }

  private func cachedWorkspace(
    _ fixture: ChatHTTPFixture, in directory: CacheTestDirectory, draft: String
  ) async throws -> WorkspaceStore {
    let scope = fixture.memberScope
    let cache = directory.cache(scope: scope)
    try await ChatSync(client: fixture.client, cache: cache).prefetchThreadList()
    let previous = fixture.workspace(draftsIn: directory)
    await previous.prepareWorkspaceComposer()
    previous.newChatDraft = draft
    await previous.close().value
    return WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: cache,
      draftStorage: ChatDraftStorage(scope: scope, directory: directory.url))
  }

  private func startupFixture(remote: ComposerDraft? = nil) -> ChatHTTPFixture {
    workspaceStoreFixture { request in
      if request.url?.path == "/api/chat/events/catch-up" {
        guard
          let batch = try? JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSArray,
          batch.isEqual(to: [[storeThreadID, 0]])
        else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(
          body: #"{"events":{"\#(storeThreadID)":[]},"notFoundThreads":[]}"#)
      }
      guard request.httpMethod == "GET", let path = request.url?.path else {
        throw URLError(.unsupportedURL)
      }
      switch path {
      case "/api/chat-threads/snapshot": return threadSnapshot(title: "Cached chat")
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators": return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
      case "/api/realtime/token" where request.url?.query == nil:
        return ChatHTTPResponse(
          status: 401,
          body: #"{"error":{"code":"UNAUTHORIZED","message":"Authentication required"}}"#)
      case "/api/chat-drafts/composer" where request.url?.query == nil:
        guard let remote else { throw URLError(.unsupportedURL) }
        return try ChatHTTPResponse(json: remote)
      case "/api/web/file-url":
        let url = try XCTUnwrap(URL(string: "/storage/object", relativeTo: request.url))
        return try fixtureFileURLResponse(request, id: "file", url: url.absoluteURL)
      default: throw URLError(.unsupportedURL)
      }
    }
  }
}
