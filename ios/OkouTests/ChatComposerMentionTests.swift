import ChatData
import ChatDataTestSupport
import ChatDomain
import Observation
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatComposerMentionTests: XCTestCase {
  func testNativeMarkedTextConfirmationDoesNotInsertAMentionAndKeyboardNavigatesChats()
    async throws
  {
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    defer { await workspace.close().value }
    let host = UIHostingController(rootView: MentionComposerHarness(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let editor = workspace.newComposer.editor
    input.insertText("@")
    try await waitForBusinessResult { !editor.mentionSuggestions.isEmpty }
    // An empty query has no implicit choice: Return still edits the draft.
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft == "@\n"
    }
    input.insertText("@")
    input.setMarkedText("研究", selectedRange: NSRange(location: 2, length: 0))
    try await eventually {
      input.markedTextRange != nil && input.keyCommands?.contains { $0.input == "\r" } != true
    }
    input.unmarkText()
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft.contains("研究\n")
    }
    XCTAssertTrue(workspace.newComposer.document.parts.allSatisfy { $0["type"]?.string == "text" })

    // Unmarking queues composition settlement on the main queue. Order the next
    // independent edit behind it, since the draft can commit before keys are ready.
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      DispatchQueue.main.async { continuation.resume() }
    }
    try Task.checkCancellation()
    input.insertText("@")
    let target = try XCTUnwrap(
      workspace.mentionTestSource.suggestions(for: "").first {
        $0.referenceID == MentionNavigationFixture.thread(35)
      })
    try await waitForBusinessResult { editor.mentionSuggestions.contains(target) }
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    try mentionKey(UIKeyCommand.inputUpArrow, input: input, host: host.view)
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.contains(target.part)
    }
    XCTAssertTrue(input.isFirstResponder)
    XCTAssertTrue(navigation.paths.value.withLock { $0.allSatisfy { !$0.contains("/search") } })
    input.insertText("@")
    try await waitForBusinessResult { editor.mentionSuggestions.contains(target) }
    try mentionKey(UIKeyCommand.inputEscape, input: input, host: host.view)
    XCTAssertFalse(editor.handleMentionKey("\r", in: input))
    XCTAssertTrue(input.isFirstResponder)
    input.insertText("missing")
    input.insertText("\n")
    XCTAssertTrue(workspace.newChatDraft.hasSuffix("missing\n"))
    XCTAssertEqual(workspace.newComposer.document.parts.filter { $0 == target.part }, [target.part])
  }

  func testTabKeepsTheChosenChatWhenProjectFilesArriveAheadOfIt() async throws {
    try await withLateProjectFiles(count: 2) { input, host, composer in
      try mentionKey("\t", input: input, host: host)
      try await waitForBusinessResult(watching: composer) {
        composer.document.parts.first?["threadId"]?.string == MentionNavigationFixture.thread(34)
      }
    }
  }

  func testReturnDoesNotReplaceAChatPushedOutOfTheMenuWithAnotherReference() async throws {
    try await withLateProjectFiles(count: 8) { input, _, composer in
      input.insertText("\n")
      try await waitForBusinessResult(watching: composer) {
        composer.text == "@pinned\n"
      }
    }
  }

  private func withLateProjectFiles(
    count: Int,
    check: @MainActor (ComposerTextView, UIView, ComposerDraftStore) async throws -> Void
  ) async throws {
    let workspace = try await MentionNavigationFixture().workspace()
    defer { await workspace.close().value }
    let host = UIHostingController(rootView: MentionComposerHarness(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let composer = workspace.newComposer
    input.insertText("@pinned")
    try await waitForMentionRows(composer.editor, input: input, host: host.view)
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)

    // Deliver the table's next snapshot between the two native key events.
    let files = (1...count).map { index in
      ComposerMentionSuggestion(
        referenceID: MentionNavigationFixture.thread(99), title: "pinned/\(index).md", kind: .file)
    }
    composer.editor.registerMentions(
      host, query: "pinned",
      suggestions: workspace.mentionTestSource.suggestions(for: "pinned", files: files))
    try await check(input, host.view, composer)
  }

  func testFirstSendMovesAChatReferenceIntoTheCreatedConversationAndRetainsFailedDelivery()
    async throws
  {
    let fixture = AttachmentFlowFixture(failSend: true)
    let workspace = fixture.http.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    let navigation = MentionNavigationFixture()
    let candidates = try await navigation.workspace()
    addTeardownBlock { @MainActor in await candidates.close().value }
    let reference = try XCTUnwrap(
      candidates.mentionTestSource.suggestions(for: "plan").first)
    let draft = ChatDraftDocument(parts: [
      reference.part, .object(["type": .string("text"), "text": .string(" ")])
    ])
    let expected = ChatDraftDocument(parts: [reference.part])
    let block = try XCTUnwrap(workspace.newComposer.editorBlocks.first)
    workspace.newComposer.editBlock(block.id, document: draft)
    XCTAssertEqual(workspace.newComposer.document, draft)
    await workspace.sendNewChat()
    XCTAssertNil(workspace.selectedConversation)
    let attempt = try XCTUnwrap(workspace.shell.firstInput)
    XCTAssertEqual(attempt.message.document, expected)
    XCTAssertTrue(attempt.canRetry)
    XCTAssertTrue(workspace.newComposer.hasContent)
    await workspace.checkFirstInput(retry: true)
    XCTAssertEqual(workspace.selectedConversation?.thread.id, attempt.request.threadID)
    XCTAssertFalse(workspace.newComposer.hasContent)
    let bodies = fixture.state.value.withLock { $0.messages }
    XCTAssertEqual(bodies.first, bodies.last)
    XCTAssertEqual(fixture.state.value.withLock { $0.statusReads }, 1)
    let sends = try fixture.state.value.withLock { $0.messages }.map {
      try JSONDecoder().decode(MentionSend.self, from: $0)
    }
    XCTAssertEqual(sends.count, 2)
    XCTAssertEqual(sends[0].userMessage, expected)
    XCTAssertTrue(sends.allSatisfy(\.hasTextContent))
    XCTAssertEqual(
      sends[0].userMessage.parts.first?["threadId"]?.string, MentionNavigationFixture.thread(31))
    XCTAssertEqual(sends[0].clientEventId, sends[1].clientEventId)
  }

  func testRemovingOneOfTwoSameNamedDraftArtifactsSendsOnlyTheOtherIdentity() async throws {
    let fixture = AttachmentFlowFixture()
    func artifact(_ id: String) -> MessageJSON {
      .object([
        "type": .string("artifact"), "artifactId": .string(id),
        "titleSnapshot": .string("Plan.pdf")
      ])
    }
    let first = artifact("40000000-0000-4000-8000-000000000071")
    let second = artifact("40000000-0000-4000-8000-000000000072")
    let draft = ChatDraftDocument(parts: [first, second])
    fixture.state.value.withLock {
      $0.composerDrafts["/api/chat-drafts/composer"] = ComposerDraft(document: draft)
    }
    let workspace = fixture.http.workspace(draftsIn: CacheTestDirectory(owner: self))
    defer { await workspace.close().value }
    workspace.setPhase(.active)
    await workspace.prepareWorkspaceComposer()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document == draft
    }
    let host = UIHostingController(rootView: MentionComposerHarness(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    input.selectedRange = NSRange(location: 1, length: 0)
    input.deleteBackward()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts == [second]
    }
    await workspace.sendNewChat()
    let request = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let sent = try JSONDecoder().decode(MentionSend.self, from: request)
    XCTAssertEqual(sent.userMessage.parts, [second])
    XCTAssertTrue(sent.hasTextContent)
  }

  func testProjectScopeAndWebRankingPreserveFileAndFolderIdentity() throws {
    let project = try JSONDecoder().decode(
      ChatProject.self,
      from: Data(
        #"{"id":"74000000-0000-4000-8000-000000000099","name":"App Launch","createdAt":0,"updatedAt":0}"#
          .utf8))
    let threads = (1...5).map { index in
      ChatThread(
        id: MentionNavigationFixture.thread(index), title: "Launch \(index)",
        projectId: project.id, createdAt: .now, updatedAt: .now, sortAt: .now)
    }
    var source = ComposerMentionSource(
      threads: threads, projects: [project], threadID: threads[0].id)
    let files = (1...9).map { index in
      ComposerMentionSuggestion(
        referenceID: project.id, title: "Launch/\(index)",
        kind: index == 1 ? .directory : .file)
    }
    let rows = source.suggestions(for: "", files: files)
    XCTAssertEqual(rows.map(\.title), (1...8).map { "Launch/\($0)" } + ["App Launch"])
    XCTAssertEqual(Set(rows.map(\.id)).count, rows.count)
    XCTAssertEqual(
      rows[0].part,
      .object([
        "type": .string("workspace_file"),
        "workspaceId": .string(project.id), "path": .string("Launch/1"),
        "entryKind": .string("directory")
      ]))
    XCTAssertEqual(rows[1].part["entryKind"]?.string, "file")
    let matches = source.suggestions(for: "lAunCh")
    XCTAssertEqual(matches.map(\.kind), [.chat, .chat, .chat, .project])
    XCTAssertEqual(matches.first?.detail, "App Launch")
    XCTAssertEqual(source.request(for: "")?.project.id, project.id)
    source = ComposerMentionSource(
      threads: threads, projects: [project], threadID: MentionNavigationFixture.thread(9))
    XCTAssertNil(source.request(for: ""))
  }

  func testKeyboardPicksTheRightProjectAndSameNamedArtifactAndSendsTheirIDs() async throws {
    let project = try JSONDecoder().decode(
      ChatProject.self,
      from: Data(
        #"{"id":"74000000-0000-4000-8000-000000000099","name":"Launch","createdAt":0,"updatedAt":0}"#
          .utf8))
    let threadID = MentionNavigationFixture.thread(41)
    let plansRequested = expectation(description: "The composer requests matching project files")
    let fixture = AttachmentFlowFixture(mentionCandidates: { request in
      guard request.url?.path == "/api/chat-threads/\(threadID)/artifact-mention-candidates"
      else { throw URLError(.unsupportedURL) }
      if request.url?.query == "keyword=Launch" {
        return ChatHTTPResponse(
          body: #"{"projectId":"\#(project.id)","artifacts":[],"nextCursor":null}"#)
      }
      guard request.url?.query == "keyword=plan" else { throw URLError(.unsupportedURL) }
      plansRequested.fulfill()
      return ChatHTTPResponse(
        body: """
          {"projectId":"\(project.id)","nextCursor":null,"artifacts":[
            {"id":"\(MentionNavigationFixture.thread(51))","kind":"file","title":"Plan.pdf",
              "sourceChatThread":{"id":"\(threadID)","title":"Research"}},
            {"id":"\(MentionNavigationFixture.thread(52))","kind":"file","title":"Plan.pdf",
              "sourceChatThread":{"id":"\(MentionNavigationFixture.thread(42))","title":"Design"}}]}
          """)
    })
    let workspace = fixture.http.workspace()
    defer { await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    let source = ComposerMentionSource(
      threads: [
        ChatThread(
          id: threadID, title: "Research", projectId: project.id,
          createdAt: .now, updatedAt: .now, sortAt: .now)
      ], projects: [project], projectID: project.id)
    let host = UIHostingController(
      rootView: MentionComposerHarness(workspace: workspace, source: source))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let composer = workspace.newComposer
    input.insertText("@Launch")
    try await waitForBusinessResult { composer.editor.mentionSuggestions.first?.kind == .project }
    // Local projects are available before UIKit mounts the menu.
    let projectRow = "mention-project-\(project.id)"
    let hasProjectRow: @MainActor () -> Bool = {
      nativeViews(in: host.view).contains {
        $0.window === window && $0.accessibilityIdentifier == projectRow
      }
    }
    try await eventually(
      timeout: .seconds(executionTimeAllowance), message: mentionInputStatus(input), hasProjectRow)
    input.insertText("\n")
    try await waitForBusinessResult(watching: composer) {
      composer.document.parts.first?["projectId"]?.string == project.id
    }
    // The draft commits synchronously. Let UIKit finish the rich edit and dismiss
    // the old menu before starting the next query's request and row deadlines.
    try await eventually(
      timeout: .seconds(executionTimeAllowance), message: mentionInputStatus(input)
    ) {
      input.isFirstResponder && input.selectedRange == NSRange(location: 2, length: 0)
        && (input.undoManager?.groupingLevel ?? 0) == 0 && !hasProjectRow()
    }
    input.insertText("@plan")
    await fulfillment(of: [plansRequested], timeout: 3)
    try await waitForMentionRows(composer.editor, input: input, host: host.view)
    XCTAssertEqual(composer.editor.mentionSuggestions.map(\.detail), ["Research", "Design"])
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    input.insertText("\n")
    try await waitForBusinessResult(watching: composer) {
      composer.document.parts.contains { $0["type"]?.string == "artifact" }
    }
    await workspace.sendNewChat()
    let request = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let sent = try JSONDecoder().decode(MentionSend.self, from: request)
    XCTAssertEqual(
      sent.userMessage.parts,
      [
        .object([
          "type": .string("project"), "projectId": .string(project.id),
          "nameSnapshot": .string("Launch")
        ]),
        .object(["type": .string("text"), "text": .string(" ")]),
        .object([
          "type": .string("artifact"), "artifactId": .string(MentionNavigationFixture.thread(52)),
          "titleSnapshot": .string("Plan.pdf")
        ])
      ])
  }

  func testKeyboardSelectsTheIntendedDesktopAndSendsItsIdentityAfterEditing() async throws {
    let directoryRequested = expectation(description: "The composer requests the device directory")
    let fixture = AttachmentFlowFixture(computerDirectory: { request in
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Okou-Service-Access"), "1")
      directoryRequested.fulfill()
      return ChatHTTPResponse(
        body: """
          {"devices":[
            {"id":"19000000-0000-4000-8000-000000000001","displayName":"Mac","connections":[]},
            {"id":"19000000-0000-4000-8000-000000000002","displayName":"Mac","connections":[
              {"id":"29000000-0000-4000-8000-000000000002","kind":"android","displayName":"Phone"}]},
            {"id":"19000000-0000-4000-8000-000000000003","displayName":"Mac","connections":[
              {"id":"29000000-0000-4000-8000-000000000003","kind":"standalone","displayName":"Studio"}]},
            {"id":"19000000-0000-4000-8000-000000000004","displayName":"Mac","connections":[
              {"id":"29000000-0000-4000-8000-000000000004","kind":"desktop","displayName":"Work"}]}
          ]}
          """)
    })
    let workspace = fixture.http.workspace()
    defer { await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    await workspace.newModelSelection.open()
    let host = UIHostingController(
      rootView: MentionComposerHarness(workspace: workspace, models: workspace.newModelSelection))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let composer = workspace.newComposer
    input.insertText("@mAc")
    // Observe the directory read separately from rendering its rows in the keyboard menu.
    await fulfillment(of: [directoryRequested], timeout: 3)
    try await waitForMentionRows(composer.editor, input: input, host: host.view)
    let selectedID = "19000000-0000-4000-8000-000000000004"
    XCTAssertEqual(
      composer.editor.mentionSuggestions.map(\.referenceID),
      ["19000000-0000-4000-8000-000000000003", selectedID])
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    input.insertText("\n")
    try await waitForBusinessResult(watching: composer) {
      composer.document.parts.first?["type"]?.string == "remote_device"
    }
    input.insertText("Check the report")
    try await waitForBusinessResult(watching: composer) {
      composer.document.text == " Check the report"
    }
    await workspace.sendNewChat()
    let request = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let body = try JSONDecoder().decode(MessageJSON.self, from: request)
    XCTAssertEqual(
      body["userMessage"]?["parts"],
      .array([
        .object([
          "type": .string("remote_device"), "nameSnapshot": .string("Mac"),
          "deviceId": .string(selectedID)
        ]),
        .object(["type": .string("text"), "text": .string(" Check the report")])
      ]))
    XCTAssertEqual(body["hasTextContent"], .bool(true))
  }

  private func waitForMentionRows(
    _ editor: ComposerEditor, input: ComposerTextView, host: UIView,
    file: StaticString = #filePath, line: UInt = #line
  ) async throws {
    // Wake XCTest during the change. A separate main-actor task can run too late
    // while UIKit lays out the menu. Recheck after the setter finishes.
    let deadline = ContinuousClock.now + .seconds(3)
    while editor.mentionSuggestions.isEmpty {
      let changed = XCTestExpectation(description: "Mention suggestions changed")
      withObservationTracking {
        _ = editor.mentionSuggestions
      } onChange: {
        changed.fulfill()
      }
      let remaining = ContinuousClock.now.duration(to: deadline) / .seconds(1)
      let result = await XCTWaiter.fulfillment(of: [changed], timeout: max(0, remaining))
      try Task.checkCancellation()
      _ = try XCTUnwrap(
        result == .completed ? true : nil,
        "Mention suggestions \(result). " + mentionState(input, in: host),
        file: file, line: line)
    }
  }

  private func mentionKey(
    _ key: String, input: ComposerTextView, host: UIView,
    file: StaticString = #filePath, line: UInt = #line
  ) throws {
    let command = try XCTUnwrap(
      input.keyCommands?.first { $0.input == key && $0.modifierFlags.isEmpty },
      "Missing mention key \(String(reflecting: key)); " + mentionState(input, in: host),
      file: file, line: line)
    XCTAssertTrue(
      UIApplication.shared.sendAction(
        try XCTUnwrap(command.action, file: file, line: line), to: input, from: command, for: nil),
      "Unhandled mention key \(String(reflecting: key))", file: file, line: line)
  }
}

struct MentionSend: Decodable {
  let userMessage: ChatDraftDocument
  let clientEventId: String
  let hasTextContent: Bool
}
