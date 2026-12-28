import ChatDomain
import XCTest

final class TranscriptRulesTests: XCTestCase {
  private func event(
    _ n: Int, _ kind: ChatEventType, _ run: String? = nil, _ body: String? = nil,
    cancels: String? = nil
  ) -> ChatEvent {
    let input = kind == .inputPrompt || kind == .inputRejected
    let document = body.map { ChatUserMessage(parts: [.init(type: "text", text: $0)]) }
    return ChatEvent(
      id: "row-\(n)", runId: run, revokesEventId: cancels,
      createdAt: Date(timeIntervalSince1970: Double(n)),
      eventType: kind, failureReason: kind == .runFailed ? body : nil,
      payload: .init(content: input ? nil : body, userMessage: input ? document : nil),
      inputError: kind == .inputRejected ? "Access revoked" : nil)
  }

  func testHumanRequestsComeBeforeScheduledWorkEvenAfterOneIsWithdrawn() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputAutomation), event(2, .inputPrompt, nil, "first"),
      event(3, .inputPrompt, nil, "second"), event(4, .controlRevoke, cancels: "row-2")
    ])
    XCTAssertEqual(history.executionState, .queued)
    XCTAssertEqual(history.queuedEventIDs, ["row-3", "row-1"])
    XCTAssertEqual(history.messages.map(\.text), ["second"])
    XCTAssertTrue(try XCTUnwrap(history.messages.first).isQueued)
    XCTAssertTrue(ChatShareGroup.groups(in: history).isEmpty)
  }

  func testStopFromAnOldScreenDoesNotConsumeNewWork() throws {
    let latest = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "z", "one"), event(2, .inputPrompt, "a", "two"),
      event(3, .outputMessage, "z", "progress"), event(4, .inputPrompt, nil, "later")
    ])
    XCTAssertEqual(latest.activityRunID, "a")
    let remaining = latest.stopping(runs: ["z"], queued: ["row-2"])
    XCTAssertEqual(remaining.activeRunIDs, ["a"])
    XCTAssertEqual(remaining.queuedEventIDs, ["row-4"])
    XCTAssertTrue(remaining.canStop)
    let queue = remaining.interrupting(["a"])
    XCTAssertEqual(queue.executionState, .queued)
    XCTAssertFalse(queue.stopping(runs: [], queued: ["row-4"]).canStop)
  }

  func testInterruptAcknowledgementDoesNotShowTwoPauseNotices() throws {
    let rows = [event(1, .inputPrompt, "r", "write"), event(2, .controlInterrupt, "r")]
    let stopping = try ChatEventProjection.history(rows: rows)
    XCTAssertEqual(stopping.executionState, .stopping)
    XCTAssertFalse(stopping.canStop)
    let settled = try ChatEventProjection.history(rows: rows + [event(3, .runCancelled, "r")])
    XCTAssertEqual(settled.executionState, .cancelled)
    XCTAssertEqual(settled.messages.map(\.role), [.user, .system])
    XCTAssertNil(settled.completion)
  }

  func testADeclinedPromptRemainsReadableButCannotBeSharedAsASuccess() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, nil, "private"),
      event(2, .inputRejected, nil, "private", cancels: "row-1")
    ])
    XCTAssertEqual(history.messages.map(\.text), ["private"])
    XCTAssertTrue(try XCTUnwrap(history.messages.first).isError)
    XCTAssertFalse(history.canStop)
    XCTAssertTrue(ChatShareGroup.groups(in: history).isEmpty)
  }

  func testAQuickShareStartsAfterTheCancelledRequest() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "draft", "do not share"), event(2, .controlInterrupt, "draft"),
      event(3, .runCancelled, "draft"), event(4, .inputPrompt, "summary", "public"),
      event(5, .outputMessage, "summary", "released"), event(6, .runCompleted, "summary")
    ])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("row-5", in: history), ["row-4", "row-5"])
    XCTAssertEqual(history.latestCompletedUserEventID, "row-4")
  }

  func testCrossedRepliesShareOnlyTheQuestionThatStartedTheirRun() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "east", "Beijing"), event(2, .inputPrompt, "west", "Paris"),
      event(3, .outputMessage, "west", "CET"), event(4, .runCompleted, "west"),
      event(5, .outputMessage, "east", "CST"), event(6, .runCompleted, "east")
    ])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("row-5", in: history), ["row-1", "row-5"])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("row-3", in: history), ["row-2", "row-3"])
    XCTAssertEqual(history.readBoundary?.eventID, "row-6")
  }

  func testCompletionPlacesTheAnswerAfterTheFollowUpAndTimesItFromSubmission() throws {
    let rows = [
      event(1, .inputPrompt, "run", "Plan a trip"), event(4, .inputPrompt, nil, "By train"),
      event(96, .outputMessage, "run", "Take the express"),
      event(97, .inputPrompt, "run", "By train", cancels: "row-4")
    ]
    let active = try ChatEventProjection.history(rows: rows)
    XCTAssertEqual(active.messages.map(\.id), ["row-1", "row-96", "row-97"])

    let finished = try ChatEventProjection.history(rows: rows + [event(98, .runCompleted, "run")])
    XCTAssertEqual(finished.messages.map(\.id), ["row-1", "row-97", "row-96"])
    let work = try XCTUnwrap(finished.workSections.last)
    XCTAssertEqual(work.anchorMessageID, "row-96")
    XCTAssertEqual(work.startTime, Date(timeIntervalSince1970: 4))
    XCTAssertEqual(finished.messages.first { $0.id == "row-97" }?.createdAt, work.startTime)
    XCTAssertEqual(work.endTime, Date(timeIntervalSince1970: 98))
    XCTAssertEqual(finished.completion?.createdAt, work.endTime)
    XCTAssertEqual(
      ChatShareGroup.answerEventIDs("row-96", in: finished), ["row-1", "row-97", "row-96"])
  }

  func testOnlyTheFinalReplyMovesAndStopsAtANewerPrompt() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "run", "Which train?"), event(2, .inputPrompt, nil, "Nonstop"),
      event(3, .outputMessage, "run", "Checking"), event(4, .outputMessage, "run", "Express"),
      event(5, .inputPrompt, "run", "Nonstop", cancels: "row-2"),
      event(6, .inputPrompt, "run", "Which platform?"), event(7, .runCompleted, "run")
    ])
    XCTAssertEqual(history.messages.map(\.id), ["row-1", "row-3", "row-5", "row-4", "row-6"])
    XCTAssertEqual(history.workSections.map(\.anchorMessageID), ["row-3", "row-4"])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("row-4", in: history), ["row-5", "row-4"])
  }

  func testAnUnsuccessfulRunKeepsThePartialAnswerBeforeTheFollowUp() throws {
    for outcome in [ChatEventType.runCancelled, .runFailed] {
      let history = try ChatEventProjection.history(rows: [
        event(1, .inputPrompt, "run", "Which train?"), event(2, .inputPrompt, nil, "Nonstop"),
        event(3, .outputMessage, "run", "Checking"),
        event(4, .inputPrompt, "run", "Nonstop", cancels: "row-2"), event(5, outcome, "run")
      ])
      XCTAssertEqual(history.messages.map(\.id), ["row-1", "row-3", "row-4", "row-5"])
    }
  }

  func testOnlyTheFinalAnswerIsEligibleWhenTheWorkIsCollapsed() throws {
    let history = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "job", "find it"), event(2, .outputMessage, "job", "looking"),
      event(3, .outputMessage, "job", "found"), event(4, .runCompleted, "job")
    ])
    XCTAssertEqual(history.workSections.flatMap(\.hiddenMessageIDs), ["row-2"])
    XCTAssertEqual(ChatShareGroup.groups(in: history).flatMap(\.eventIDs), ["row-1", "row-3"])
    XCTAssertTrue(ChatShareGroup.answerEventIDs("row-2", in: history).isEmpty)
    XCTAssertEqual(history.completion?.createdAt, Date(timeIntervalSince1970: 4))
  }

  func testAnAccountingOnlyEventCannotReopenAFinishedTask() throws {
    let transcript = try ChatEventProjection.history(rows: [
      event(1, .inputPrompt, "r", "ready?"), event(2, .outputMessage, "r", "yes"),
      event(3, .runCompleted, "r"), event(4, .usageRecorded, "meter")
    ])
    XCTAssertEqual(transcript.executionState, .completed)
    XCTAssertEqual(transcript.latestRunID, "r")
    XCTAssertEqual(transcript.latestCompletedUserEventID, "row-1")
    XCTAssertEqual(transcript.readBoundary?.watermark, Date(timeIntervalSince1970: 3))
  }

  func testAQueuedCorrectionRetiresTheLastFailureAction() throws {
    let rows = [
      event(1, .inputPrompt, "old", "try"), event(2, .runFailed, "old", "execution_timeout")
    ]
    let failed = try ChatEventProjection.history(rows: rows)
    XCTAssertEqual(failed.latestFailureID, "row-2")
    let corrected = try ChatEventProjection.history(
      rows: rows + [event(3, .inputPrompt, nil, "smaller")])
    XCTAssertNil(corrected.latestFailureID)
    XCTAssertEqual(corrected.queuedEventIDs, ["row-3"])
  }

  func testMalformedOutputIsDifferentFromAnEmptyTranscript() throws {
    XCTAssertThrowsError(try ChatEventProjection.history(rows: [event(1, .outputMessage, "r")]))
    let empty = try ChatEventProjection.history(rows: [])
    XCTAssertEqual(empty.executionState, .idle)
    XCTAssertTrue(empty.messages.isEmpty)
  }

  func testQuotesUseVisibleUTF16PositionsAndRejectHalfAnEmoji() throws {
    let answer = try XCTUnwrap(
      ChatEventProjection.history(rows: [
        event(1, .outputMessage, "r", "**A🎾好**")
      ]).messages.first)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: answer, range: NSRange(location: 1, length: 3), visibleText: "A🎾好"))
    XCTAssertEqual(selection.quote, "🎾好")
    XCTAssertEqual(selection.part["eventId"]?.string, "row-1")
    XCTAssertEqual(selection.part["range"], .object(["start": .number(1), "end": .number(4)]))
    XCTAssertNil(
      ChatFeedbackSelection(
        message: answer, range: NSRange(location: 1, length: 1), visibleText: "A🎾好"))
  }
}
