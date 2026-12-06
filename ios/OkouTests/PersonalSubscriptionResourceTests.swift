import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class PersonalSubscriptionResourceTests: XCTestCase {
  func testSubscriptionReadersShareOneRequestAndReuseConfirmedAccounts() async throws {
    let gate = ModelResponseGate()
    let started = expectation(description: "Shared account request reached HTTP")
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      reads.withLock { $0 += 1 }
      started.fulfill()
      await gate.wait()
      return ChatHTTPResponse(body: ModelHTTPFixtures.subscriptions)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    let first = Task { await store.refresh() }
    addTeardownBlock { @MainActor in
      store.close()
      first.cancel()
      gate.open()
      _ = await first.value
    }
    await fulfillment(of: [started], timeout: 3)
    let groups = try store.stateStore.get(store.resources.groups)
    let second = Task { await store.refresh() }
    addTeardownBlock {
      second.cancel()
      gate.open()
      _ = await second.value
    }
    gate.open()
    let firstSucceeded = await first.value
    let secondSucceeded = await second.value
    let values = try await groups.value
    XCTAssertTrue(firstSucceeded)
    XCTAssertTrue(secondSucceeded)
    XCTAssertEqual(values.first?.accounts.first?.id, ModelHTTPFixtures.accountID)
    let reused = await store.refresh()
    XCTAssertTrue(reused)
    XCTAssertEqual(store.accounts.first?.accountEmail, "sample@example.invalid")
    // The subscriptions page reads the same confirmed accounts from the graph.
    let confirmed = try store.resources.store.get(store.resources.confirmed)
    XCTAssertEqual(confirmed.accounts.map(\.id), store.accounts.map(\.id))
    XCTAssertEqual(confirmed.revision, store.accountRevision)
    XCTAssertEqual(reads.withLock { $0 }, 1)
  }

  func testConfirmedResetRetriesFailedReadbackWithoutSpendingAnotherCredit() async throws {
    let writes = Mutex(0)
    let failRead = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST",
        request.url?.path
          == "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)/subscription-reset"
      {
        writes.withLock { $0 += 1 }
        failRead.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"outcome\":\"reset\"}")
      }
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      if failRead.withLock({ $0 }) {
        return ChatHTTPResponse(
          status: 503, body: "{\"error\":{\"message\":\"Usage unavailable\"}}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    await store.refresh()
    let account = try XCTUnwrap(store.accounts.first)
    let initial = await store.reset(account)
    XCTAssertFalse(initial)
    XCTAssertNotNil(store.error)
    failRead.withLock { $0 = false }
    let recovered = await store.reset(account)
    XCTAssertTrue(recovered)
    XCTAssertNil(store.error)
    XCTAssertEqual(store.notice, "Usage reset.")
    XCTAssertEqual(writes.withLock { $0 }, 1)
  }

  func testExplicitReadbackAcknowledgesActionFailureWithoutRepeatingTheWrite() async throws {
    let writes = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST",
        request.url?.path
          == "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)/activate"
      {
        writes.withLock { $0 += 1 }
        return ChatHTTPResponse(
          status: 503, body: "{\"error\":{\"message\":\"Response unavailable\"}}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    await store.refresh()
    let account = try XCTUnwrap(store.accounts.first)
    await store.activate(account)
    XCTAssertNotNil(store.error)
    let refreshed = await store.refresh(force: true)
    XCTAssertTrue(refreshed)
    XCTAssertNil(store.error)
    XCTAssertEqual(store.accounts.first?.id, ModelHTTPFixtures.accountID)
    XCTAssertEqual(writes.withLock { $0 }, 1)
  }

  func testClosingWorkspaceCancelsOriginalSubscriptionHTTPAndRejectsItsResult() async throws {
    let began = expectation(description: "Account HTTP began")
    let cancelled = expectation(description: "Original HTTP observed cancellation")
    let gate = ModelResponseGate()
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      began.fulfill()
      return await withTaskCancellationHandler {
        await gate.wait()
        return ChatHTTPResponse(body: ModelHTTPFixtures.subscriptions)
      } onCancel: {
        cancelled.fulfill()
      }
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    let read = Task { await store.refresh() }
    addTeardownBlock { @MainActor in
      store.close()
      read.cancel()
      gate.open()
      _ = await read.value
    }
    await fulfillment(of: [began], timeout: 3)
    store.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    let succeeded = await read.value
    XCTAssertFalse(succeeded)
    XCTAssertTrue(store.accounts.isEmpty)
    XCTAssertThrowsError(try store.resources.invalidate()) {
      XCTAssertTrue($0 is CancellationError)
    }
    XCTAssertThrowsError(try store.stateStore.get(store.resources.value))
  }

  func testUsageFreshnessWindowStartsAfterSuccessfulRead() async throws {
    let clock = Mutex(Date())
    let response = Mutex(ModelHTTPFixtures.subscriptions)
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      reads.withLock { $0 += 1 }
      return ChatHTTPResponse(body: response.withLock { $0 })
    }
    let store = PersonalSubscriptionStore(
      client: fixture.client, authNow: { clock.withLock { $0 } }, didFail: { _ in })
    defer { store.close() }
    await store.refresh()
    response.withLock {
      $0 = $0.replacingOccurrences(of: "sample@example.invalid", with: "fresh@example.invalid")
    }
    clock.withLock { $0 = $0.addingTimeInterval(59) }
    await store.refresh()
    XCTAssertEqual(store.accounts.first?.accountEmail, "sample@example.invalid")
    clock.withLock { $0 = $0.addingTimeInterval(2) }
    await store.refresh()
    XCTAssertEqual(store.accounts.first?.accountEmail, "fresh@example.invalid")
    XCTAssertEqual(reads.withLock { $0 }, 2)
  }

  func testGroupsIncludeGoogleAIAccountStatus() async throws {
    let antigravityJSON = """
      {"subscriptions":[{"id":"00000000-0000-4000-8000-0000000000aa","type":"antigravity","isActive":true,"accountEmail":"pilot@example.invalid","planType":"pro","needsReconnect":false,"subscriptionUsage":{"fiveHour":{"usedPercent":25,"remainingPercent":75,"windowSeconds":18000}}}]}
      """
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: antigravityJSON)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    let refreshed = await store.refresh()
    XCTAssertTrue(refreshed)
    let groups = try await store.stateStore.get(store.resources.groups).value
    let google = try XCTUnwrap(groups.first { $0.type == .antigravity })
    XCTAssertEqual(google.accounts.map(\.accountEmail), ["pilot@example.invalid"])
    XCTAssertEqual(google.accounts.first?.planType, "pro")
    XCTAssertEqual(google.accounts.first?.usageWindows.first?.window.remaining, 75)
    XCTAssertFalse(PersonalSubscriptionType.antigravity.supportsDeviceAuth)
  }
}
