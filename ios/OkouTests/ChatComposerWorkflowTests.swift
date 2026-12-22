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
  func testIMEConfirmationCannotInsertWorkflowOrSend() async throws {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(client: fixture.http.client, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    defer {
      conversation.close()
      source.close()
    }
    let host = UIHostingController(rootView: composer(conversation))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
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
    // The input bridge resumes suggestions on the next main-queue turn after unmarkText.
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      DispatchQueue.main.async { continuation.resume() }
    }
    try Task.checkCancellation()
    XCTAssertEqual(conversation.composer.document.text, "/rel\n")
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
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
    XCTAssertEqual(conversation.composer.document.text, "/release ")
    XCTAssertTrue(input.isFirstResponder)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
  }
}

@MainActor
final class ComposerWorkflowResourceTests: XCTestCase {
  func testReopenedDraftSendsSlashCommandAndLinkAsTextWithoutLoadingTheMenu() async throws {
    // The catalog is available only to menu interactions. This fixture rejects any workflow request.
    let fixture = AttachmentFlowFixture()
    let text = "Summarize /morning-brief https://example.invalid/notes for 12/22"
    let directory = CacheTestDirectory(owner: self)
    let workspace = fixture.http.workspace(draftsIn: directory)
    workspace.setPhase(.active)
    await workspace.prepareWorkspaceComposer()
    workspace.newChatDraft = text + " "
    XCTAssertEqual(workspace.newChatDraft, text + " ")
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    await workspace.newComposer.synchronize()
    await workspace.close().value
    let reopened = fixture.http.workspace(draftsIn: directory)
    addTeardownBlock { @MainActor in await reopened.close().value }
    await reopened.prepareWorkspaceComposer()
    XCTAssertEqual(reopened.newChatDraft, text + " ")
    await reopened.sendNewChat()
    XCTAssertEqual(
      reopened.selectedThreadID, try XCTUnwrap(fixture.state.value.withLock { $0.firstThreadID }))
    let messages = fixture.state.value.withLock { $0.messages }
    XCTAssertEqual(messages.count, 1)
    let body = try XCTUnwrap(messages.first)
    let sent = try JSONDecoder().decode(AttachmentFlowFixture.Message.self, from: body)
    XCTAssertEqual(sent.userMessage.parts.map(\.type), ["text"])
    XCTAssertEqual(sent.userMessage.parts.first?.text, text)
  }

  func testSlashMenuRanksMatchesByRelevanceThenNameAfterSendingACommand() async throws {
    let fixture = workflowFixture()
    let source = ComposerWorkflowSource(client: fixture.http.client, didFail: { _ in })
    let conversation = fixture.conversation(workflowSource: source)
    let resources = conversation.composer.editor.workflows.resources
    defer {
      resources.dismiss()
      conversation.close()
      source.close()
    }
    conversation.draft = "/research-notes"
    await conversation.send()
    XCTAssertEqual(
      try fixture.sentMessages().first?.userMessage.parts.first?.text, "/research-notes")

    resources.update(query: "re")
    resources.reload(source: source)
    let matches = try await resources.store.get(resources.matches).value
    XCTAssertEqual(
      matches.values.map(\.name),
      ["rel", "release", "report-12", "report-132", "research-notes", "pre-release"])
  }

  func testCandidateReplacementAndDismissalCancelTheirOriginalHTTP() async throws {
    let oldGate = HTTPResponseGate()
    let dismissedGate = HTTPResponseGate()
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
    let source = ComposerWorkflowSource(client: fixture.http.client, didFail: { _ in })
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
  fileprivate func workflowFixture() -> AttachmentFlowFixture {
    AttachmentFlowFixture(workflows: { _ in ChatHTTPResponse(body: workflowResponse) })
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
  fileprivate func workflowTable(in view: UIView) -> UITableView? {
    if let table = view as? UITableView, table.accessibilityIdentifier == "workflow-suggestions" {
      return table
    }
    return view.subviews.compactMap { workflowTable(in: $0) }.first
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
