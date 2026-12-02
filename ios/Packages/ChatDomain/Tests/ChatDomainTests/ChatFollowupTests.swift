import ChatDomain
import Foundation
import XCTest

final class ChatFollowupTests: XCTestCase {
  func testFollowupKeyIsTheLatestInputOnceItsRunCompleted() throws {
    // Old recommendation rows still arrive in history; they decode but recommend nothing.
    let legacy = event(
      4, .outputFollowups,
      content: "{\"version\":1,\"followups\":[{\"prompt\":\"Continue\",\"kind\":\"talk\"}]}")
    let history = try project(completed + [legacy, event(5, .usageRecorded)])
    XCTAssertEqual(history.latestCompletedUserEventID, "1")
    XCTAssertEqual(history.messages, try project(completed).messages)
    // A queued automation has not started a turn, so it does not replace the key.
    XCTAssertEqual(
      try project(completed + [event(6, .inputAutomation, run: nil)]).latestCompletedUserEventID,
      "1")

    let newer = [
      event(7, .inputPrompt, run: "next"), event(8, .outputMessage, content: "New", run: "next")
    ]
    XCTAssertNil(try project(completed + newer).latestCompletedUserEventID)
    XCTAssertEqual(
      try project(completed + newer + [event(9, .runCompleted, run: "next")])
        .latestCompletedUserEventID, "7")
  }

  func testRejectedLatestInputHasNoFollowupKey() throws {
    let sent = event(5, .inputPrompt, run: nil)
    XCTAssertNil(try project(completed + [sent]).latestCompletedUserEventID)
    let rejected = ChatEvent(
      id: "6", revokesEventId: "5", createdAt: Date(timeIntervalSince1970: 6),
      eventType: .inputRejected,
      payload: .init(userMessage: .init(version: 1, parts: [.init(type: "text", text: "Again")])),
      inputError: "Rejected")
    XCTAssertNil(try project(completed + [sent, rejected]).latestCompletedUserEventID)
  }

  func testCompletionUsesTheLatestTurnAndRetiresWhenNewWorkOrAnErrorTakesOver() throws {
    let newer = [
      event(5, .inputPrompt, run: "next"), event(6, .outputMessage, content: "Answer", run: "next"),
      event(7, .runCompleted, run: "next")
    ]
    let rows = completed + newer + [event(8, .runFailed), event(9, .usageRecorded, run: "next")]
    let history = try project(rows)
    XCTAssertEqual(history.completion?.phraseSeed, "7".utf16.last)
    XCTAssertEqual(history.completion?.createdAt, Date(timeIntervalSince1970: 7))
    XCTAssertNil(history.withCancellationRecoveryPending(true).completion)
    XCTAssertNil(try project(rows + [event(10, .inputPrompt, run: "new")]).completion)
    let error = ChatEvent(
      id: "11", runId: "next", createdAt: .now, eventType: .outputError, outputError: "Failed")
    XCTAssertNil(try project(rows + [error]).completion)
  }

  private var completed: [ChatEvent] {
    [event(1, .inputPrompt), event(2, .outputMessage, content: "Answer"), event(3, .runCompleted)]
  }

  private func project(_ rows: [ChatEvent]) throws -> ChatHistory {
    try ChatEventProjection.history(rows: rows, recovering: false)
  }

  private func event(_ id: Int, _ type: ChatEventType, content: String? = nil, run: String? = "run")
    -> ChatEvent
  {
    ChatEvent(
      id: String(id), runId: run, createdAt: Date(timeIntervalSince1970: Double(id)),
      eventType: type,
      payload: .init(
        content: content,
        userMessage: type == .inputPrompt
          ? .init(version: 1, parts: [.init(type: "text", text: "Question")]) : nil))
  }
}
