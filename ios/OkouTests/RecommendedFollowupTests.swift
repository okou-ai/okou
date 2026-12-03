import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class RecommendedFollowupTests: XCTestCase {
  func testRecommendedTextAppendsSelectsAndKeepsNativeFocusAndUndoWithoutSending() async throws {
    let fixture = ConversationHistoryFixture(count: 1)
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let host = UIHostingController(rootView: MentionComposerHarness(state: conversation.composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    let editor = conversation.composer.editor
    let first = "Create a presentation outline"
    let second = "Compare the alternatives"
    try await focusMentionInput(input)
    input.insertText("Keep the context 🧭")
    editor.selectOrAppendText(first)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "Keep the context 🧭\n" + first
    }
    try await eventually { input.isFirstResponder }
    XCTAssertEqual(input.selectedRange.length, 0)
    editor.selectOrAppendText(first)
    XCTAssertEqual((input.text as NSString).substring(with: input.selectedRange), first)
    XCTAssertEqual(conversation.draft, "Keep the context 🧭\n" + first)

    editor.selectOrAppendText(second)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft.hasSuffix(first + "\n" + second)
    }
    replaceInput("Before " + second + " after " + second, in: input)
    editor.selectOrAppendText(second)
    XCTAssertEqual(input.selectedRange, NSRange(location: 7, length: second.utf16.count))
    XCTAssertTrue(input.isFirstResponder)
    input.undoManager?.removeAllActions()
    let beforeLongPrompt = conversation.draft
    let longPrompt =
      "What risks should we discuss next? " + String(repeating: "More context. ", count: 20)
    editor.selectOrAppendText(longPrompt)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft.hasSuffix(longPrompt.trimmingCharacters(in: .whitespacesAndNewlines))
    }
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == beforeLongPrompt
    }
    replaceInput("", in: input)
    editor.selectOrAppendText(first)
    try await waitForBusinessResult(watching: conversation.composer) { conversation.draft == first }
    replaceInput("Keep the trailing paragraph\n   ", in: input)
    editor.selectOrAppendText(first)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.draft == "Keep the trailing paragraph\n   " + first
    }
    XCTAssertFalse(
      fixture.requests.values.withLock {
        $0.contains { $0.contains("/api/chat/events") || $0.contains("generat") }
      })
  }

  func testPlaceholderAcceptanceEditsOnlyAnEmptyUnmarkedDraft() async throws {
    let fixture = ConversationHistoryFixture(count: 1)
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let state = conversation.composer
    let prompt = "Compare the alternatives and explain which option best fits our release schedule"
    let host = UIHostingController(
      rootView: StoreProvider(state.store) {
        FollowupComposerHarness(state: state, followup: prompt)
      })
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    XCTAssertEqual(input.placeholder.numberOfLines, 1)
    XCTAssertEqual(input.placeholder.lineBreakMode, .byTruncatingTail)
    XCTAssertTrue(conversation.draft.isEmpty)
    state.editor.acceptFollowup("A different thread's suggestion")
    XCTAssertTrue(conversation.draft.isEmpty)
    state.editor.acceptFollowup(prompt)
    XCTAssertEqual(conversation.draft, prompt)
    XCTAssertTrue(input.isFirstResponder)
    input.insertText(" ")
    input.insertText("please")
    input.insertText("\n")
    input.insertText("Second line")
    XCTAssertEqual(conversation.draft, prompt + " please\nSecond line")

    replaceInput("", in: input)
    input.insertText(" ")
    XCTAssertEqual(conversation.draft, prompt)
    replaceInput("", in: input)
    input.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
    _ = try XCTUnwrap(input.markedTextRange)
    state.editor.acceptFollowup(prompt)
    XCTAssertNotNil(input.markedTextRange)
    input.insertText(" ")
    XCTAssertFalse(conversation.draft.contains(prompt))
    XCTAssertTrue(conversation.pending.isEmpty)
  }

  func testCompletedTurnRequestsItsKeyOnceAndHidesTheFollowupAfterANewMessage() async throws {
    let run = "60000000-0000-4000-8000-0000000000a1"
    let input = ConversationHistoryFixture.id(1)
    let path = "/api/chat-threads/\(ConversationHistoryFixture.threadID)/followup"
    let fixture = ConversationHistoryFixture(
      rows: [
        try followupRow(1, type: "input.prompt", run: run),
        try followupRow(2, type: "output.message", run: run, content: "Here is the summary.")
      ],
      followup: { request in
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body, ["userEventId": input])
        return ChatHTTPResponse(
          body: """
            {"userEventId":"\(input)","followup":{"prompt":"Turn this into slides","kind":"generate","generationType":"presentation"},"status":"available"}
            """)
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let followup = conversation.recommendedFollowup
    func followupRequests() -> Int {
      fixture.requests.values.withLock { $0.filter { $0 == "POST " + path }.count }
    }

    await conversation.refresh()
    // The latest run is still running, so resolving the follow-up has nothing to request.
    XCTAssertNil(conversation.currentTranscript.followupKey)
    let running = try await conversation.graph.get(followup.value).value
    XCTAssertNil(running)
    XCTAssertEqual(followupRequests(), 0)

    fixture.append(try followupRow(3, type: "run.completed", run: run))
    await conversation.refresh()
    XCTAssertEqual(conversation.currentTranscript.followupKey, input)
    let source = try await conversation.graph.get(followup.value).value
    let shown = ConversationRecommendedFollowup.source(
      source, for: conversation.currentTranscript.followupKey)
    XCTAssertEqual(
      shown?.followups,
      [.init(prompt: "Turn this into slides", kind: .generate, generationType: .presentation)])
    // An old recommendation row still arrives in history; the same key keeps its original read.
    fixture.append(
      try followupRow(
        4, type: "output.followups", run: run,
        content: #"{"version":1,"followups":[{"prompt":"Older","kind":"talk"}]}"#))
    await conversation.refresh()
    XCTAssertEqual(conversation.history?.persistedEventIDs.count, 4)
    let refreshed = try await conversation.graph.get(followup.value).value
    XCTAssertEqual(refreshed, source)
    XCTAssertEqual(followupRequests(), 1)

    let host = UIHostingController(rootView: MentionComposerHarness(state: conversation.composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let prompt = try XCTUnwrap(shown?.followups.first?.prompt)
    conversation.composer.editor.selectOrAppendText(prompt)
    XCTAssertEqual(conversation.draft, prompt)
    await conversation.send()
    struct Sent: Decodable { let prompt: String }
    let messages = fixture.requests.sentMessages.withLock { $0 }
    XCTAssertEqual(messages.count, 1)
    let body = try XCTUnwrap(messages.first)
    XCTAssertEqual(try JSONDecoder().decode(Sent.self, from: body).prompt, prompt)
    XCTAssertNil(
      ConversationRecommendedFollowup.source(
        source, for: conversation.currentTranscript.followupKey))
  }

  func testUpgradeRequiredReachesTheWorkspaceAndStaysInTheOriginalRead() async throws {
    let thread = ConversationHistoryFixture.threadID
    let input = ConversationHistoryFixture.id(1)
    let fixture = ChatHTTPFixture { request in
      guard try followupRequestEventID(request, threadID: thread) == input else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(status: 426, body: #"{"error":{"message":"Upgrade required"}}"#)
    }
    let upgrades = FollowupUpgradeLog()
    let followup = ConversationRecommendedFollowup(
      sync: ChatSync(client: fixture.client), threadID: thread,
      graph: makeTestWorkspaceGraph(),
      didRequireUpgrade: { upgrades.statuses.append(($0 as? APIClientError)?.statusCode) })
    defer { followup.close() }

    followup.demand(input)
    let original = try followup.store.get(followup.value)
    guard case .failure(let error) = await original.result else {
      return XCTFail("The original read must keep its upgrade failure")
    }
    XCTAssertEqual((error as? APIClientError)?.statusCode, 426)
    XCTAssertEqual(upgrades.statuses, [426])
  }

  func testClosingCancelsTheInFlightRequestAndRetiresTheRead() async throws {
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let started = expectation(description: "The follow-up request reached HTTP")
    let cancelled = expectation(description: "Closing cancelled the follow-up request")
    let thread = ConversationHistoryFixture.threadID
    let input = ConversationHistoryFixture.id(1)
    let fixture = ChatHTTPFixture { request in
      guard try followupRequestEventID(request, threadID: thread) == input else {
        throw URLError(.unsupportedURL)
      }
      started.fulfill()
      await gate.wait()
      if Task.isCancelled { cancelled.fulfill() }
      return ChatHTTPResponse(
        body: #"{"userEventId":"\#(input)","followup":null,"status":"ineligible"}"#)
    }
    let followup = ConversationRecommendedFollowup(
      sync: ChatSync(client: fixture.client), threadID: thread,
      graph: makeTestWorkspaceGraph(),
      didRequireUpgrade: { _ in XCTFail("A cancelled read must not require an upgrade") })
    defer { followup.close() }

    followup.demand(input)
    let original = try followup.store.get(followup.value)
    await fulfillment(of: [started], timeout: 3)
    followup.close()
    await fulfillment(of: [cancelled], timeout: 3)
    guard case .failure = await original.result else {
      return XCTFail("Closing must cancel the original request Task")
    }
    // A closed owner neither accepts a new key nor exposes a read.
    followup.demand(ConversationHistoryFixture.id(2))
    XCTAssertThrowsError(try followup.store.get(followup.value))
  }

  private func followupRow(_ index: Int, type: String, run: String, content: String = "") throws
    -> String
  {
    let payload: [String: Any] =
      type == "input.prompt"
      ? ["userMessage": ["version": 1, "parts": [["type": "text", "text": "Summarize the plan"]]]]
      : ["content": content]
    return try JSONSerialization.string(withJSONObject: [
      "id": ConversationHistoryFixture.id(index),
      "chatThreadId": ConversationHistoryFixture.threadID, "runId": run, "seqId": index,
      "eventType": type, "createdAt": "2026-10-20T00:00:00Z", "payload": payload
    ])
  }

  private func replaceInput(_ text: String, in input: ComposerTextView) {
    input.selectedRange = NSRange(location: 0, length: input.text.utf16.count)
    if text.isEmpty { input.deleteBackward() } else { input.insertText(text) }
  }
}

@MainActor private final class FollowupUpgradeLog {
  var statuses: [Int?] = []
}

/// Hosts the feedback composer the way `ChatComposerView` does: the draft's presentation comes
/// from the session Store.
private struct FollowupComposerHarness: View {
  let state: ComposerDraftStore
  let followup: String
  @ResolvedValue private var presentation: ComposerDraftPresentation?

  init(state: ComposerDraftStore, followup: String) {
    self.state = state
    self.followup = followup
    _presentation = ResolvedValue(state.presentation)
  }

  var body: some View {
    ChatFeedbackComposer(
      state: state, presentation: presentation ?? state.currentPresentation,
      inputID: state.attachments.inputID, isFocused: .constant(false),
      acceptsImages: true, followup: followup)
  }
}
