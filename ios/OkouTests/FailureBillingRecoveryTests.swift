import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class FailureBillingRecoveryTests: XCTestCase {
  func testAdminsAndMembersSeeTheCreditFailureAndCanRecheckTheBalance() async throws {
    let fixture = FailureRecoveryFixture(
      reason: "insufficient_credits", error: "insufficient_credits")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let initial = await conversation.readFailureState(failure)
    let transcript = ConversationRowProjection(
      conversation: conversation, transcript: conversation.currentTranscript,
      window: conversation.currentWindow, isSending: conversation.isSending,
      models: conversation.modelSelection?.presentation
    ).rows
    XCTAssertTrue(transcript.contains { $0.message?.text == "Already generated content." })
    XCTAssertFalse(try XCTUnwrap(initial.billing).hasCredits)
    let adminCopy = AssistantFailureCopy.content(initial)
    XCTAssertEqual(adminCopy.title, "Out of credits")
    XCTAssertEqual(adminCopy.description, "This workspace didn't have enough credits for this run.")
    fixture.state.value.withLock {
      $0.billingAdmin = false
      $0.canBuyCredits = false
    }
    await conversation.refreshFailureAccounts()
    let member = await conversation.readFailureState(failure)
    XCTAssertFalse(try XCTUnwrap(member.billing).hasCredits)
    let memberCopy = AssistantFailureCopy.content(member)
    XCTAssertEqual(memberCopy.title, adminCopy.title)
    XCTAssertEqual(memberCopy.description, adminCopy.description)
    await conversation.recoverFailure(failure.id)
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
    fixture.state.value.withLock {
      $0.credits = 100
      $0.canBuyCredits = true
    }
    await conversation.refreshFailureAccounts()
    let funded = await conversation.readFailureState(failure)
    XCTAssertEqual(AssistantFailureCopy.content(funded).title, "Credits available")
    XCTAssertEqual(AssistantFailureCopy.content(funded).description, "You can continue chatting.")
    conversation.draft = "A new input"
    await conversation.send()
    let historical = conversation.failureState(failure)
    XCTAssertFalse(historical.isCurrent)
    XCTAssertEqual(AssistantFailureCopy.content(historical).description, adminCopy.description)
  }

  func testRepeatedCreditDiagnosticUsesOnlyTheBillingCard() async throws {
    let fixture = FailureRecoveryFixture(reason: "insufficient_credits", error: "No credits")
    fixture.state.value.withLock {
      $0.rows[1] = FailureRecoveryFixture.row(
        2, type: "output.message",
        payload: #"{"content":"Insufficient credits. Add credits to continue."}"#)
    }
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let rows = ConversationRowProjection(
      conversation: conversation, transcript: conversation.currentTranscript,
      window: conversation.currentWindow, isSending: conversation.isSending,
      models: conversation.modelSelection?.presentation
    ).rows
    let row = try XCTUnwrap(rows.first { $0.id == FailureRecoveryFixture.failureID })
    guard case .failure(_, let state, _, _) = row.content else {
      return XCTFail("Expected a billing card")
    }
    XCTAssertEqual(AssistantFailureCopy.content(state).title, "Out of credits")
    XCTAssertFalse(
      rows.contains { $0.message?.text == "Insufficient credits. Add credits to continue." })
  }

  func testRetiringBillingContextCancelsOriginalHTTPAndPreventsFutureReads() async throws {
    let fixture = FailureRecoveryFixture(reason: "insufficient_credits", error: "No credits")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let owner = UUID()
    conversation.setDetailVisible(true, owner: owner)
    let gate = HTTPResponseGate()
    let began = expectation(description: "Billing HTTP began")
    let cancelled = expectation(description: "Billing HTTP cancelled at its original transport")
    fixture.state.value.withLock {
      $0.billingGate = gate
      $0.billingRequested = { began.fulfill() }
      $0.billingCancelled = { cancelled.fulfill() }
    }
    let read = Task { await conversation.refreshFailureAccounts() }
    addTeardownBlock {
      read.cancel()
      gate.open()
      await read.value
    }
    await fulfillment(of: [began], timeout: 3)
    let retired = try XCTUnwrap(conversation.failureContext)
    conversation.setDetailVisible(false, owner: owner)
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    await read.value
    XCTAssertThrowsError(try retired.retry()) { XCTAssertTrue($0 is CancellationError) }
    XCTAssertThrowsError(try retired.store.get(XCTUnwrap(retired.billing)))
    await conversation.refreshFailureAccounts()
    await conversation.recoverFailure(FailureRecoveryFixture.failureID)
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let state = await conversation.readFailureState(failure)
    XCTAssertFalse(state.isCurrent)
    XCTAssertNil(state.billing)
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
  }

  func testBillingUpgradeBlocksRecoveryWithoutChangingTranscript() async throws {
    let fixture = FailureRecoveryFixture(reason: "insufficient_credits", error: "No credits")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let messages = conversation.messages
    fixture.state.value.withLock { $0.billingStatus = 426 }
    await conversation.refreshFailureAccounts()
    try await waitForBusinessResult(watching: conversation) { conversation.needsUpgrade }
    let context = try XCTUnwrap(conversation.failureContext)
    let original = try context.store.get(XCTUnwrap(context.billing))
    guard case .failure(let error) = await original.result else {
      return XCTFail("The original billing resource must retain the upgrade failure")
    }
    XCTAssertEqual((error as? APIClientError)?.statusCode, 426)
    let blocked = await conversation.readFailureState(failure)
    XCTAssertFalse(blocked.isCurrent)
    XCTAssertNil(blocked.billing)
    XCTAssertNil(blocked.resetAccountID)
    fixture.state.value.withLock { $0.billingStatus = 200 }
    await conversation.refreshFailureAccounts()
    await conversation.recoverFailure(failure.id)
    XCTAssertEqual(conversation.messages, messages)
    XCTAssertTrue(fixture.state.value.withLock { $0.resetKeys.isEmpty && $0.sends.isEmpty })
    conversation.close()
    XCTAssertThrowsError(try context.store.get(XCTUnwrap(context.billing)))
  }
}
