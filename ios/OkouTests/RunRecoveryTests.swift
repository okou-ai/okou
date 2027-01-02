import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RunRecoveryTests: XCTestCase {
  private let id = FailureRecoveryFixture.failureID

  func testContinuingATimeoutPreservesTheUsersUnsentQuestion() async throws {
    let service = FailureRecoveryFixture()
    let session = await service.open()
    defer { session.close() }
    let chat = session.chat
    chat.draft = "for the next run"
    let error = try XCTUnwrap(chat.messages.last?.failure)
    XCTAssertTrue(chat.failureState(error).recovery.continues)
    await chat.recoverFailure(id)
    XCTAssertEqual(try service.sent().map(\.prompt), ["continue"])
    XCTAssertEqual(chat.draft, "for the next run")
    XCTAssertTrue(chat.messages.contains { $0.text == "Already generated content." })
    XCTAssertNil(chat.history?.latestFailureID)
  }

  func testARecoveryTapRechecksWhetherAnotherDeviceAlreadyContinued() async throws {
    let service = FailureRecoveryFixture()
    let session = await service.open()
    defer { session.close() }
    XCTAssertEqual(session.chat.history?.latestFailureID, id)
    service.state.value.withLock {
      $0.rows.append(
        FailureRecoveryFixture.row(
          4, type: "input.prompt",
          payload:
            #"{"userMessage":{"version":1,"parts":[{"type":"text","text":"handled elsewhere"}]}}"#))
    }
    await session.chat.recoverFailure(id)
    XCTAssertTrue(try service.sent().isEmpty)
    XCTAssertEqual(session.chat.messages.last?.text, "handled elsewhere")
  }

  func testASecondProviderFailureMovesRecoveryToExactlyOneNewCard() async throws {
    let service = FailureRecoveryFixture(reason: "provider_server_error")
    service.state.value.withLock { $0.failNextSend = true }
    let session = await service.open()
    defer { session.close() }
    await session.chat.recoverFailure(id)
    let active = try XCTUnwrap(session.chat.history?.latestFailureID)
    XCTAssertNotEqual(active, id)
    await session.chat.recoverFailure(id)
    XCTAssertEqual(try service.sent().count, 1)
    await session.chat.recoverFailure(active)
    XCTAssertEqual(Set(try service.sent().map(\.clientEventId)).count, 2)
  }

  func testAnUnconfirmedContinuationBlocksAnotherRecoveryUntilReconciled() async throws {
    let service = FailureRecoveryFixture()
    service.state.value.withLock { $0.sendStatus = 503 }
    let session = await service.open()
    defer { session.close() }
    await session.chat.recoverFailure(id)
    let pending = try XCTUnwrap(session.chat.pending.first)
    XCTAssertEqual(session.chat.deliveryFailures[pending.id], .unconfirmed)
    await session.chat.recoverFailure(id)
    XCTAssertEqual(try service.sent().count, 1)
    await session.chat.refresh()
    XCTAssertTrue(session.chat.pending.isEmpty)
    XCTAssertTrue(session.chat.deliveryFailures.isEmpty)
  }

  func testARejectedSendIsDistinguishedFromALostAcknowledgement() async throws {
    let service = FailureRecoveryFixture()
    service.state.value.withLock {
      $0.sendStatus = 403
      $0.persistSend = false
    }
    let session = await service.open()
    defer { session.close() }
    session.chat.draft = "still mine"
    await session.chat.send()
    let failed = try XCTUnwrap(session.chat.pending.first)
    guard case .notSent(let reason) = session.chat.deliveryFailures[failed.id] else {
      return XCTFail("The user needs a definitive rejection")
    }
    XCTAssertFalse(reason.isEmpty)
    XCTAssertTrue(failed.needsRetry)
    XCTAssertEqual(failed.text, "still mine")
  }

  func testContextExhaustionRequiresANewConversation() async throws {
    let service = FailureRecoveryFixture(reason: "context_window_exceeded")
    let session = await service.open()
    defer { session.close() }
    let failed = try XCTUnwrap(session.chat.messages.last?.failure)
    XCTAssertEqual(session.chat.failureState(failed).recovery.kind, .newChat)
    await session.chat.recoverFailure(id)
    XCTAssertTrue(try service.sent().isEmpty)
  }

  func testInvalidCredentialsCannotSpendASubscriptionReset() async throws {
    let service = FailureRecoveryFixture(reason: "invalid_credentials")
    let session = await service.open()
    defer { session.close() }
    let failure = try XCTUnwrap(session.chat.messages.last?.failure)
    let review = await session.chat.readFailureState(failure)
    XCTAssertEqual(review.recovery.kind, .settings)
    XCTAssertNil(review.resetAccountID)
    await session.chat.recoverFailure(id, resetUsage: true)
    XCTAssertTrue(service.state.value.withLock { $0.resetKeys.isEmpty && $0.sends.isEmpty })
  }

  func testAConfirmedUsageResetContinuesOnceOnTheSameAccount() async throws {
    let service = FailureRecoveryFixture(reason: "usage_limit")
    let session = await service.open()
    defer { session.close() }
    let failure = try XCTUnwrap(session.chat.messages.last?.failure)
    let review = await session.chat.readFailureState(failure)
    XCTAssertEqual(review.resetAccountID, ModelHTTPFixtures.accountID)
    XCTAssertEqual(review.resetsRemaining, 2)
    await session.chat.recoverFailure(id, resetUsage: true)
    let keys = service.state.value.withLock { $0.resetKeys }
    XCTAssertEqual(keys.count, 1)
    XCTAssertNotNil(keys.first.flatMap(UUID.init(uuidString:)))
    XCTAssertEqual(try service.sent().map(\.prompt), ["continue"])
  }

  func testDisconnectingTheSubscriptionDuringReviewCancelsTheReset() async throws {
    let service = FailureRecoveryFixture(reason: "usage_limit")
    let session = await service.open()
    defer { session.close() }
    service.state.value.withLock { $0.accounts = #"{"modelProviders":[]}"# }
    await session.chat.recoverFailure(id, resetUsage: true)
    XCTAssertTrue(service.state.value.withLock { $0.resetKeys.isEmpty })
    XCTAssertTrue(try service.sent().isEmpty)
    XCTAssertEqual(session.chat.history?.latestFailureID, id)
  }

  func testGrokLimitShowsTheActiveRetryAccountAndNeverOffersACodexReset() async throws {
    let service = FailureRecoveryFixture(reason: "usage_limit")
    service.state.value.withLock {
      $0.model = "grok-4.7"
      $0.userModels =
        userModelsResponse(subscriptions: [
          .init(model: "grok-4.7", providerType: "grok")
        ]).body
      $0.accounts = """
        {"modelProviders":[
          {"id":"\(ModelHTTPFixtures.accountID)","type":"grok","accountLabel":"work",
           "isActive":true,"needsReconnect":false,"subscriptionUsageCachedAt":"2027-01-02T01:00:00Z",
           "subscriptionUsage":{"weekly":null,"fiveHour":null,
            "monthly":{"remainingPercent":0,"resetAt":"2099-03-01T12:00:00Z"}}}]}
        """
    }
    let session = await service.open()
    defer { session.close() }
    let failure = try XCTUnwrap(session.chat.messages.last?.failure)
    let review = await session.chat.readFailureState(failure)
    XCTAssertEqual(review.accountLabel, "work")
    XCTAssertEqual(review.resetDetails.count, 1)
    XCTAssertTrue(review.showsModelPicker)
    XCTAssertNil(review.resetAccountID)
    service.state.value.withLock {
      $0.accounts = """
        {"modelProviders":[{"id":"\(ModelHTTPFixtures.threadID)","type":"grok",
          "isActive":true,"accountLabel":"home","needsReconnect":false}]}
        """
    }
    await session.chat.refreshFailureAccounts()
    let switched = await session.chat.readFailureState(failure)
    XCTAssertEqual(switched.accountLabel, "home")
    XCTAssertTrue(switched.resetDetails.isEmpty)
    await session.chat.recoverFailure(id, resetUsage: true)
    XCTAssertTrue(service.state.value.withLock { $0.resetKeys.isEmpty && $0.sends.isEmpty })
    await session.chat.recoverFailure(id)
    XCTAssertEqual(try service.sent().map(\.prompt), ["continue"])
  }

  func testRecoveryShowsTheUpdatedWorkspaceCreditBalanceWithoutSendingAnotherPrompt() async throws {
    let service = FailureRecoveryFixture(reason: "insufficient_credits")
    service.state.value.withLock { $0.credits = 11 }
    let session = await service.open()
    defer { session.close() }
    let failure = try XCTUnwrap(session.chat.messages.last?.failure)
    let state = await session.chat.readFailureState(failure)
    XCTAssertEqual(state.recovery.kind, .billing)
    XCTAssertEqual(state.billing?.creditBalance, 11)
    XCTAssertNil(state.resetAccountID)
    XCTAssertTrue(try service.sent().isEmpty)
  }
}
