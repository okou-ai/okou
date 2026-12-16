import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class NotificationStateTests: XCTestCase {
  func testSigningOutClearsManagedNotificationsAndTheIconBadge() async throws {
    let system = NotificationSystemFixture()
    system.delivered = [
      try receipt("old", user: "previous"), try receipt("other", user: "previous", run: 2)
    ]
    system.badgeCount = 3
    let service = notifications(system)
    await service.refreshNotificationState(userID: nil)
    XCTAssertTrue(system.delivered.isEmpty)
    XCTAssertEqual(system.badgeCount, 0)
    await service.refreshNotificationState(userID: nil)
    XCTAssertTrue(system.delivered.isEmpty)
    XCTAssertEqual(system.badgeCount, 0)
  }

  func testAccountSwitchRejectsAnOldHTTPResponseBeforeUpdatingTheDevice() async throws {
    let system = NotificationSystemFixture()
    system.delivered = [try receipt("old", user: "previous")]
    let started = expectation(description: "Previous account reconciliation is held")
    let gate = AuthenticationRequestGate()
    await gate.hold()
    addTeardownBlock { await gate.releaseAll() }
    let previous = ChatHTTPFixture.api { request in
      guard request.url?.path == "/api/ios-notifications/reconcile", request.httpMethod == "POST"
      else { throw URLError(.unsupportedURL) }
      started.fulfill()
      await gate.enter()
      return ChatHTTPResponse(
        body: #"{"unreadCount":99,"badgeCount":99,"removeIdentifiers":["old"]}"#)
    }
    let current = ChatHTTPFixture.api { request in
      guard request.url?.path == "/api/ios-notifications/reconcile", request.httpMethod == "POST"
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: #"{"unreadCount":12,"badgeCount":2,"removeIdentifiers":[]}"#)
    }
    let service = notifications(system)
    await service.update(workspace: workspace(previous, user: "previous"))
    let opening = Task { await service.refreshNotificationState(userID: "previous") }
    addTeardownBlock {
      await gate.releaseAll()
      await opening.value
    }
    await fulfillment(of: [started], timeout: 3)
    system.delivered = [try receipt("current", user: "current")]
    await service.update(workspace: workspace(current, user: "current"))
    await gate.releaseAll()
    await opening.value
    XCTAssertEqual(system.delivered.map(\.identifier), ["current"])
    XCTAssertEqual(system.badgeCount, 2)
  }

  func testOpeningPersistsTheBadgeCursorForLaterBackgroundReconciliation() async throws {
    let suite = "notification-badge-" + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
    let system = NotificationSystemFixture()
    system.status = .authorized
    let firstCursor = expectation(description: "Foreground badge cursor is sent")
    let cursors = NotificationBadgeCursorFixture()
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "POST", path: "/api/ios-push-registrations") {
        return ChatHTTPResponse(body: #"{"success":true}"#)
      }
      guard matchesChatRequest(request, method: "POST", path: "/api/ios-notifications/reconcile")
      else {
        throw URLError(.unsupportedURL)
      }
      let body = try JSONDecoder().decode(
        SubmittedNotifications.self, from: chatRequestBody(request))
      if let cursor = body.badgeClearSequence {
        let previous = await cursors.record(cursor)
        if let previous {
          XCTAssertEqual(cursor, previous)
        } else {
          firstCursor.fulfill()
        }
      }
      return ChatHTTPResponse(body: #"{"unreadCount":9,"badgeCount":0,"removeIdentifiers":[]}"#)
    }
    let service = NotificationService(system: system, defaults: defaults)
    service.didRegister(deviceToken: Data(repeating: 0xab, count: 32))
    await service.update(workspace: workspace(fixture, user: "current"))
    service.setForeground(true)
    await service.refreshNotificationState(userID: "current")
    await fulfillment(of: [firstCursor], timeout: 3)

    let restoredCursor = expectation(description: "Background launch reuses the badge cursor")
    let backgroundFixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "POST", path: "/api/ios-push-registrations") {
        return ChatHTTPResponse(body: #"{"success":true}"#)
      }
      guard matchesChatRequest(request, method: "POST", path: "/api/ios-notifications/reconcile")
      else {
        throw URLError(.unsupportedURL)
      }
      let body = try JSONDecoder().decode(
        SubmittedNotifications.self, from: chatRequestBody(request))
      let previous = await cursors.current()
      XCTAssertNotNil(body.badgeClearSequence)
      XCTAssertEqual(body.badgeClearSequence, previous)
      if await cursors.observeBackground() { restoredCursor.fulfill() }
      return ChatHTTPResponse(body: #"{"unreadCount":9,"badgeCount":0,"removeIdentifiers":[]}"#)
    }
    let background = NotificationService(system: system, defaults: defaults)
    background.didRegister(deviceToken: Data(repeating: 0xab, count: 32))
    await background.update(workspace: workspace(backgroundFixture, user: "current"))
    await background.refreshNotificationState(userID: "current")
    await fulfillment(of: [restoredCursor], timeout: 3)
    XCTAssertEqual(system.badgeCount, 0)
  }

  private func notifications(_ system: NotificationSystemFixture) -> NotificationService {
    let suite = "notification-state-" + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    addTeardownBlock { defaults.removePersistentDomain(forName: suite) }
    return NotificationService(system: system, defaults: defaults)
  }

  private func workspace(_ fixture: ChatHTTPFixture, user: String) -> NotificationWorkspace {
    NotificationWorkspace(
      scopeID: user, userID: user, workspaceID: "org_test", client: fixture.client,
      sync: ChatSync(client: fixture.client))
  }

  private func receipt(_ id: String, user: String, run: Int = 1) throws
    -> DeliveredChatNotification
  {
    let destination = try XCTUnwrap(
      NotificationDestination(userInfo: [
        "okou": [
          "version": 1, "userId": user, "workspaceId": "org_test",
          "threadId": ChatLinkFixture.sourceID, "runId": ChatLinkFixture.runID(run),
          "notificationId": id
        ]
      ]))
    return DeliveredChatNotification(identifier: id, destination: destination)
  }

  private struct SubmittedNotifications: Decodable {
    struct Receipt: Decodable {
      let identifier: String
    }
    let notifications: [Receipt]
    let registrationRevision: Int?
    let badgeClearSequence: Int?
  }
}

private actor NotificationBadgeCursorFixture {
  private var cursor: Int?
  private var observedBackground = false
  func record(_ value: Int) -> Int? {
    let previous = cursor
    cursor = value
    return previous
  }
  func current() -> Int? { cursor }
  func observeBackground() -> Bool {
    guard !observedBackground else { return false }
    observedBackground = true
    return true
  }
}
