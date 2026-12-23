import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class ConversationProjectionTests: XCTestCase {
  private static let runID = "60000000-0000-4000-8000-000000000003"

  func testDurableConfirmationReplacesPendingInputOnceWithoutLosingReadingPositionOrDraft()
    async throws
  {
    let fixture = ConversationHistoryFixture(count: 40)
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    await conversation.loadEarlierMessages()
    let anchor = try XCTUnwrap(conversation.visibleMessages.first?.id)
    let position = ConversationReadingPosition(messageID: anchor, offset: -24)
    conversation.rememberReadingPosition(position)
    conversation.draft = "An uncertain local input"
    await conversation.send()
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertTrue(pending.needsRetry)
    conversation.draft = "Keep this next draft"
    fixture.append(try row(41, type: "input.prompt", text: pending.text, eventID: pending.id))

    await conversation.refresh()

    XCTAssertNil(conversation.historySyncError)
    XCTAssertTrue(conversation.pending.isEmpty)
    XCTAssertEqual(conversation.messages.filter { $0.id == pending.id }.map(\.text), [pending.text])
    XCTAssertEqual(conversation.visibleMessages.last?.id, pending.id)
    XCTAssertEqual(conversation.readingPosition, position)
    XCTAssertEqual(conversation.draft, "Keep this next draft")
    XCTAssertEqual(fixture.requests.sentMessages.withLock { $0.count }, 1)
  }

  func testDurableOutputReplacesObservedLiveTextWithTheSameIdentity() async throws {
    let fixture = ConversationHistoryFixture(rows: [try row(1, type: "input.prompt", text: "Start")]
    )
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let realtime = ProjectionRealtimeFixture()
    conversation.runOutput = realtime.subscribe
    conversation.setDetailVisible(true, owner: UUID())
    await conversation.refresh()
    let receive = try XCTUnwrap(realtime.receive)
    let eventID = ConversationHistoryFixture.id(2)
    receive(
      .init(
        threadID: ConversationHistoryFixture.threadID, runID: Self.runID,
        eventID: eventID, chunkIndex: 0, delta: "Live answer"))
    try await waitForBusinessResult(watching: conversation) {
      conversation.streamedOutputs.first?.text == "Live answer"
    }
    conversation.draft = "An unsent draft"
    fixture.append(try row(2, text: "Durable answer", eventID: eventID))

    await conversation.refresh()

    XCTAssertTrue(conversation.streamedOutputs.isEmpty)
    XCTAssertEqual(
      conversation.visibleMessages.filter { $0.id == eventID }.map(\.text), ["Durable answer"])
    receive(
      .init(
        threadID: ConversationHistoryFixture.threadID, runID: Self.runID,
        eventID: eventID, chunkIndex: 1, delta: " late chunk"))
    XCTAssertTrue(conversation.streamedOutputs.isEmpty)
    XCTAssertEqual(conversation.draft, "An unsent draft")
    XCTAssertEqual(
      conversation.messages.filter { $0.id == eventID }.map(\.text), ["Durable answer"])
  }

  func testStreamReconcilesMessageOnlyAndEventOnlyConfirmationsAcrossHistoryReplacement() {
    let projection = ConversationProjection(store: makeTestWorkspaceGraph())
    defer { projection.close() }
    let id = "acb918db-e71b-42e5-8d47-fc692d945073"
    let now = Date()
    let output = ConversationStore.StreamedOutput(
      eventID: id, runID: Self.runID, text: "Live", createdAt: now)
    let message = ChatMessage(
      id: id.uppercased(), role: .assistant, text: "Durable", createdAt: now,
      isQueued: false, isError: false)
    projection.publishStream([output])
    XCTAssertEqual(projection.streamed, [output])
    for history in [
      ChatHistory(
        messages: [message], executionState: .running, activeRunIDs: [Self.runID],
        queuedEventIDs: []),
      ChatHistory(
        messages: [], executionState: .running, activeRunIDs: [Self.runID], queuedEventIDs: [],
        persistedEventIDs: [id])
    ] {
      projection.confirmHistory(history)
      XCTAssertTrue(projection.isPersisted(id))
      XCTAssertTrue(projection.streamed.isEmpty)
      projection.confirmHistory(nil)
      XCTAssertFalse(projection.isPersisted(id))
      XCTAssertEqual(projection.streamed, [output])
    }
  }

  func testQueuedOnlyConversationCanBeStoppedAndRevokesQueuedInput() async throws {
    let fixture = ConversationHistoryFixture(
      rows: [try row(1, type: "input.prompt", text: "Queued question", runID: nil)],
      send: { request in
        try requireChatEventTarget(request, threadID: ConversationHistoryFixture.threadID)
        return ChatHTTPResponse(
          status: 201, body: #"{"threadId":"\#(ConversationHistoryFixture.threadID)"}"#)
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()

    XCTAssertEqual(conversation.history?.executionState, .queued)
    XCTAssertEqual(conversation.history?.canStop, true)
    await conversation.stop()

    let payloads = fixture.requests.sentMessages.withLock { $0 }
    XCTAssertEqual(payloads.count, 1)
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: try XCTUnwrap(payloads.first)) as? [String: Any])
    XCTAssertEqual(body["threadId"] as? String, ConversationHistoryFixture.threadID)
    XCTAssertNil(body["interruptsRunId"])
    XCTAssertEqual(body["revokesEventId"] as? String, ConversationHistoryFixture.id(1))
    XCTAssertEqual(conversation.currentTranscript.history?.canStop, false)
  }

  func testRejectedRecallStillStopsOtherWorkAndRetriesOnlyTheRejectedInput() async throws {
    let rejected = ConversationHistoryFixture.id(3)
    let shouldReject = Mutex(true)
    let fixture = ConversationHistoryFixture(
      rows: [
        try row(1, type: "input.prompt", text: "Running"),
        try row(2, type: "input.prompt", text: "First", runID: nil),
        try row(3, type: "input.prompt", text: "Second", runID: nil),
        try row(4, type: "input.prompt", text: "Third", runID: nil)
      ],
      send: { request in
        try requireChatEventTarget(request, threadID: ConversationHistoryFixture.threadID)
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        if body["revokesEventId"] == rejected, shouldReject.withLock({ $0 }) {
          return ChatHTTPResponse(status: 400, errorCode: "BAD_REQUEST", message: "Recall rejected")
        }
        return try ChatHTTPResponse(
          status: 201, json: ["threadId": ConversationHistoryFixture.threadID])
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    await conversation.stop()

    let writes = try stopWrites(fixture)
    XCTAssertEqual(
      writes.compactMap { $0["revokesEventId"] }, [2, 3, 4].map(ConversationHistoryFixture.id))
    XCTAssertEqual(writes.last?["interruptsRunId"], Self.runID)
    XCTAssertEqual(conversation.currentTranscript.history?.queuedEventIDs, [rejected])
    XCTAssertTrue(conversation.currentTranscript.canRetryStop)
    XCTAssertNotNil(conversation.stopIssue)

    // A later prompt is outside the user's original Stop, even while confirmations are delayed.
    fixture.append(try row(5, type: "input.prompt", text: "New work", runID: nil))
    await conversation.refresh()
    shouldReject.withLock { $0 = false }
    await conversation.stop(retrying: true)

    let retry = try XCTUnwrap(writes.first { $0["revokesEventId"] == rejected })
    XCTAssertNotNil(retry["clientEventId"])
    XCTAssertEqual(try stopWrites(fixture), writes + [retry])
    XCTAssertEqual(
      conversation.currentTranscript.history?.queuedEventIDs, [ConversationHistoryFixture.id(5)])
    XCTAssertNil(conversation.stopIssue)
  }

  func testRejectedInterruptRestoresStopWithoutReplayingAnUnconfirmedRecall() async throws {
    let rejectInterrupt = Mutex(true)
    let attempts = Mutex<[[String: String]]>([])
    let fixture = ConversationHistoryFixture(
      rows: [
        try row(1, type: "input.prompt", text: "Running"),
        try row(2, type: "input.prompt", text: "Queued", runID: nil)
      ],
      send: { request in
        try requireChatEventTarget(request, threadID: ConversationHistoryFixture.threadID)
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        // The shared response hook cannot observe a request that times out.
        attempts.withLock { $0.append(body) }
        if body["revokesEventId"] != nil {
          throw URLError(.timedOut)
        }
        if rejectInterrupt.withLock({ $0 }) {
          return ChatHTTPResponse(status: 400, errorCode: "BAD_REQUEST", message: "Stop rejected")
        }
        return try ChatHTTPResponse(
          status: 201, json: ["threadId": ConversationHistoryFixture.threadID])
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    await conversation.stop()

    let writes = attempts.withLock { $0 }
    XCTAssertEqual(writes.count, 2)
    XCTAssertEqual(writes.first?["revokesEventId"], ConversationHistoryFixture.id(2))
    let interrupt = try XCTUnwrap(writes.last)
    XCTAssertEqual(interrupt["interruptsRunId"], Self.runID)
    XCTAssertEqual(conversation.currentTranscript.history?.activeRunIDs, [Self.runID])
    XCTAssertTrue(conversation.currentTranscript.canRetryStop)

    rejectInterrupt.withLock { $0 = false }
    await conversation.stop(retrying: true)
    XCTAssertEqual(attempts.withLock { $0 }, writes + [interrupt])
    XCTAssertEqual(conversation.currentTranscript.history?.canStop, false)
    XCTAssertFalse(conversation.currentTranscript.canRetryStop)
    XCTAssertNotNil(conversation.stopIssue)

    let recallID = try XCTUnwrap(writes.first?["clientEventId"])
    fixture.append(
      try row(
        3, type: "control.revoke", eventID: recallID, runID: nil,
        revokesEventID: ConversationHistoryFixture.id(2)))
    await conversation.refresh()
    XCTAssertNil(conversation.stopIssue)
    XCTAssertEqual(attempts.withLock { $0 }, writes + [interrupt])
  }

  func testExpiredSessionDefersUnsentWorkUntilManualRetry() async throws {
    let expired = Mutex(true)
    let fixture = ConversationHistoryFixture(
      rows: [
        try row(1, type: "input.prompt", text: "Running"),
        try row(2, type: "input.prompt", text: "Queued", runID: nil)
      ],
      send: { request in
        try requireChatEventTarget(request, threadID: ConversationHistoryFixture.threadID)
        if expired.withLock({ $0 }) {
          return ChatHTTPResponse(status: 401, errorCode: "UNAUTHORIZED", message: "Sign in again")
        }
        return try ChatHTTPResponse(
          status: 201, json: ["threadId": ConversationHistoryFixture.threadID])
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    await conversation.stop()
    let first = try stopWrites(fixture)
    XCTAssertEqual(first.count, 1)
    XCTAssertEqual(first.first?["revokesEventId"], ConversationHistoryFixture.id(2))
    XCTAssertTrue(conversation.currentTranscript.canRetryStop)

    expired.withLock { $0 = false }
    await conversation.stop(retrying: true)
    let writes = try stopWrites(fixture)
    XCTAssertEqual(Array(writes.dropLast()), first + first)
    XCTAssertEqual(writes.last?["interruptsRunId"], Self.runID)
    XCTAssertNil(conversation.stopIssue)
  }

  private func stopWrites(_ fixture: ConversationHistoryFixture) throws -> [[String: String]] {
    try fixture.requests.sentMessages.withLock { requests in
      try requests.map { try JSONDecoder().decode([String: String].self, from: $0) }
    }
  }

  private func row(
    _ index: Int, type: String = "output.message", text: String = "",
    eventID: String? = nil, runID: String? = ConversationProjectionTests.runID,
    revokesEventID: String? = nil
  ) throws -> String {
    let payload: [String: Any] =
      type == "input.prompt"
      ? ["userMessage": ["version": 1, "parts": [["type": "text", "text": text]]]]
      : ["content": text]
    var row: [String: Any] = [
      "id": eventID ?? ConversationHistoryFixture.id(index),
      "chatThreadId": ConversationHistoryFixture.threadID, "seqId": index,
      "eventType": type, "createdAt": "2026-10-20T00:00:00Z",
      "payload": payload
    ]
    if let runID { row["runId"] = runID }
    if let revokesEventID { row["revokesEventId"] = revokesEventID }
    return try JSONSerialization.string(withJSONObject: row)
  }
}

@MainActor
private final class ProjectionRealtimeFixture {
  var receive: (@MainActor @Sendable (RealtimeService.RunOutputDelta) -> Void)?

  func subscribe(
    _ runID: String,
    receive: @escaping @MainActor @Sendable (RealtimeService.RunOutputDelta) -> Void
  ) -> (@MainActor () -> Void)? {
    self.receive = receive
    return { [weak self] in self?.receive = nil }
  }
}
