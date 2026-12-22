import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import UIKit
import UserNotifications
import XCTest

@testable import Okou

@MainActor
final class NotificationTests: XCTestCase {
  func testPermissionIsExplicitAndTheDelegateRegistersTheCurrentTokenWithIncreasingRevisions()
    async throws
  {
    let writes = Mutex<[(String, Data)]>([])
    let registered = expectation(description: "OS token registered through canonical API")
    let fixture = ConversationHistoryFixture(additional: { request in
      if request.url?.path == "/api/ios-push-registrations" {
        writes.withLock { $0.append((request.httpMethod!, chatRequestBody(request))) }
        if request.httpMethod == "POST" { registered.fulfill() }
        return ChatHTTPResponse(body: #"{"success":true}"#)
      }
      throw URLError(.unsupportedURL)
    })
    let system = NotificationSystemFixture()
    let service = notifications(system: system)
    await service.update(workspace: workspace(fixture))
    XCTAssertEqual(system.prompts, 0)
    await service.enable()
    XCTAssertEqual(system.prompts, 1)
    let delegate = NotificationAppDelegate(notifications: service)
    delegate.application(
      UIApplication.shared,
      didRegisterForRemoteNotificationsWithDeviceToken: Data(repeating: 0xab, count: 32))
    await fulfillment(of: [registered], timeout: 3)
    system.status = .denied
    await service.refreshRegistration()
    let observed = writes.withLock { $0 }
    XCTAssertEqual(observed.map(\.0), ["POST", "DELETE"])
    let bodies = try observed.map { try JSONDecoder().decode(Registration.self, from: $0.1) }
    XCTAssertEqual(bodies.count, 2)
    let registration = try XCTUnwrap(bodies.first)
    let removal = try XCTUnwrap(bodies.last)
    XCTAssertEqual(registration.deviceToken, String(repeating: "ab", count: 32))
    XCTAssertEqual(registration.environment, "production")
    XCTAssertEqual(registration.installationId, removal.installationId)
    XCTAssertGreaterThan(removal.revision, registration.revision)
  }

  func testPushRegistrationRecoversThroughTheExplicitNotificationSetupAction() async throws {
    for initialStatus in [503, 401, 426] {
      let status = Mutex(initialStatus)
      let attempts = Mutex<[String]>([])
      let fixture = ConversationHistoryFixture(additional: { request in
        if request.url?.path == "/api/ios-push-registrations" {
          attempts.withLock { $0.append(request.httpMethod ?? "") }
          let result = status.withLock { $0 }
          if result == 200 { return ChatHTTPResponse(body: #"{"success":true}"#) }
          if result == 503 { throw URLError(.cannotConnectToHost) }
          return try ChatHTTPResponse.accessFailure(result, message: "Push setup unavailable")
        }
        throw URLError(.unsupportedURL)
      })
      let system = NotificationSystemFixture()
      system.status = .authorized
      let service = notifications(system: system)
      await service.update(workspace: workspace(fixture))
      service.didRegister(deviceToken: Data(repeating: 0xab, count: 32))
      try await waitForBusinessResult { service.registrationError != nil }
      if initialStatus == 503 {
        XCTAssertNil(service.error)
      } else {
        XCTAssertNotNil(service.error, "Session and upgrade failures retain global feedback")
      }

      status.withLock { $0 = 200 }
      await service.retryRegistration()

      XCTAssertNil(service.registrationError)
      XCTAssertNil(service.error)
      XCTAssertEqual(service.status, .authorized)
      XCTAssertEqual(attempts.withLock { $0 }, ["POST", "POST"])
    }
  }

  func testAccountReplacementCancelsBackgroundWorkAndOtherWorkspacesAreDeferred() async throws {
    let started = expectation(description: "Background snapshot request")
    let gate = AuthenticationRequestGate()
    await gate.hold()
    addTeardownBlock { await gate.releaseAll() }
    let fixture = ConversationHistoryFixture(
      snapshot: { _ in
        started.fulfill()
        await gate.enter()
        try Task.checkCancellation()
        return missingHistorySnapshot()
      })
    let service = notifications()
    await service.update(workspace: workspace(fixture))
    let elsewhere = try XCTUnwrap(
      NotificationDestination(userInfo: payload(workspace: "org_elsewhere")))
    let deferred = await service.synchronize(elsewhere)
    XCTAssertFalse(deferred)
    XCTAssertTrue(fixture.requests.values.withLock { $0.isEmpty })
    let destination = try XCTUnwrap(NotificationDestination(userInfo: payload()))
    let work = Task { await service.synchronize(destination) }
    addTeardownBlock {
      work.cancel()
      _ = await work.value
    }
    await fulfillment(of: [started], timeout: 3)
    await service.update(workspace: nil)
    await gate.releaseAll()
    let updated = await work.value
    XCTAssertFalse(updated)
    XCTAssertFalse(fixture.requests.values.withLock { $0.contains { $0.contains("mark-read") } })
  }

  func testColdTapWaitsForMembershipAndWorkspaceStartupAndRejectsAnotherAccount() async throws {
    let identity = try AuthenticationHTTPFixture()
    addTeardownBlock { await identity.close() }
    identity.state.withLock {
      $0.workspaceIDs = ["org_one", "org_two"]
      $0.activeWorkspaceID = nil
    }
    let authentication = try await identity.authentication()
    let service = notifications()
    let chat = ChatLinkFixture()
    let initial = chat.workspace()
    defer { await initial.close().value }
    let userID = identity.state.withLock { $0.userID }
    let destination = try XCTUnwrap(
      NotificationDestination(
        userInfo: payload(
          user: userID, workspace: "org_two", thread: ChatLinkFixture.sourceID,
          run: ChatLinkFixture.runID(1))))
    service.receiveTap(destination)
    let beforeMembership = await service.openPending(authentication: authentication, store: initial)
    XCTAssertFalse(beforeMembership)
    XCTAssertNil(initial.selectedThreadID)
    await authentication.refresh()
    XCTAssertNil(authentication.activeWorkspaceID)
    service.preparePending(authentication: authentication)
    let beforeWorkspace = await service.openPending(authentication: authentication, store: initial)
    XCTAssertFalse(beforeWorkspace)
    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
    XCTAssertNil(initial.selectedThreadID)
    let target = chat.workspace()
    defer { await target.close().value }
    await service.update(
      workspace: NotificationWorkspace(
        scopeID: "second", userID: userID, workspaceID: "org_two", client: identity.api.client,
        sync: ChatSync(client: identity.api.client)))
    let opened = await service.openPending(authentication: authentication, store: target)
    XCTAssertTrue(opened)
    XCTAssertEqual(target.selectedThreadID, ChatLinkFixture.sourceID)
    service.receiveTap(
      try XCTUnwrap(
        NotificationDestination(userInfo: payload(user: "different_account", workspace: "org_one")))
    )
    let anotherAccount = await service.openPending(authentication: authentication, store: target)
    XCTAssertFalse(anotherAccount)
    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
    service.receiveTap(
      try XCTUnwrap(
        NotificationDestination(userInfo: payload(user: userID, workspace: "org_unavailable"))))
    let unavailableWorkspace = await service.openPending(
      authentication: authentication, store: target)
    XCTAssertFalse(unavailableWorkspace)
    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
  }

  private func notifications(system: NotificationSystemFixture = NotificationSystemFixture())
    -> NotificationService
  {
    let suite = "notification-tests-" + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
    return NotificationService(system: system, defaults: defaults)
  }

  private func workspace(_ fixture: ConversationHistoryFixture) -> NotificationWorkspace {
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: "user_push", workspaceID: "org_push")
    return NotificationWorkspace(
      scopeID: "session_push", userID: "user_push", workspaceID: "org_push",
      client: fixture.http.client,
      sync: ChatSync(
        client: fixture.http.client, cache: CacheTestDirectory(owner: self).cache(scope: scope)))
  }

  private func payload(
    user: String = "user_push", workspace: String = "org_push",
    thread: String = ConversationHistoryFixture.threadID,
    run: String = "60000000-0000-4000-8000-000000000003"
  ) -> [AnyHashable: Any] {
    [
      "okou": [
        "version": 1, "userId": user, "workspaceId": workspace, "threadId": thread, "runId": run,
        "notificationId": run + ":completed"
      ]
    ]
  }

  private struct Registration: Decodable {
    let installationId: String
    let revision: Int
    let deviceToken: String?
    let environment: String?
  }
}

@MainActor
final class NotificationSystemFixture: NotificationSystem {
  var status = UNAuthorizationStatus.notDetermined
  var prompts = 0
  var delivered: [DeliveredChatNotification] = []
  var badgeCount = 0
  var badgeFailures = 0
  var didSetBadgeCount: (@MainActor (Int) -> Void)?
  let environment: String? = "production"
  func authorizationStatus() async -> UNAuthorizationStatus { status }
  func requestAuthorization() async throws -> Bool {
    prompts += 1
    status = .authorized
    return true
  }
  func register() {}
  func openSettings() async {}
  func deliveredNotifications() async -> [DeliveredChatNotification] { delivered }
  func removeDeliveredNotifications(identifiers: [String]) {
    let removed = Set(identifiers)
    delivered.removeAll { removed.contains($0.identifier) }
  }
  func setBadgeCount(_ count: Int) async throws {
    if badgeFailures > 0 {
      badgeFailures -= 1
      throw URLError(.cannotWriteToFile)
    }
    badgeCount = count
    didSetBadgeCount?(count)
  }
}
