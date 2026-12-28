import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import UserNotifications
import XCTest

@testable import Okou

@MainActor
final class ExternalEntryTests: XCTestCase {
  func testOnlyTheVerifiedConnectorReturnMayCarryAnOpaqueTicket() throws {
    let host = try XCTUnwrap(
      Bundle.main.object(forInfoDictionaryKey: "ConnectorCallbackHost") as? String)
    let id = UUID().uuidString.lowercased()
    let ticket = String(repeating: "A", count: 43)
    let path = "https://\(host)/native/connector-authorization?attemptId=\(id)"
    let legacy = "ai.okou.ios://connector-authorization/\(id)"
    let url = try XCTUnwrap(URL(string: path + "#ticket=" + ticket))
    let result = try XCTUnwrap(ConnectorProviderAuthorization.returnLink(url))
    XCTAssertEqual(result.attemptID, id)
    XCTAssertEqual(result.ticket, ticket)
    let recovery = try XCTUnwrap(URL(string: legacy))
    XCTAssertEqual(ConnectorProviderAuthorization.returnAttemptID(recovery), id)
    XCTAssertNil(ConnectorProviderAuthorization.returnLink(recovery)?.ticket)
    for invalid in [
      path + "&ticket=" + ticket, path + "#ticket=" + ticket + "&ticket=" + ticket,
      path + "#ticket=short", legacy + "#ticket=" + ticket,
      path.replacingOccurrences(of: host, with: "other.example")
    ] {
      let link = try XCTUnwrap(URL(string: invalid))
      XCTAssertNil(ConnectorProviderAuthorization.returnLink(link))
    }
  }

  private let phone = NotificationSystemFixture()
  private func center() throws -> NotificationService {
    let id = UUID().uuidString
    let defaults = try XCTUnwrap(UserDefaults(suiteName: id))
    addTeardownBlock { @MainActor in defaults.removePersistentDomain(forName: id) }
    return NotificationService(system: phone, defaults: defaults)
  }

  private func workspace(
    _ server: ChatHTTPFixture = .api { _ in throw URLError(.unsupportedURL) }, user: String = "anna"
  ) -> NotificationWorkspace {
    NotificationWorkspace(
      scopeID: "session-" + user, userID: user, workspaceID: "home", client: server.client,
      sync: ChatSync(client: server.client))
  }

  private func push(user: String = "anna", org: String = "home") throws -> NotificationDestination {
    try XCTUnwrap(
      NotificationDestination(userInfo: [
        "okou": [
          "version": 1, "userId": user, "workspaceId": org, "threadId": storeThreadID,
          "runId": storeRunID, "notificationId": UUID().uuidString
        ]
      ]))
  }

  func testPermissionIsRequestedOnceAfterTheFirstSend() async throws {
    let app = try center()
    await app.update(workspace: workspace())
    XCTAssertEqual(phone.prompts, 0)
    await app.requestAfterSend()
    await app.requestAfterSend()
    XCTAssertEqual(phone.prompts, 1)
    XCTAssertEqual(app.status, .authorized)
  }

  func testTheForegroundOnlyBannersOtherWorkspacesOfTheCurrentAccount() async throws {
    let app = try center()
    await app.update(workspace: workspace())
    XCTAssertTrue(app.foregroundOptions(for: try push()).isEmpty)
    XCTAssertTrue(app.foregroundOptions(for: try push(user: "lee", org: "other")).isEmpty)
    XCTAssertEqual(app.foregroundOptions(for: try push(org: "other")), [.banner, .sound])
  }

  func testNewLoginCannotConsumeAPreviousAccountsNotificationTap() async throws {
    let app = try center()
    let destination = try push()
    app.receiveTap(destination)
    XCTAssertEqual(app.pendingDestination, destination)
    await app.update(workspace: workspace(user: "lee"))
    XCTAssertNil(app.pendingDestination)
    let prefetched = await app.synchronize(destination)
    XCTAssertFalse(prefetched)
  }

  func testRevokingPushUsesANewerRevisionForTheSameInstallation() async throws {
    struct Operation: Decodable, Sendable {
      let installationId: String
      let revision: Int
      let deviceToken: String?
    }
    let requests = Mutex<[Operation]>([])
    let server = ChatHTTPFixture.api { request in
      guard let method = request.httpMethod, ["POST", "DELETE"].contains(method),
        matchesChatRequest(request, method: method, path: "/api/ios-push-registrations")
      else { throw URLError(.unsupportedURL) }
      let operation = try JSONDecoder().decode(Operation.self, from: chatRequestBody(request))
      XCTAssertEqual(method, operation.deviceToken == nil ? "DELETE" : "POST")
      requests.withLock { $0.append(operation) }
      return .init(status: 204, body: "")
    }
    let app = try center()
    phone.status = .authorized
    app.didRegister(deviceToken: Data(repeating: 0x0e, count: 32))
    await app.update(workspace: workspace(server))
    try await app.unregister()
    let ops = requests.withLock { $0 }
    XCTAssertEqual(ops.count, 2)
    let registration = try XCTUnwrap(ops.first)
    let removal = try XCTUnwrap(ops.last)
    XCTAssertEqual(registration.deviceToken, String(repeating: "0e", count: 32))
    XCTAssertEqual(removal.installationId, registration.installationId)
    XCTAssertGreaterThan(removal.revision, registration.revision)
    XCTAssertNil(removal.deviceToken)
  }

  func testBadgeUsesTheDeviceCountAndOnlyReportsTheCurrentAccountsReceipts() async throws {
    let server = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/ios-notifications/reconcile")
      else { throw URLError(.unsupportedURL) }
      let json = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
      guard case .array(let list) = json["notifications"] else {
        throw URLError(.badServerResponse)
      }
      XCTAssertEqual(list.map { $0["identifier"] }, [.string("kept")])
      return .init(body: #"{"unreadCount":27,"badgeCount":1,"removeIdentifiers":[]}"#)
    }
    let app = try center()
    phone.delivered = [
      .init(identifier: "kept", destination: try push()),
      .init(identifier: "previous", destination: try push(user: "lee"))
    ]
    await app.update(workspace: workspace(server))
    await app.refreshNotificationState(userID: "anna")
    XCTAssertEqual(phone.delivered.map(\.identifier), ["kept"])
    XCTAssertEqual(phone.badgeCount, 1)
    await app.refreshNotificationState(userID: nil)
    XCTAssertTrue(phone.delivered.isEmpty)
    XCTAssertEqual(phone.badgeCount, 0)
  }

  func testAnUnknownReceiptCannotEraseAnUnrelatedAlert() async throws {
    let server = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/ios-notifications/reconcile")
      else { throw URLError(.unsupportedURL) }
      return .init(body: #"{"unreadCount":0,"badgeCount":0,"removeIdentifiers":["a","unknown"]}"#)
    }
    let app = try center()
    phone.delivered = [.init(identifier: "a", destination: try push())]
    phone.badgeCount = 1
    await app.update(workspace: workspace(server))
    await app.refreshNotificationState(userID: "anna")
    XCTAssertEqual(phone.delivered.map(\.identifier), ["a"])
    XCTAssertEqual(phone.badgeCount, 1)
  }

  func testWidgetLinkWaitsForTheRightWorkspaceAndOpensOnce() throws {
    let links = OkouWidgetLinks()
    let bundle = try XCTUnwrap(Bundle.main.bundleIdentifier)
    XCTAssertTrue(
      links.receive(
        try XCTUnwrap(URL(string: "\(bundle)://widget/chat/\(storeThreadID)?workspace=team"))))
    XCTAssertNil(links.takeChat(in: "personal"))
    XCTAssertEqual(links.takeChat(in: "team"), storeThreadID)
    XCTAssertNil(links.takeChat(in: "team"))
  }

  private func row(_ id: String) -> ChatThread {
    ChatThread(
      id: id, title: "Work", createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast)
  }

  func testWidgetShowsAnUnreadResultAheadOfLiveAndPinnedWork() {
    var pinned = row("saved")
    pinned.pinnedAt = .now
    var live = row("live")
    live.indicator = .active
    var result = row("ready")
    result.indicator = .unread
    let list = OkouWidgetPublishing.snapshot(
      workspaceID: "home", threads: [pinned, live, result], name: nil, hasDraft: { _ in true })
    XCTAssertEqual(list.chats.map(\.id), ["ready", "live", "saved"])
    XCTAssertEqual(list.chats.map(\.state), [.finished, .working, .draft])
  }

  func testWidgetNeverUsesASlotForHiddenOrArchivedChats() {
    var hidden = row("hidden")
    hidden.isHidden = true
    var archived = row("archived")
    archived.isArchived = true
    let rows = [hidden, archived] + (1...13).map { row(String($0)) }
    let list = OkouWidgetPublishing.snapshot(
      workspaceID: "home", threads: rows, name: nil, hasDraft: { _ in false })
    XCTAssertEqual(list.chats.map(\.id), (1...12).map { String($0) })
  }

  func testRemovedAndReinstalledWidgetRejectsTheOldWorkspacesLateSnapshot() async throws {
    let device = WidgetSystemFixture()
    device.configurations = { [OkouWidgetPublishing.kind] }
    let root = WorkspaceWidgets(system: device)
    await root.setPhase(.active)?.value
    let old = try XCTUnwrap(root.publicationID)
    root.clear()
    await root.setPhase(.active)?.value
    let current = try XCTUnwrap(root.publicationID)
    XCTAssertNotEqual(old, current)
    let snapshot = OkouWidgetPublishing.snapshot(
      workspaceID: "home", threads: [row("x")], name: nil, hasDraft: { _ in false })
    root.publish(snapshot, for: old)
    XCTAssertNil(device.snapshot)
    root.publish(snapshot, for: current)
    XCTAssertEqual(device.snapshot, snapshot)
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
@MainActor
private final class WidgetSystemFixture: StatusWidgetSystem {
  var configurations: @MainActor () async throws -> [String] = { [] }
  private(set) var updates: [OkouWidgetSnapshot] = []
  var snapshot: OkouWidgetSnapshot? { updates.last }

  func currentKinds() async throws -> [String] { try await configurations() }
  func publish(_ snapshot: OkouWidgetSnapshot) { updates.append(snapshot) }
  func clear() { updates.removeAll() }

  func state(of id: String) -> OkouWidgetSnapshot.Chat.State? {
    snapshot?.chats.first { $0.id == id }?.state
  }
}
