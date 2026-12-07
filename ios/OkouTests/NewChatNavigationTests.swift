import CCStateSwiftUI
import ChatData
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class NewChatNavigationTests: XCTestCase {
  func testSystemNewChatPreservesBothDraftsAndDoesNotReplayOnOrdinaryNavigation() async throws {
    let fixture = MentionNavigationFixture()
    let workspace = try await fixture.workspace()
    defer { await workspace.close().value }
    workspace.setPhase(.active)
    workspace.newChatDraft = "Keep the next chat's draft"
    workspace.selectChat(MentionNavigationFixture.thread(31))
    let conversation = try XCTUnwrap(workspace.selectedConversation)
    conversation.draft = "Keep this conversation's draft"
    let requests = NewChatRequests()

    XCTAssertTrue(
      requests.receive(
        UIApplicationShortcutItem(type: NewChatRequests.shortcutType, localizedTitle: "New chat")))
    XCTAssertTrue(requests.open(in: workspace))

    XCTAssertNil(workspace.selectedThreadID)
    XCTAssertNil(workspace.selectedConversation)
    XCTAssertEqual(workspace.newChatDraft, "Keep the next chat's draft")
    XCTAssertEqual(conversation.draft, "Keep this conversation's draft")

    workspace.selectChat(MentionNavigationFixture.thread(31))
    XCTAssertFalse(requests.open(in: workspace))
    XCTAssertEqual(workspace.selectedThreadID, MentionNavigationFixture.thread(31))
  }

  func testShortcutAndHomeScreenActionsFocusThePreservedDraftOnlyWhenReady() async throws {
    let creations = Mutex(0)
    let fixture = AttachmentFlowFixture(
      creation: {
        creations.withLock { $0 += 1 }
        return true
      })
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let storage = ChatDraftStorage(
      scope: ChatCacheScope(
        apiBaseURL: fixture.http.baseURL, userID: UUID().uuidString, workspaceID: UUID().uuidString),
      directory: directory)
    let workspace = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, draftStorage: storage)
    defer { await workspace.close().value }
    let requests = NewChatRequests.shared
    defer {
      if let id = requests.pendingID { requests.consume(id) }
    }

    _ = try await NewChatIntent().perform()
    // The request arrives before the workspace is available.
    XCTAssertFalse(requests.open(in: workspace))
    await workspace.prepareWorkspaceComposer()
    workspace.setPhase(.active)
    let saved = "保留草稿 🌷"
    workspace.newChatDraft = saved
    await workspace.newComposer.synchronize()
    let host = UIHostingController(
      rootView: SystemNewChatHarness(workspace: workspace, isAuthenticated: false))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    XCTAssertFalse(input.isFirstResponder)

    host.rootView = SystemNewChatHarness(workspace: workspace, isAuthenticated: true)
    try await eventually(message: mentionInputStatus(input)) { input.isFirstResponder }
    XCTAssertEqual(workspace.newChatDraft, saved)
    input.selectedRange = NSRange(location: (saved as NSString).length, length: 0)
    input.insertText(" 继续")
    XCTAssertEqual(workspace.newChatDraft, saved + " 继续")

    input.resignFirstResponder()
    try await eventually(message: mentionInputStatus(input)) { !input.isFirstResponder }
    let scene = try XCTUnwrap(window.windowScene)
    NewChatSceneDelegate().windowScene(
      scene,
      performActionFor: UIApplicationShortcutItem(
        type: NewChatRequests.shortcutType, localizedTitle: "New chat")
    ) { handled in
      XCTAssertTrue(handled)
    }
    try await eventually(message: mentionInputStatus(input)) { input.isFirstResponder }
    XCTAssertEqual(workspace.newChatDraft, saved + " 继续")
    XCTAssertEqual(creations.withLock { $0 }, 0)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })

    await workspace.close().value
    let reopened = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, draftStorage: storage)
    defer { await reopened.close().value }
    await reopened.prepareWorkspaceComposer()
    XCTAssertEqual(reopened.newChatDraft, saved + " 继续")
  }

  func testPendingSystemNewChatOpensOnceTheWorkspaceComposerIsPrepared() async throws {
    let fixture = MentionNavigationFixture()
    let workspace = WorkspaceStore(client: fixture.http.client, webURL: fixture.http.baseURL)
    defer { await workspace.close().value }
    workspace.setPhase(.active)
    let requests = NewChatRequests()
    // A cold launch delivers the request before the workspace composer is prepared.
    requests.request()
    XCTAssertFalse(workspace.canOpenNewChatFromSystem)
    var opened = 0
    let host = UIHostingController(
      rootView: SystemNewChatHarness(
        workspace: workspace, isAuthenticated: true, requests: requests, didOpen: { opened += 1 }))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    XCTAssertNotNil(requests.pendingID)

    // Only the workspace status changes; the pending request opens without another entry.
    await workspace.prepareWorkspaceComposer()
    XCTAssertTrue(workspace.shell.isComposerReady)
    try await waitForBusinessResult(watching: workspace) {
      requests.pendingID == nil && requests.openedID != nil
    }
    XCTAssertEqual(opened, 1)
  }
}

private struct SystemNewChatHarness: View {
  let workspace: WorkspaceStore
  let isAuthenticated: Bool
  var requests = NewChatRequests.shared
  var didOpen: () -> Void = {}

  var body: some View {
    // Production provides the session Store at the workspace root.
    StoreProvider(workspace.graph) {
      MentionComposerHarness(workspace: workspace)
        .modifier(
          NewChatNavigation(
            workspace: workspace, isAuthenticated: isAuthenticated, requests: requests,
            didOpen: didOpen)
        )
        .environment(\.scenePhase, .active)
    }
  }
}
