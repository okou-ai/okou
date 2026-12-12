import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatComposerWorkflowTests: XCTestCase {
  func testWorkflowInsertionAndUndoPreserveNativeChatReferences() async throws {
    let fixture = MentionNavigationFixture(workflows: { _ in
      ChatHTTPResponse(body: workflowResponse)
    })
    let workspace = try await fixture.workspace()
    defer { await workspace.close().value }
    let host = UIHostingController(rootView: WorkflowNewChatHost(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(inputs(in: host.view).first)
    try await focusMentionInput(input)
    input.insertText("Before @")
    let firstChat = try XCTUnwrap(
      workspace.mentionTestSource.suggestions(for: "").first)
    try await waitForBusinessResult(watching: workspace) {
      workspace.newComposer.editor.mentionSuggestions.contains(firstChat)
    }
    workspace.newComposer.editor.insertMention(firstChat)
    let references = workspace.newComposer.document.parts.filter { $0["type"]?.string != "text" }
    XCTAssertEqual(references.map { $0["type"]?.string }, ["chat_thread"])
    input.insertText(" /rel after")
    let slash = (input.text as NSString).range(of: "/rel")
    input.selectedRange = NSRange(location: NSMaxRange(slash), length: 0)
    let workflows = workspace.newComposer.editor.workflows
    try await waitForBusinessResult(
      message: "Waiting for the /rel query; " + mentionInputStatus(input)
        + "; selection: \(input.selectedRange)"
    ) {
      workflows.query == "rel"
    }
    _ = try await workflows.resources.store.get(workflows.resources.matches).value
    // Native keyboard activation uses the displayed candidate snapshot without requiring
    // UIKit to materialize a particular cell. The next test retains row activation coverage.
    try await eventually(
      message:
        "Waiting for native Workflow keyboard candidates; query: \(String(reflecting: workflows.query)); "
        + "matches: \(workflows.matches.map(\.id)); " + mentionInputStatus(input)
    ) {
      workflows.matches.contains { $0.id == ComposerFixtureWorkflowID.release }
        && input.keyCommands?.contains { $0.input == UIKeyCommand.inputDownArrow } == true
    }
    let releaseWorkflow = try XCTUnwrap(
      workflows.matches.first { $0.id == ComposerFixtureWorkflowID.release })
    let down = try XCTUnwrap(input.keyCommands?.first { $0.input == UIKeyCommand.inputDownArrow })
    _ = input.perform(down.action, with: down)
    let confirm = try XCTUnwrap(input.keyCommands?.first { $0.input == "\r" })
    _ = input.perform(confirm.action, with: confirm)
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft.contains("/release after")
    }
    XCTAssertTrue(input.text.contains("/release after"))
    XCTAssertEqual(
      workspace.newComposer.document.parts.filter { $0["type"]?.string != "text" }, references)
    XCTAssertTrue(input.isFirstResponder)
    try await eventually { input.undoManager?.groupingLevel == 0 }
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft.contains("/rel after")
    }
    XCTAssertTrue(input.text.contains("/rel after"))
    XCTAssertEqual(
      workspace.newComposer.document.parts.filter { $0["type"]?.string != "text" }, references)
    input.undoManager?.redo()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft.contains("/release after")
    }
    XCTAssertTrue(input.text.contains("/release after"))
    XCTAssertEqual(
      workspace.newComposer.document.parts.filter { $0["type"]?.string != "text" }, references)
    input.selectedRange = NSRange(location: input.text.utf16.count, length: 0)
    input.insertText(" @")
    let chat = try XCTUnwrap(
      workspace.mentionTestSource.suggestions(for: "").first)
    try await waitForBusinessResult(watching: workspace) {
      workspace.newComposer.editor.mentionSuggestions.contains(chat)
    }
    workspace.newComposer.editor.insertMention(chat)
    XCTAssertEqual(
      workspace.newComposer.document.parts.filter { $0["type"]?.string != "text" }.map {
        $0["type"]?.string
      }, ["chat_thread", "chat_thread"])
    XCTAssertTrue(input.text.contains("/release after"))
    let documentAfterMention = workspace.newComposer.document
    let selectionAfterMention = input.selectedRange
    XCTAssertFalse(workflows.handleKey(UIKeyCommand.inputDownArrow, in: input))
    XCTAssertFalse(workflows.handleKey("\r", in: input))
    // A late tap on the previously displayed workflow must also leave the draft and caret intact.
    workflows.insert(releaseWorkflow)
    XCTAssertEqual(workspace.newComposer.document, documentAfterMention)
    XCTAssertEqual(input.selectedRange, selectionAfterMention)
    XCTAssertTrue(input.isFirstResponder)
  }

  func testWorkflowInsertionUsesOnlyTheActiveUTF16TokenAndKeepsFocusAndUndo() async throws {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    let host = UIHostingController(rootView: composer(conversation))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(inputs(in: host.view).first)
    try await focusMentionInput(input)
    input.insertText("🌷 Keep /rel tail")
    input.selectedRange = NSRange(location: "🌷 Keep /rel".utf16.count, length: 0)
    let workflow = try await workflowCell(ComposerFixtureWorkflowID.release, in: host.view)
    XCTAssertTrue(workflow.accessibilityActivate())
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "🌷 Keep /release tail"
    }
    XCTAssertEqual(input.selectedRange, NSRange(location: "🌷 Keep /release".utf16.count, length: 0))
    XCTAssertTrue(input.isFirstResponder)
    XCTAssertTrue(source.recentIDs().isEmpty)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    try await eventually { input.undoManager?.groupingLevel == 0 }
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "🌷 Keep /rel tail"
    }
    input.undoManager?.redo()
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "🌷 Keep /release tail"
    }
    input.insertText(" edited")
    XCTAssertTrue(conversation.draft.contains("edited"))
  }

  func testNativeSelectionAndEscapePreventWorkflowInsertionAndNumericQueryInsertsOnlyItsMatch()
    async throws
  {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    let host = UIHostingController(rootView: composer(conversation))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(inputs(in: host.view).first)
    try await focusMentionInput(input)
    try await type("First paragraph\n/release", in: input, conversation: conversation)
    let workflows = conversation.composer.editor.workflows
    // Keyboard candidates belong to the native table, not business Observation state.
    _ = try await workflowCell(ComposerFixtureWorkflowID.release, in: host.view)
    input.selectedRange = NSRange(location: 0, length: 5)
    try await waitForBusinessResult { workflows.query == nil }
    XCTAssertFalse(workflows.handleKey("\r", in: input))
    XCTAssertEqual(conversation.draft, "First paragraph\n/release")
    input.selectedRange = NSRange(location: input.text.utf16.count, length: 0)
    _ = try await workflowCell(ComposerFixtureWorkflowID.release, in: host.view)
    XCTAssertTrue(workflows.handleKey(UIKeyCommand.inputEscape, in: input))
    XCTAssertFalse(workflows.handleKey("\r", in: input))
    XCTAssertEqual(conversation.draft, "First paragraph\n/release")
    XCTAssertTrue(input.isFirstResponder)
    try await type("/r12", in: input, conversation: conversation)
    _ = try await workflowCell(ComposerFixtureWorkflowID.report12, in: host.view)
    let numeric = try XCTUnwrap(
      workflows.matches.first { $0.id == ComposerFixtureWorkflowID.report12 })
    workflows.insert(numeric)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "/report-12 "
    }
    try await type("/r14", in: input, conversation: conversation)
    _ = try await workflows.resources.store.get(workflows.resources.matches).value
    input.insertText("\n")
    XCTAssertEqual(conversation.draft, "/r14\n")
  }

  func testIMEConfirmationCannotInsertWorkflowOrSend() async throws {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    let host = UIHostingController(rootView: composer(conversation))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(inputs(in: host.view).first)
    try await focusMentionInput(input)
    let workflows = conversation.composer.editor.workflows
    input.insertText("/")
    try await waitForDisplayedWorkflow(
      ComposerFixtureWorkflowID.morning, in: input, workflows: workflows)
    host.view.layoutIfNeeded()
    let table = try XCTUnwrap(workflowTable(in: host.view))
    table.layoutIfNeeded()
    let savedRow = try XCTUnwrap(
      table.visibleCells.first {
        $0.accessibilityIdentifier == "workflow-" + ComposerFixtureWorkflowID.morning
      })
    input.setMarkedText("rel", selectedRange: NSRange(location: 3, length: 0))
    XCTAssertNotNil(input.markedTextRange)
    XCTAssertTrue(savedRow.accessibilityActivate())
    XCTAssertEqual(input.text, "/rel")
    input.unmarkText()
    input.insertText("\n")
    XCTAssertEqual(input.text, "/rel\n")
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    // The confirming newline can reach the draft before UIKit settles composition.
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      DispatchQueue.main.async { continuation.resume() }
    }
    try Task.checkCancellation()
    try await type("/rel", in: input, conversation: conversation)
    try await waitForDisplayedWorkflow(
      ComposerFixtureWorkflowID.release, in: input, workflows: workflows)
    let down = try XCTUnwrap(input.keyCommands?.first { $0.input == UIKeyCommand.inputDownArrow })
    _ = input.perform(down.action, with: down)
    let confirm = try XCTUnwrap(input.keyCommands?.first { $0.input == "\r" })
    XCTAssertEqual(confirm.modifierFlags, [])
    _ = input.perform(confirm.action, with: confirm)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "/release "
    }
    XCTAssertTrue(input.isFirstResponder)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
  }

  func testQuotedNoteKeepsQuoteAndAttachmentAndRecordsOnlyTypedWorkflowAfterSend() async throws {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    let message = ChatMessage(
      id: "assistant", role: .assistant, text: "Quoted /rel", createdAt: .now,
      isQueued: false, isError: false)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: NSRange(location: 0, length: message.text.utf16.count)))
    let note = try XCTUnwrap(conversation.composer.addFeedback(selection))
    conversation.composer.editBlock(note, text: "Please /release ")
    XCTAssertEqual(conversation.composer.document.parts.first?["quote"]?.string, "Quoted /rel")
    conversation.attachmentDraft.importFiles([try attachmentFile()])
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.attachmentDraft.isReady && conversation.attachmentDraft.hasAttachments
    }
    await conversation.send()
    XCTAssertEqual(source.recentIDs(), [ComposerFixtureWorkflowID.release])
    let body = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let request = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
    let document = try XCTUnwrap(request["userMessage"] as? [String: Any])
    let parts = try XCTUnwrap(document["parts"] as? [[String: Any]])
    XCTAssertTrue(parts.contains { $0["type"] as? String == "file" })
    let feedback = try XCTUnwrap(parts.first { $0["type"] as? String == "feedback" })
    XCTAssertEqual(feedback["quote"] as? String, "Quoted /rel")
    XCTAssertEqual(
      (feedback["note"] as? [[String: Any]])?.first?["text"] as? String, "Please /release ")
  }
}

@MainActor
final class ComposerWorkflowResourceTests: XCTestCase {

  func testWorkflowHTTPFailureCanBeRetriedAndClosedWorkspaceRejectsLateResults() async throws {
    let gate = WorkflowGate()
    let started = expectation(description: "Initial Workflow request")
    let attempts = WorkflowCounter()
    let fixture = AttachmentFlowFixture(workflows: { _ in
      let count = attempts.value.withLock {
        $0 += 1
        return $0
      }
      if count == 1 {
        started.fulfill()
        await gate.wait()
        return ChatHTTPResponse(body: workflowResponse)
      }
      return count == 2
        ? ChatHTTPResponse(
          status: 503, body: #"{"error":{"message":"Workflows temporarily unavailable"}}"#)
        : ChatHTTPResponse(
          body:
            #"[{"id":"\#(ComposerFixtureWorkflowID.fresh)","name":"fresh","displayName":null,"description":"Current workspace only"}]"#
        )
    })
    let workspace = WorkspaceStore(client: fixture.http.client, webURL: fixture.http.baseURL)
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    let source = workspace.composerWorkflows
    let old = Task { try await source.load() }
    addTeardownBlock {
      old.cancel()
      gate.open()
      _ = try? await old.value
    }
    await fulfillment(of: [started], timeout: 3)
    do {
      _ = try await source.load()
      XCTFail("The HTTP failure must remain visible to the caller")
    } catch {
      XCTAssertEqual(error.localizedDescription, "Workflows temporarily unavailable")
    }
    let current = try await source.load()
    XCTAssertEqual(current.map(\.name), ["fresh"])
    let closing = workspace.close()
    gate.open()
    defer { await closing.value }
    do {
      _ = try await old.value
      XCTFail("A closed workspace must not accept a late Workflow response")
    } catch is CancellationError {}
  }

  func testRecentUseIsRecordedAfterSuccessfulRetryAndPersistsWithinWorkspaceOnly() async throws {
    let fixture = workflowFixture(failSend: true)
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let scope = ChatCacheScope(apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "one")
    let storage = ChatDraftStorage(scope: scope, directory: directory)
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: storage, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    conversation.draft = "/release "
    XCTAssertTrue(source.recentIDs().isEmpty)
    await conversation.send()
    XCTAssertTrue(source.recentIDs().isEmpty)
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertTrue(pending.needsRetry)
    await conversation.retry(pending)
    XCTAssertEqual(source.recentIDs(), [ComposerFixtureWorkflowID.release])
    let reopened = ComposerWorkflowSource(
      client: fixture.http.client, storage: storage, didFail: { _ in })
    defer { reopened.close() }
    XCTAssertEqual(reopened.recentIDs(), [ComposerFixtureWorkflowID.release])
    let other = ComposerWorkflowSource(
      client: fixture.http.client,
      storage: ChatDraftStorage(
        scope: ChatCacheScope(apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "two"),
        directory: directory), didFail: { _ in })
    defer { other.close() }
    XCTAssertTrue(other.recentIDs().isEmpty)
    let available = try await reopened.load()
    let recent = ComposerWorkflowSearch.matches(available, query: "", recent: reopened.recentIDs())
    XCTAssertEqual(recent.first?.name, "release")
  }

  func testNewChatWorkflowSurvivesReopenAndUsesTextProtocol() async throws {
    let fixture = workflowFixture()
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    addTeardownBlock {
      if FileManager.default.fileExists(atPath: directory.path) {
        try FileManager.default.removeItem(at: directory)
      }
    }
    let storage = ChatDraftStorage(
      scope: ChatCacheScope(
        apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "workspace"),
      directory: directory)
    let workspace = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, draftStorage: storage)
    workspace.setPhase(.active)
    await workspace.prepareWorkspaceComposer()
    workspace.newChatDraft = "Summarize /morning-brief "
    XCTAssertEqual(workspace.newChatDraft, "Summarize /morning-brief ")
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    await workspace.newComposer.synchronize()
    await workspace.close().value
    let reopened = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, draftStorage: storage)
    addTeardownBlock { @MainActor in await reopened.close().value }
    await reopened.prepareWorkspaceComposer()
    XCTAssertEqual(reopened.newChatDraft, "Summarize /morning-brief ")
    XCTAssertTrue(reopened.composerWorkflows.recentIDs().isEmpty)
    await reopened.sendNewChat()
    XCTAssertEqual(reopened.selectedThreadID, AttachmentFlowFixture.threadID)
    XCTAssertEqual(reopened.composerWorkflows.recentIDs(), [ComposerFixtureWorkflowID.morning])
    let body = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let sent = try JSONDecoder().decode(AttachmentFlowFixture.Message.self, from: body)
    XCTAssertEqual(sent.userMessage.parts.map(\.type), ["text"])
    XCTAssertEqual(sent.userMessage.parts.first?.text, "Summarize /morning-brief")
  }

  func testCandidateGraphSharesHTTPAcrossQueriesAndRetriesOriginalFailure() async throws {
    let gate = WorkflowGate()
    let started = expectation(description: "Candidate HTTP read started")
    let attempts = WorkflowCounter()
    let fixture = AttachmentFlowFixture(workflows: { _ in
      let attempt = attempts.value.withLock {
        $0 += 1
        return $0
      }
      if attempt == 1 {
        started.fulfill()
        await gate.wait()
      }
      if attempt == 2 {
        return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Try again"}}"#)
      }
      return ChatHTTPResponse(body: workflowResponse)
    })
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let resources = ComposerWorkflowResources(graph: makeTestWorkspaceGraph())
    defer {
      resources.dismiss()
      source.close()
      gate.open()
    }
    resources.update(query: "rel")
    resources.reload(source: source)
    let first = try resources.store.get(resources.matches)
    addTeardownBlock { @MainActor in
      resources.dismiss()
      gate.open()
      _ = await first.result
    }
    await fulfillment(of: [started], timeout: 2)
    resources.update(query: "morning")
    let latest = try resources.store.get(resources.matches)
    gate.open()
    let matches = try await latest.value
    XCTAssertEqual(matches.values.map(\.id), [ComposerFixtureWorkflowID.morning])
    XCTAssertEqual(attempts.value.withLock { $0 }, 1)
    resources.reload(source: source)
    do {
      _ = try await resources.store.get(resources.matches).value
      XCTFail("The candidate resource must preserve its HTTP failure")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 503)
    }
    resources.reload(source: source)
    let recovered = try await resources.store.get(resources.matches).value
    XCTAssertEqual(recovered.values.map(\.id), [ComposerFixtureWorkflowID.morning])
  }

  func testCandidateReplacementAndDismissalCancelTheirOriginalHTTP() async throws {
    let oldGate = WorkflowGate()
    let dismissedGate = WorkflowGate()
    let started = expectation(description: "Original candidate request reached HTTP")
    let dismissedStarted = expectation(description: "Dismissed candidate request reached HTTP")
    let pendingCount = WorkflowCounter()
    let cancelled = expectation(description: "Original HTTP observed cancellation")
    cancelled.expectedFulfillmentCount = 2
    let fixture = AttachmentFlowFixture(workflows: { _ in
      let attempt = pendingCount.value.withLock {
        $0 += 1
        return $0
      }
      if attempt != 2 {
        if attempt == 1 {
          started.fulfill()
          await oldGate.wait()
        } else {
          dismissedStarted.fulfill()
          await dismissedGate.wait()
        }
        XCTAssertTrue(Task.isCancelled)
        cancelled.fulfill()
      }
      return ChatHTTPResponse(body: workflowResponse)
    })
    let source = ComposerWorkflowSource(
      client: fixture.http.client, storage: nil, didFail: { _ in })
    let resources = ComposerWorkflowResources(graph: makeTestWorkspaceGraph())
    defer {
      resources.dismiss()
      source.close()
      oldGate.open()
      dismissedGate.open()
    }
    resources.update(query: "rel")
    resources.reload(source: source)
    let old = try resources.store.get(resources.matches)
    addTeardownBlock { @MainActor in
      resources.dismiss()
      oldGate.open()
      dismissedGate.open()
      _ = await old.result
    }
    await fulfillment(of: [started], timeout: 2)
    // The replacement request can resolve independently.
    resources.reload(source: source)
    let fresh = try await resources.store.get(resources.matches).value
    XCTAssertEqual(fresh.values.first?.id, ComposerFixtureWorkflowID.quick)
    resources.reload(source: source)
    let dismissed = try resources.store.get(resources.matches)
    addTeardownBlock { @MainActor in
      resources.dismiss()
      oldGate.open()
      dismissedGate.open()
      _ = await dismissed.result
    }
    await fulfillment(of: [dismissedStarted], timeout: 2)
    resources.dismiss()
    await fulfillment(of: [cancelled], timeout: 2)
    XCTAssertFalse(resources.owns(fresh))
    let empty = try await resources.store.get(resources.matches).value
    XCTAssertTrue(empty.values.isEmpty)
  }
}

@MainActor
extension XCTestCase {

  fileprivate func workflowFixture(failSend: Bool = false)
    -> AttachmentFlowFixture
  {
    AttachmentFlowFixture(
      failSend: failSend,
      workflows: { request in
        guard request.url?.query == nil else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(body: workflowResponse)
      })
  }
  fileprivate func composer(_ conversation: ConversationStore) -> some View {
    StoreProvider(conversation.composer.store) {
      ChatComposerView(
        isBusy: conversation.isSending, showsProgress: false, canStop: false, needsUpgrade: false,
        error: conversation.error, attachmentURL: conversation.webURL,
        draftState: conversation.composer,
        submit: { await conversation.send() }, refresh: nil,
        workflowSource: conversation.workflowSource
      )
      .frame(maxHeight: .infinity, alignment: .bottom)
      .background(Color(uiColor: .systemBackground))
      .composerSuggestionOverlay()
    }
  }
  fileprivate func inputs(in view: UIView) -> [ComposerTextView] {
    if let view = view as? ComposerTextView { return [view] }
    return view.subviews.flatMap { inputs(in: $0) }
  }
  fileprivate func workflowTable(in view: UIView) -> UITableView? {
    if let table = view as? UITableView, table.accessibilityIdentifier == "workflow-suggestions" {
      return table
    }
    return view.subviews.compactMap { workflowTable(in: $0) }.first
  }
  fileprivate func workflowCell(_ id: String, in view: UIView) async throws -> UITableViewCell {
    func cell() -> UITableViewCell? {
      nativeViews(in: view).compactMap { $0 as? UITableViewCell }.first {
        $0.accessibilityIdentifier == "workflow-" + id
      }
    }
    try await eventually { cell() != nil }
    return try XCTUnwrap(cell())
  }
  fileprivate func waitForDisplayedWorkflow(
    _ id: String, in input: ComposerTextView, workflows: ComposerWorkflowSuggestions
  ) async throws {
    let started = ContinuousClock.now
    let matches = try await workflows.resources.store.get(workflows.resources.matches).value
    _ = try XCTUnwrap(matches.values.first { $0.id == id }, mentionInputStatus(input))
    try await waitForBusinessResult(
      timeout: executionTimeAllowance,
      message: "Waiting for native Workflow candidate \(id). " + mentionInputStatus(input)
    ) {
      workflows.matches.contains { $0.id == id }
    }
    print(
      "Workflow IME candidate \(id) displayed after \(started.duration(to: .now)); "
        + "composition settling=\(input.isSettlingComposition)")
  }
  fileprivate func type(_ text: String, in input: ComposerTextView, conversation: ConversationStore)
    async throws
  {
    input.selectedRange = NSRange(location: 0, length: input.text.utf16.count)
    input.insertText(text)
    try await waitForBusinessResult(watching: conversation.composer) { conversation.draft == text }
  }
  fileprivate func attachmentFile() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(
      UUID().uuidString + ".txt")
    try Data("notes".utf8).write(to: url)
    addTeardownBlock { try? FileManager.default.removeItem(at: url) }
    return url
  }
}

private struct WorkflowNewChatHost: View {
  let workspace: WorkspaceStore
  var body: some View {
    StoreProvider(workspace.graph) {
      WorkflowNewChatComposer(workspace: workspace)
        .frame(maxHeight: .infinity, alignment: .bottom)
        .composerSuggestionOverlay()
    }
    // Production replaces the workspace root at its scope boundary.
    .id(ObjectIdentifier(workspace))
  }
}

/// Resolves the workspace's status from the session graph, as production's new chat composer
/// does.
private struct WorkflowNewChatComposer: View {
  let workspace: WorkspaceStore
  @ResolvedValue private var shell: WorkspaceStore.Shell?

  init(workspace: WorkspaceStore) {
    self.workspace = workspace
    _shell = ResolvedValue(workspace.shellValue)
  }

  var body: some View {
    let status = shell ?? workspace.shell
    ChatComposerView(
      isBusy: status.isCreating, showsProgress: false, canStop: false,
      needsUpgrade: status.needsUpgrade, error: status.error,
      attachmentURL: workspace.webURL, draftState: status.newComposer,
      submit: { await workspace.sendNewChat() }, refresh: nil,
      mentionSource: workspace.mentionTestSource,
      workflowSource: workspace.composerWorkflows
    )
  }
}

enum ComposerFixtureWorkflowID {
  static let fresh = "77000000-0000-4000-8000-000000000001"
  static let release = "77000000-0000-4000-8000-000000000002"
  static let quick = "77000000-0000-4000-8000-000000000003"
  static let prerelease = "77000000-0000-4000-8000-000000000004"
  static let research = "77000000-0000-4000-8000-000000000005"
  static let report12 = "77000000-0000-4000-8000-000000000006"
  static let report132 = "77000000-0000-4000-8000-000000000007"
  static let morning = "77000000-0000-4000-8000-000000000008"
}

private let workflowResponse =
  #"[{"id":"\#(ComposerFixtureWorkflowID.release)","name":"release","displayName":"Release notes","description":"Summarize the latest changes"},{"id":"\#(ComposerFixtureWorkflowID.quick)","name":"rel","displayName":null,"description":"Quick release check"},{"id":"\#(ComposerFixtureWorkflowID.prerelease)","name":"pre-release","displayName":null,"description":"Prepare a release"},{"id":"\#(ComposerFixtureWorkflowID.research)","name":"research-notes","displayName":"Research notes","description":"Related release research"},{"id":"\#(ComposerFixtureWorkflowID.report12)","name":"report-12","displayName":null,"description":null},{"id":"\#(ComposerFixtureWorkflowID.report132)","name":"report-132","displayName":null,"description":null},{"id":"\#(ComposerFixtureWorkflowID.morning)","name":"morning-brief","displayName":"Morning brief","description":"A daily overview"}]"#

private final class WorkflowCounter: Sendable { let value = Mutex(0) }
private final class WorkflowGate: Sendable {
  private let stream: AsyncStream<Void>
  private let continuation: AsyncStream<Void>.Continuation

  init() {
    let pair = AsyncStream<Void>.makeStream()
    stream = pair.stream
    continuation = pair.continuation
  }

  func wait() async { for await _ in stream { return } }
  func open() { continuation.finish() }
}
