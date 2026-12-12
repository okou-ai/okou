import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import UserNotifications
import XCTest

@testable import Okou

@MainActor
final class NotificationExtensionTests: XCTestCase {
  func testExtensionRestoresSessionAndHistoryBeforeDeliveringOriginalAlert() async throws {
    let offline = Mutex(false)
    let context = try await makeSession {
      if offline.withLock({ $0 }) { throw URLError(.notConnectedToInternet) }
    }
    let fixture = context.history
    let user = context.user
    let directory = context.directory
    let service = NotificationServiceExtension(session: context.session)
    let delivered = deliver(service, to: user)
    await fulfillment(of: [delivered], timeout: 5)
    let cache = directory.cache(
      scope: ChatCacheScope(
        apiBaseURL: fixture.http.baseURL, userID: user, workspaceID: "org_one"))
    let api = context.app
    let sync = ChatSync(client: api, cache: cache)
    let history = await sync.cachedHistory(threadID: ConversationHistoryFixture.threadID)
    XCTAssertEqual(history?.messages.count, 2)
    let threads = await sync.cachedThreads()
    XCTAssertEqual(threads?.first?.id, ConversationHistoryFixture.threadID)
    let receipts = try await sync.pendingPrefetchReports()
    XCTAssertEqual(receipts.count, 1)
    XCTAssertEqual(receipts.first?.report.source, "extension")
    XCTAssertEqual(receipts.first?.report.outcome, "saved")
    let domain = "nse-reports-" + UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: domain))
    addTeardownBlock { defaults.removePersistentDomain(forName: domain) }
    let notifications = NotificationService(system: NotificationSystemFixture(), defaults: defaults)
    await notifications.update(
      workspace: NotificationWorkspace(
        scopeID: "session", userID: user,
        workspaceID: "org_one", client: api, sync: sync))
    offline.withLock { $0 = true }
    await notifications.flushPrefetchReports()
    let retained = try await sync.pendingPrefetchReports()
    XCTAssertEqual(retained.count, 1)
    offline.withLock { $0 = false }
    await notifications.flushPrefetchReports()
    let acknowledged = try await sync.pendingPrefetchReports()
    XCTAssertTrue(acknowledged.isEmpty)
    XCTAssertFalse(fixture.requests.values.withLock { $0.contains { $0.contains("mark-read") } })
  }

  func testExpiryDeliversTheOriginalAlertWhileTheNetworkIsStillHeld() async throws {
    let context = try await makeSession()
    let user = context.user
    let provider = context.provider
    await provider.clientReads.hold()
    let arrivals = await provider.clientReads.observeRequests()
    let started = expectation(description: "The identity refresh is held before opening storage")
    let observer = Task {
      for await _ in arrivals.arrivals {
        started.fulfill()
        return
      }
    }
    addTeardownBlock {
      observer.cancel()
      await provider.clientReads.releaseAll()
      await provider.clientReads.stopObserving(arrivals.id)
      await observer.value
    }
    let service = NotificationServiceExtension(session: context.session)
    let delivered = deliver(service, to: user)
    await fulfillment(of: [started], timeout: 5)
    service.serviceExtensionTimeWillExpire()
    await fulfillment(of: [delivered], timeout: 1)
    // Releasing identity HTTP cannot open storage: the production session checks
    // cancellation immediately after this refresh returns.
    await provider.clientReads.releaseAll()
  }

  func testUnavailableMembershipDeliversAlertWithoutForeignHistory() async throws {
    let context = try await makeSession()
    let user = context.user
    let directory = context.directory
    let fixture = context.history
    for (targetUser, targetWorkspace) in [("user_foreign", "org_one"), (user, "org_elsewhere")] {
      let service = NotificationServiceExtension(session: context.session)
      let delivered = deliver(service, to: targetUser, workspace: targetWorkspace)
      await fulfillment(of: [delivered], timeout: 5)
      let cache = directory.cache(
        scope: ChatCacheScope(
          apiBaseURL: fixture.http.baseURL,
          userID: targetUser, workspaceID: targetWorkspace))
      let history = try await cache.loadHistory(threadID: ConversationHistoryFixture.threadID)
      await cache.close()
      XCTAssertNil(history)
    }
  }

  private func deliver(
    _ service: NotificationServiceExtension, to user: String, workspace: String = "org_one"
  ) -> XCTestExpectation {
    let delivered = expectation(description: "The original alert is delivered once")
    delivered.assertForOverFulfill = true
    service.didReceive(request(user: user, workspace: workspace)) { content in
      XCTAssertEqual(content.body, "Your result is ready")
      delivered.fulfill()
    }
    return delivered
  }

  private struct SessionFixture {
    let history: ConversationHistoryFixture
    let app: APIClient
    let session: NotificationExtensionSession
    let user: String
    let directory: CacheTestDirectory
    let provider: AuthenticationHTTPFixture
  }

  private func makeSession(beforeRequest: (@Sendable () throws -> Void)? = nil) async throws
    -> SessionFixture
  {
    let provider = try AuthenticationHTTPFixture()
    addTeardownBlock { await provider.close() }
    let fixture = ConversationHistoryFixture(
      count: 2, issuer: provider, beforeRequest: beforeRequest)
    let auth = try await provider.authentication(
      restoredAccessGroup: PushConfiguration.keychain().accessGroup)
    let directory = CacheTestDirectory(owner: self)
    return SessionFixture(
      history: fixture,
      app: APIClient(
        baseURL: fixture.http.baseURL, clientVersion: fixture.http.clientVersion,
        session: fixture.http.session,
        bearerToken: { try await auth.accessToken(workspaceID: "org_one") }),
      session: NotificationExtensionSession(
        clerk: try XCTUnwrap(auth.clerk), apiURL: fixture.http.baseURL,
        version: "1.0.0", directory: directory.url, session: fixture.http.session),
      user: provider.state.withLock { $0.userID }, directory: directory, provider: provider)
  }

  private func request(user: String, workspace: String = "org_one") -> UNNotificationRequest {
    let content = UNMutableNotificationContent()
    content.body = "Your result is ready"
    content.userInfo = [
      "okou": [
        "version": 1, "userId": user, "workspaceId": workspace,
        "threadId": ConversationHistoryFixture.threadID,
        "runId": "60000000-0000-4000-8000-000000000003",
        "notificationId": "60000000-0000-4000-8000-000000000003:completed"
      ]
    ]
    return UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
  }
}
