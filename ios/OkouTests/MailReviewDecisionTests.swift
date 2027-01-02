import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MailReviewDecisionTests: XCTestCase {
  private typealias Mail = MailDraftBatchHTTPFixture
  private let ids = MailDraftBatchHTTPFixture.ids

  func testAChatLinkResolvesTheStoredRecipientListAndNeverSendsOnOpen() async throws {
    let message = MailDraftMessageReview()
    defer { message.close() }
    let link = Mail.link()
    let displayed = try await message.open("[Check emails](\(link))")
    let batch = try XCTUnwrap(displayed.first)
    XCTAssertEqual(displayed.count, 1)
    XCTAssertEqual(batch.readyIDs, ids)
    XCTAssertEqual(message.fixture.batchReadCount(), 1)
    XCTAssertEqual(message.fixture.batchReviewCount(), 1)
    XCTAssertTrue(message.fixture.batchSendPayloads.isEmpty)
  }

  func testUntrustedOrAmbiguousLinksCannotReadOrSendMail() async throws {
    let message = MailDraftMessageReview()
    defer { message.close() }
    for destination in [
      "https://untrusted.invalid\(Mail.link())",
      Mail.link() + "."
    ] {
      let opened = try await message.open("[Review](\(destination))")
      XCTAssertTrue(opened.isEmpty, destination)
    }
    for id in [Mail.batchID, Mail.otherBatchID] {
      XCTAssertEqual(message.fixture.batchReadCount(id), 0)
      XCTAssertEqual(message.fixture.batchReviewCount(id), 0)
    }
    let parameterized = try await message.open(
      "[Review](\(Mail.link())?batch=\(Mail.otherBatchID))")
    XCTAssertEqual(try XCTUnwrap(parameterized.first).readyIDs, ids)
    XCTAssertEqual(message.fixture.batchReadCount(Mail.otherBatchID), 0)
    XCTAssertTrue(message.fixture.batchSendPayloads.isEmpty)
  }

  func testReadingOneMessageBodyDoesNotDemandEveryOtherBody() async throws {
    let fixture = Mail()
    let scope = try mailReview(fixture)
    let batch = scope.batch
    await batch.load()
    XCTAssertEqual(batch.readyIDs, ids)
    XCTAssertEqual(fixture.readCount(ids[0]), 0)
    await batch.loadDetails(id: ids[1])
    let items = try scope.graph.get(batch.items)
    let selected = try XCTUnwrap(items.first { $0.id == ids[1] }?.draft)
    XCTAssertEqual(selected.subject, "Email 2")
    XCTAssertEqual(fixture.readCount(ids[1]), 1)
    XCTAssertEqual(fixture.readCount(ids[2]), 0)
  }

  func testAnUnreadableMessageCannotBeSentUntilARefreshConfirmsIt() async throws {
    let fixture = Mail()
    fixture.state.withLock { $0.drafts[ids[0]]?.reviewFailedOnce = true }
    let batch = try mailReview(fixture).batch
    await batch.refresh()
    XCTAssertEqual(batch.readyIDs, Array(ids.dropFirst()))
    await batch.send(ids: [ids[0]])
    XCTAssertTrue(fixture.batchSendPayloads.isEmpty)
    await batch.refresh()
    XCTAssertEqual(batch.readyIDs, ids)
    XCTAssertEqual(fixture.batchReviewCount(), 2)
  }

  func testSendingASelectionExcludesDuplicatesAndUnknownDrafts() async throws {
    let service = Mail()
    let batch = try mailReview(service).batch
    await batch.load()
    await batch.send(ids: [ids[3], ids[0], Mail.outsideID, ids[0]])
    XCTAssertEqual(service.batchSendPayloads, [[ids[0], ids[3]]])
    XCTAssertEqual(batch.lastResult?.succeeded, 2)
    XCTAssertEqual(batch.readyIDs, [ids[1], ids[2]])
    XCTAssertTrue(service.postedIDs.isEmpty)
  }

  func testQueuedEmailIsSeparateFromDeliveredEmailAndCannotBeSentTwice() async throws {
    let fixture = Mail()
    let batch = try mailReview(fixture).batch
    await batch.load()
    await batch.send(ids: ids)
    XCTAssertEqual(batch.lastResult?.succeeded, 2)
    XCTAssertEqual(batch.lastResult?.queued, 2)
    XCTAssertTrue(batch.readyIDs.isEmpty)
    await batch.send(ids: ids)
    XCTAssertEqual(fixture.batchSendPayloads, [ids])
  }

  func testMessagesAlreadySentOrDeletedElsewhereDropOutOfTheActionableSelection() async throws {
    let fixture = Mail()
    let batch = try mailReview(fixture).batch
    await batch.load()
    fixture.state.withLock {
      $0.drafts[ids[0]]?.status = "sent"
      $0.drafts[ids[3]]?.status = "deleted"
    }
    await batch.refresh()
    await batch.send(ids: ids)
    XCTAssertEqual(fixture.batchSendPayloads, [[ids[1], ids[2]]])
    XCTAssertEqual(batch.lastResult?.queued, 1)
  }

  func testAnInterruptedBatchDemandsReadbackBeforeASecondAttempt() async throws {
    let fixture = Mail()
    fixture.state.withLock { $0.dropBatchSendResponseOnce = true }
    let batch = try mailReview(fixture).batch
    await batch.load()
    await batch.send(ids: [ids[0], ids[3]])
    XCTAssertEqual(batch.lastResult?.awaitingConfirmation, 2)
    XCTAssertEqual(batch.readyIDs, [ids[1], ids[2]])
    await batch.send(ids: [ids[0]])
    XCTAssertEqual(fixture.batchSendPayloads.count, 1)
    XCTAssertTrue(try XCTUnwrap(batch.cards.first).requiresReadback)
  }

  func testConfirmedBatchRejectionAllowsTheUserToCorrectAndResubmit() async throws {
    let fixture = Mail()
    fixture.state.withLock { $0.batchSendErrorOnce = 400 }
    let batch = try mailReview(fixture).batch
    await batch.load()
    await batch.send(ids: [ids[1]])
    XCTAssertEqual(batch.lastResult?.failed, 1)
    XCTAssertEqual(batch.lastResult?.awaitingConfirmation, 0)
    XCTAssertTrue(batch.readyIDs.contains(ids[1]))
    await batch.send(ids: [ids[1]])
    XCTAssertEqual(fixture.batchSendPayloads, [[ids[1]], [ids[1]]])
    XCTAssertEqual(batch.lastResult?.succeeded, 1)
  }

  func testReviewedGmailRejectionShowsTheServerReasonAndCountsOneFailedAttempt() async throws {
    let fixture = Mail()
    let id = ids[0]
    fixture.state.withLock { $0.drafts[id]?.sendErrorOnce = 400 }
    let scope = try mailReview(fixture, reviewedGmail: true)
    let batch = scope.batch
    await batch.load()
    await batch.send(ids: [id])
    let notice = try XCTUnwrap(scope.graph.get(batch.items).first?.attempt.sendNotice)
    XCTAssertEqual(notice.message, "Isolated mail failure")
    XCTAssertEqual(notice.batchID, Mail.batchID)
    XCTAssertEqual(batch.lastResult?.failed, 1)
    XCTAssertTrue(batch.readyIDs.contains(id))
    XCTAssertEqual(fixture.postedIDs, [id])
    await batch.refresh()
    XCTAssertNil(try scope.graph.get(batch.items).first?.attempt.sendNotice)
    XCTAssertEqual(fixture.postedIDs, [id])
  }

  func testReviewedGmailConflictKeepsSendLockedWhenTheReadStillFindsADraft() async throws {
    let fixture = Mail()
    let id = ids[0]
    fixture.state.withLock {
      $0.drafts[id]?.gmailReview = "ready"
      $0.drafts[id]?.sendErrorOnce = 409
      $0.drafts[id]?.sendErrorCodeOnce = "CONFLICT"
    }
    let registry = mailRegistry(fixture, reviewedGmail: true)
    let card = registry.mailDraft(id)
    await card.load()
    await card.send()
    let review = try registry.stateStore.get(card.review)
    XCTAssertEqual(review.attempt.sendNotice?.message, "Isolated mail failure")
    XCTAssertEqual(review.draft?.status, .draft)
    XCTAssertTrue(review.attempt.requiresReadback)
    await card.refresh()
    await card.send()
    XCTAssertEqual(fixture.postedIDs, [id])
  }

  func testReviewedGmailRateLimitStopsTheBatchWithoutReadingOrSendingAgain() async throws {
    let fixture = Mail()
    let id = ids[0]
    fixture.state.withLock {
      $0.drafts[id]?.sendErrorOnce = 409
      $0.drafts[id]?.sendErrorCodeOnce = "MAIL_RATE_LIMITED"
    }
    let batch = try mailReview(fixture, reviewedGmail: true).batch
    await batch.load()
    await batch.send(ids: [id, ids[1]])
    XCTAssertEqual(fixture.postedIDs, [id])
    XCTAssertEqual(fixture.readCount(id), 1)
    XCTAssertEqual(batch.lastResult?.notStarted, 2)
    XCTAssertEqual(batch.lastResult?.failed, 0)
    XCTAssertEqual(batch.readyIDs, ids)
  }

  func testAPartiallyProcessedBatchRetiresOnlyThoseAlreadySent() async throws {
    let fixture = Mail()
    fixture.state.withLock { $0.drafts[ids[3]]?.batchSendOutcomeOnce = "failed" }
    let batch = try mailReview(fixture).batch
    await batch.load()
    await batch.send(ids: [ids[0], ids[3]])
    XCTAssertEqual(batch.lastResult?.succeeded, 1)
    XCTAssertEqual(batch.lastResult?.failed, 1)
    XCTAssertFalse(batch.readyIDs.contains(ids[0]))
    XCTAssertTrue(batch.readyIDs.contains(ids[3]))
  }

  func testADiscardAppliesToOneSelectedMessageWithoutSendingAnyOthers() async throws {
    let service = Mail()
    let batch = try mailReview(service).batch
    await batch.load()
    await batch.discard(id: ids[3])
    let discards = service.state.withLock {
      $0.requests.filter { $0.httpMethod == "DELETE" }.compactMap { $0.url?.path }
    }
    XCTAssertEqual(discards, [Mail.path(ids[3])])
    XCTAssertEqual(service.state.withLock { $0.drafts[ids[3]]?.status }, "deleted")
    XCTAssertTrue(service.batchSendPayloads.isEmpty)
    XCTAssertEqual(batch.readyIDs, Array(ids.prefix(3)))
  }

  func testTheSecondConfirmationDuringAnInFlightSendIsIgnored() async throws {
    let gate = DraftRequest(expectation(description: "Batch submitted"))
    let service = Mail { req, _ in
      if req.url?.path == Mail.batchSendPath { await gate.intercept() }
    }
    defer { gate.release() }
    let batch = try mailReview(service).batch
    await batch.load()
    let selected = [ids[0]]
    let pending = Task { await batch.send(ids: selected) }
    await fulfillment(of: [gate.sent], timeout: 3)
    XCTAssertTrue(batch.isWorking)
    await batch.send(ids: [ids[3]])
    gate.release()
    await pending.value
    XCTAssertEqual(service.batchSendPayloads, [selected])
    XCTAssertTrue(batch.readyIDs.contains(ids[3]))
  }

  func testClosingTheReviewRetiresOldSelections() async throws {
    let fixture = Mail()
    let scope = try mailReview(fixture)
    await scope.batch.load()
    let targets = try scope.graph.get(scope.batch.items).compactMap(\.sendTarget)
    XCTAssertEqual(targets.count, 4)
    scope.batch.deactivate()
    await scope.batch.send(confirmed: targets)
    XCTAssertTrue(fixture.batchSendPayloads.isEmpty)
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }
}
