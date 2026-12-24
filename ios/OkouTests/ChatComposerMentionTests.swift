import ChatData
import ChatDataTestSupport
import ChatDomain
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
    let (window, input) = try await mountFocusedComposer(host)
    defer { unmount(window) }
    let editor = workspace.newComposer.editor
    input.insertText("@")
    try await waitForMentionRows(editor, input: input, host: host.view)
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
    input.insertText("@")
    try await waitForBusinessResult { editor.mentionSuggestions.contains(target) }
    try mentionKey(UIKeyCommand.inputEscape, input: input, host: host.view)
    XCTAssertFalse(editor.handleMentionKey("\r", in: input))
    XCTAssertTrue(input.isFirstResponder)
    input.insertText("missing")
    input.insertText("\n")
    XCTAssertTrue(workspace.newChatDraft.hasSuffix("missing\n"))
    await workspace.sendNewChat()
    let sent = try onlyMessage(in: navigation.delivery)
    XCTAssertEqual(
      sent.userMessage.parts.compactMap { $0["threadId"]?.string },
      [MentionNavigationFixture.thread(35)])
    XCTAssertTrue(sent.userMessage.text.contains("研究"))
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
    let (window, input) = try await mountFocusedComposer(host)
    defer { unmount(window) }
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
    let navigation = MentionNavigationFixture(failSend: true)
    let fixture = navigation.delivery
    let workspace = try await navigation.workspace()
    defer { await workspace.close().value }
    let reference = try XCTUnwrap(workspace.mentionTestSource.suggestions(for: "plan").first)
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
    XCTAssertEqual(bodies.count, 2)
    XCTAssertEqual(bodies.first, bodies.last)
    XCTAssertEqual(fixture.state.value.withLock { $0.statusReads }, 1)
    let sent = try JSONDecoder().decode(MentionSend.self, from: XCTUnwrap(bodies.first))
    XCTAssertEqual(sent.userMessage, expected)
    XCTAssertTrue(sent.hasTextContent)
    XCTAssertEqual(
      sent.userMessage.parts.first?["threadId"]?.string, MentionNavigationFixture.thread(31))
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
    let (window, input) = try await mountFocusedComposer(host)
    defer { unmount(window) }
    input.selectedRange = NSRange(location: 1, length: 0)
    input.deleteBackward()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts == [second]
    }
    await workspace.sendNewChat()
    XCTAssertEqual(try onlyMessage(in: fixture).userMessage.parts, [second])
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

  func testProjectSearchSendsTheChosenArtifactEvenWhenTitlesMatch() async throws {
    let project = try JSONDecoder().decode(
      ChatProject.self,
      from: Data(
        #"{"id":"74000000-0000-4000-8000-000000000099","name":"Launch","createdAt":0,"updatedAt":0}"#
          .utf8))
    let threadID = MentionNavigationFixture.thread(41)
    let fixture = AttachmentFlowFixture(mentionCandidates: { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat-threads/\(threadID)/artifact-mention-candidates",
          query: ["keyword": "plan"])
      else { throw URLError(.unsupportedURL) }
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
    let composer = workspace.newComposer
    let search = composer.mentionSearch
    search.update(try XCTUnwrap(source.request(for: "plan")))
    let matches = try await composer.store.get(search.artifacts).value
    let artifacts = source.suggestions(for: "plan", artifacts: matches.values)
    XCTAssertEqual(artifacts.map(\.detail), ["Research", "Design"])
    let launch = try XCTUnwrap(source.suggestions(for: "Launch").first)
    let plan = try XCTUnwrap(artifacts.first { $0.detail == "Design" })
    let sent = try await send(
      workspace, fixture: fixture,
      parts: [launch.part, .object(["type": .string("text"), "text": .string(" ")]), plan.part])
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

  func testComputerSearchFiltersUnavailableDevicesAndSendsTheChosenIdentity() async throws {
    let fixture = AttachmentFlowFixture(computerDirectory: { request in
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Okou-Service-Access"), "1")
      guard matchesChatRequest(request, method: "GET", path: "/api/remote-devices/directory") else {
        throw URLError(.unsupportedURL)
      }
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
    let devices = try await workspace.graph.get(workspace.modelStore.remoteDevices.directory).value
    let matches = ComposerMentionSource(threads: []).suggestions(for: "mAc", devices: devices)
    let selectedID = "19000000-0000-4000-8000-000000000004"
    XCTAssertEqual(
      matches.map(\.referenceID),
      ["19000000-0000-4000-8000-000000000003", selectedID])
    let target = try XCTUnwrap(matches.last)
    let sent = try await send(
      workspace, fixture: fixture,
      parts: [target.part, .object(["type": .string("text"), "text": .string(" Check the report")])]
    )
    XCTAssertEqual(
      sent.userMessage.parts,
      [
        .object([
          "type": .string("remote_device"), "nameSnapshot": .string("Mac"),
          "deviceId": .string(selectedID)
        ]),
        .object(["type": .string("text"), "text": .string(" Check the report")])
      ])
  }

  private func send(
    _ workspace: WorkspaceStore, fixture: AttachmentFlowFixture, parts: [MessageJSON]
  ) async throws -> MentionSend {
    let composer = workspace.newComposer
    composer.editBlock(
      try XCTUnwrap(composer.editorBlocks.first).id, document: ChatDraftDocument(parts: parts))
    await workspace.sendNewChat()
    return try onlyMessage(in: fixture)
  }

  private func onlyMessage(in fixture: AttachmentFlowFixture) throws -> MentionSend {
    let messages = fixture.state.value.withLock { $0.messages }
    XCTAssertEqual(messages.count, 1)
    let sent = try JSONDecoder().decode(MentionSend.self, from: XCTUnwrap(messages.first))
    XCTAssertTrue(sent.hasTextContent)
    return sent
  }

  private func waitForMentionRows(
    _ editor: ComposerEditor, input: ComposerTextView, host: UIView
  ) async throws {
    try await waitForBusinessResult(message: mentionState(input, in: host)) {
      !editor.mentionSuggestions.isEmpty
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
