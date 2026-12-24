import ChatDomain
import Foundation
import XCTest

final class TurnContractTests: XCTestCase {
  private func row(
    _ id: String, _ type: ChatEventType, run: String? = "run", at time: TimeInterval = 1,
    replacing: String? = nil, reason: String? = nil
  ) -> ChatEvent {
    let prompt = ChatUserMessage(parts: [.init(type: "text", text: id)])
    return ChatEvent(
      id: id, runId: run, revokesEventId: replacing,
      createdAt: Date(timeIntervalSince1970: time), eventType: type, failureReason: reason,
      payload: .init(
        content: type == .outputMessage ? id : nil,
        userMessage: type == .inputPrompt || type == .inputRejected ? prompt : nil),
      inputError: type == .inputRejected ? "Invalid input" : nil,
      outputError: type == .outputError ? "Tool failed" : nil)
  }

  func testReadBoundaryUsesTerminalOrderAndTheMaximumTimeInThatPrefix() throws {
    let prompt = row("ask", .inputPrompt)
    XCTAssertNil(try ChatEventProjection.history(rows: [prompt]).readBoundary)
    let history = try ChatEventProjection.history(rows: [
      prompt, row("done", .runCompleted, at: 5),
      row("cancelled", .runCancelled, run: "second", at: 4),
      row("next", .inputPrompt, run: "third", at: 6)
    ])
    XCTAssertEqual(history.readBoundary?.eventID, "cancelled")
    XCTAssertEqual(history.readBoundary?.watermark, Date(timeIntervalSince1970: 5))
  }

  func testQueueOrdersHumanPromptsBeforeAutomationAndHonorsRecallAndClaim() throws {
    let queue = [
      row("plan", .inputAutomation, run: nil, at: 0),
      row("later", .inputPrompt, run: nil, at: 2),
      row("b", .inputPrompt, run: nil), row("a", .inputPrompt, run: nil)
    ]
    let pending = try ChatEventProjection.history(rows: queue)
    XCTAssertEqual(pending.executionState, .queued)
    XCTAssertEqual(pending.queuedEventIDs, ["a", "b", "later", "plan"])
    XCTAssertTrue(pending.canStop)
    XCTAssertTrue(pending.messages.allSatisfy(\.isQueued))
    XCTAssertEqual(pending.messages.map(\.text), ["later", "b", "a"])
    let running = try ChatEventProjection.history(
      rows: queue + [
        row("recall", .controlRevoke, run: nil, replacing: "plan"),
        row("accepted", .inputPrompt, at: 3, replacing: "a"), row("progress", .outputMessage, at: 4)
      ])
    XCTAssertEqual(running.queuedEventIDs, ["b", "later"])
    XCTAssertEqual(running.activeRunIDs, ["run"])
    XCTAssertEqual(
      running.workSections.first?.startTime, Date(timeIntervalSince1970: 1))
    let interrupted = running.interrupting(["run"])
    XCTAssertEqual(interrupted.executionState, .queued)
    XCTAssertEqual(interrupted.queuedEventIDs, ["b", "later"])
    XCTAssertNil(interrupted.activityRunID)
    let stopped = running.stopping(runs: ["run"], queued: Set(running.queuedEventIDs))
    XCTAssertEqual(stopped.executionState, .idle)
    XCTAssertFalse(stopped.canStop)
    XCTAssertEqual(running.executionState, .running)
  }

  func testSharingAndUsageFollowTheAnswerWhileFollowupsBelongToTheLastCompletedPrompt() throws {
    let rows = [
      row("ask", .inputPrompt), row("details", .inputPrompt, at: 2),
      row("work", .outputMessage, at: 3), row("answer", .outputMessage, at: 4),
      row("done", .runCompleted, at: 5)
    ]
    let history = try ChatEventProjection.history(rows: rows + [row("usage", .usageRecorded)])
    XCTAssertEqual(history.executionState, .completed)
    XCTAssertEqual(history.latestCompletedUserEventID, "details")
    XCTAssertEqual(history.completion?.createdAt, Date(timeIntervalSince1970: 5))
    XCTAssertEqual(history.runUsageAnchors, ["run": "answer"])
    XCTAssertEqual(history.workSections.first?.hiddenMessageIDs, ["work"])
    XCTAssertEqual(
      ChatShareGroup.groups(in: history).map(\.eventIDs), [["ask", "details"], ["answer"]])
    XCTAssertEqual(
      ChatShareGroup.answerEventIDs("answer", in: history), ["ask", "details", "answer"])
    XCTAssertTrue(ChatShareGroup.answerEventIDs("work", in: history).isEmpty)
    let next = rows + [row("next", .inputPrompt, run: "second", at: 6)]
    let live = try ChatEventProjection.history(rows: next)
    XCTAssertNil(live.latestCompletedUserEventID)
    XCTAssertNil(live.completion)
    let finished = try ChatEventProjection.history(
      rows: next + [
        row("reply", .outputMessage, run: "second", at: 7),
        row("end", .runCompleted, run: "second", at: 8)
      ])
    XCTAssertEqual(finished.latestCompletedUserEventID, "next")
    XCTAssertEqual(finished.runUsageAnchors, ["run": "answer", "second": "reply"])
  }

  func testQuickShareExcludesTheStoppedPromptEvenWhenThePickerGroupsItWithTheNextOne() throws {
    let stopped = ChatEvent(
      id: "private", runId: "first", createdAt: Date(timeIntervalSince1970: 1),
      eventType: .inputPrompt,
      payload: .init(
        userMessage: .init(parts: [
          .init(type: "text", text: "Review the attachment"),
          .init(
            type: "file", fileId: "file", contentType: "text/plain", filenameSnapshot: "draft.txt")
        ])))
    let history = try ChatEventProjection.history(rows: [
      stopped, row("stop", .controlInterrupt, run: "first", at: 2),
      row("cancelled", .runCancelled, run: "first", at: 3),
      row("ask", .inputPrompt, at: 4), row("details", .inputPrompt, at: 5),
      row("answer", .outputMessage, at: 6), row("done", .runCompleted, at: 7)
    ])
    XCTAssertEqual(
      ChatShareGroup.answerEventIDs("answer", in: history), ["ask", "details", "answer"])
    XCTAssertEqual(
      ChatShareGroup.groups(in: history).map(\.eventIDs),
      [["private", "ask", "details"], ["answer"]])
  }

  func testQuickShareFollowsTheOriginalTurnAcrossInterleavedRepliesAndHandoffs() throws {
    let history = try ChatEventProjection.history(rows: [
      row("first", .inputPrompt), row("second", .inputPrompt, run: "other", at: 2),
      row("reply", .outputMessage, at: 3), row("done", .runCompleted, at: 4),
      row("other reply", .outputMessage, run: "other", at: 5),
      row("finished", .runCompleted, run: "other", at: 6),
      row("handoff", .outputMessage, run: "third", at: 7)
    ])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("reply", in: history), ["first", "reply"])
    XCTAssertEqual(ChatShareGroup.answerEventIDs("handoff", in: history), ["second", "handoff"])
  }

  func testQuickShareIncludesOnlyFollowUpsSubmittedBeforeTheFinalReply() throws {
    let history = try ChatEventProjection.history(rows: [
      row("ask", .inputPrompt), row("pending", .inputPrompt, run: nil, at: 2),
      row("answer", .outputMessage, at: 3),
      row("delivered", .inputPrompt, at: 4, replacing: "pending"),
      row("later", .inputPrompt, at: 5), row("done", .runCompleted, at: 6)
    ])
    XCTAssertEqual(
      ChatShareGroup.answerEventIDs("answer", in: history), ["ask", "delivered", "answer"])
  }

  func testFailureRecoveryFollowsTheCurrentTurnEvenIfOlderRowsArriveLast() throws {
    let partial = [row("ask", .inputPrompt), row("saved", .outputMessage, at: 2)]
    let timeout = row("timeout", .runFailed, at: 3, reason: "execution_timeout")
    let failure = try ChatEventProjection.history(rows: partial + [timeout])
    XCTAssertEqual(failure.latestFailureID, "timeout")
    let detail = try XCTUnwrap(failure.messages.last?.failure)
    XCTAssertEqual(detail.recovery(personalFramework: nil).kind, .timeout)
    let next = row("more", .inputPrompt, run: "next", at: 4)
    for (tail, anchor) in [([timeout, next], "saved"), ([next, timeout], "timeout")] {
      let continued = try ChatEventProjection.history(rows: partial + tail)
      XCTAssertNil(continued.latestFailureID)
      XCTAssertTrue(continued.messages.contains { $0.id == "timeout" })
      XCTAssertEqual(continued.runUsageAnchors["run"], anchor)
    }
    let current = row("refused", .runFailed, run: "next", at: 5, reason: "safety_policy_refusal")
    let late = try ChatEventProjection.history(
      rows: partial + [next, current, row("late", .outputMessage)])
    XCTAssertEqual(late.latestFailureID, "refused")
    XCTAssertEqual(
      late.messages.first { $0.id == "refused" }?.failure?.recovery(personalFramework: nil).kind,
      .safety)
  }

  func testRejectedInputKeepsTheAuthorsTextSeparateFromErrorsAndRetiresFollowups() throws {
    let history = try ChatEventProjection.history(rows: [
      row("question", .inputPrompt), row("problem", .outputError), row("done", .runCompleted),
      row("attempt", .inputPrompt, run: nil),
      row("question two", .inputRejected, run: nil, replacing: "attempt")
    ])
    let rejected = try XCTUnwrap(history.messages.last)
    XCTAssertTrue(rejected.isError)
    XCTAssertEqual(rejected.text, "question two")
    XCTAssertEqual(rejected.inputError, "Invalid input")
    XCTAssertEqual(
      history.messages.first { $0.id == "problem" }?.failure?.outputError, "Tool failed")
    XCTAssertNil(history.latestCompletedUserEventID)
    XCTAssertTrue(history.queuedEventIDs.isEmpty)
  }

  func testInterruptAndCancellationReportOneTerminalOutcome() throws {
    let stopping = [
      row("ask", .inputPrompt), row("work", .outputMessage), row("stop", .controlInterrupt)
    ]
    let pending = try ChatEventProjection.history(rows: stopping)
    XCTAssertEqual(pending.executionState, .stopping)
    XCTAssertFalse(pending.canStop)
    let cancelled = try ChatEventProjection.history(rows: stopping + [row("cancel", .runCancelled)])
    XCTAssertEqual(cancelled.executionState, .cancelled)
    XCTAssertEqual(cancelled.messages.last?.isCancelled, true)
    XCTAssertEqual(cancelled.terminatedRunIDs, ["run"])
    XCTAssertEqual(cancelled.messages.map(\.id), pending.messages.map(\.id))
    XCTAssertTrue(cancelled.activeRunIDs.isEmpty)
  }

  func testRecoveryDecisionsAreExplicitAndUnknownReasonsDoNotAuthorizeRetry() {
    func check(_ kind: ChatFailure.Kind, retry: Bool, reasons: [String]) {
      for reason in reasons {
        let recovery = ChatFailure(id: "failure", runFailureReason: reason).recovery(
          personalFramework: .codex)
        XCTAssertEqual(recovery.kind, kind, reason)
        XCTAssertEqual(recovery.canRetry, retry, reason)
      }
    }
    check(.newChat, retry: false, reasons: ["session_history_limit", "context_window_exceeded"])
    check(
      .retryable, retry: true,
      reasons: [
        "guest_root_filesystem_full", "guest_home_filesystem_full", "guest_memory_oom_killed",
        "sandbox_dns_readiness_failed",
        "provider_rate_limited", "provider_stream_timeout", "provider_queue_timeout",
        "provider_request_timeout", "provider_bad_request", "provider_server_error",
        "response_connection_lost", "codex_access_program_unavailable"
      ])
    check(.timeout, retry: true, reasons: ["execution_timeout"])
    check(.billing, retry: false, reasons: ["insufficient_credits"])
    check(
      .settings, retry: false,
      reasons: [
        "provider_insufficient_credits", "invalid_api_key", "invalid_credentials",
        "reconnect_required"
      ])
    check(.terms, retry: false, reasons: ["terms_acceptance_required"])
    check(.inputTooLarge, retry: false, reasons: ["input_too_large", "provider_image_too_large"])
    check(.outputLimit, retry: true, reasons: ["output_token_limit"])
    check(.capacity, retry: true, reasons: ["provider_overloaded"])
    check(.safety, retry: true, reasons: ["safety_policy_refusal"])
    check(
      .unknown, retry: false,
      reasons: [
        "account_verification_required", "google_account_verification_required",
        "firewall_auth_failed"
      ])
    check(.unavailable, retry: true, reasons: ["provider_model_restricted", "unsupported_model"])
    check(.usage, retry: true, reasons: ["usage_limit"])
    for framework: ChatFailure.Framework? in [nil, .codex, .claude] {
      for reason in [nil, "future_reason"] {
        let recovery = ChatFailure(id: "failure", runFailureReason: reason).recovery(
          personalFramework: framework)
        XCTAssertEqual(recovery.kind, .unknown)
        XCTAssertFalse(recovery.canRetry)
        XCTAssertFalse(recovery.showsModelPicker)
      }
    }
  }

  func testInterleavedAnswersKeepTheirOwnUsageAcrossIndependentDeliveries() throws {
    let history = try ChatEventProjection.history(rows: [
      row("ask", .inputPrompt, at: 0), row("draft", .outputMessage, at: 1),
      row("other", .outputMessage, run: "background", at: 2),
      row("delivery", .outputMessage, run: nil, at: 3), row("answer", .outputMessage, at: 4)
    ])
    XCTAssertEqual(history.workSections.map(\.anchorMessageID), ["draft", "other", "answer"])
    XCTAssertTrue(history.workSections.allSatisfy { $0.hiddenMessageIDs.isEmpty })
    XCTAssertEqual(history.runUsageAnchors, ["run": "answer", "background": "other"])
    XCTAssertTrue(history.messages.contains { $0.id == "delivery" })
  }

  func testCapturedModelChangesApplyOncePerRunAndNormalizeAutoAliases() throws {
    func capture(_ model: String, in run: String, tier: String? = nil) -> ChatEvent {
      let document = ChatUserMessage(parts: [
        .init(type: "text", text: "Continue"),
        .init(type: "model", selectedModel: model, serviceTier: tier)
      ])
      return ChatEvent(
        id: UUID().uuidString, runId: run, createdAt: .now, eventType: .inputPrompt,
        payload: .init(userMessage: document))
    }
    let rows = [
      capture("auto", in: "first"), capture("okou-1.0", in: "second"),
      capture("deep", in: "third"), capture("another", in: "third"),
      capture("deep", in: "fourth", tier: "priority"), capture("deep", in: "fifth")
    ]
    let messages = try ChatEventProjection.history(rows: rows).messages
    XCTAssertEqual(messages.map(\.text), Array(repeating: "Continue", count: 6))
    let changes = messages.compactMap(\.modelChange)
    XCTAssertEqual(changes.count, 3)
    guard case .model(let switchTo) = changes.first else {
      return XCTFail("Expected a single change away from automatic selection")
    }
    XCTAssertEqual(switchTo.id, "deep")
    XCTAssertEqual(changes.dropFirst().map { $0 }, [.fastMode(true), .fastMode(false)])
  }
}
