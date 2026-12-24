import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class AccountAccessTests: XCTestCase {
  private typealias API = ConnectorHTTPFixtures
  private typealias Service = ConnectorAccessHTTPFixture
  private typealias Settings = ComposerConnectorStore
  private func settings(_ server: Service) async -> ComposerConnectorStore {
    let client = server.http.client
    let commands = ChatCommands(client: client, sync: ChatSync(client: client))
    let root = ComposerConnectorStore(
      service: ChatComposerAccess(client: client), authorizationService: commands.connectorActions,
      webURL: server.http.baseURL, graph: makeTestWorkspaceGraph(), threadID: API.threadID,
      includesRemote: false, didFail: { _ in })
    addTeardownBlock { @MainActor in root.close() }
    await root.refresh()
    return root
  }
  private func fixture() -> Service { Service(onUnhandledRequest: { XCTFail($0) }) }
  private func editor(_ root: Settings) throws -> ComposerConnectorPermissionResources {
    try XCTUnwrap(root.openPermissions(slug: "slack", label: "Slack"))
  }
  private func accounts(_ root: Settings) throws -> ComposerConnectorAccountResources {
    try XCTUnwrap(root.openAccounts(try XCTUnwrap(root.connectors.first)))
  }

  func testFilteredGrantChangesOnlyVisibleToolsForTheChosenDuration() async throws {
    let server = fixture()
    let root = await settings(server)
    let sheet = try editor(root)
    sheet.update(search: "read", duration: "24h")
    await sheet.apply(.allowListed)
    let preview = try await sheet.store.get(sheet.page).value
    XCTAssertEqual(
      preview.draft.edits,
      ["read": ChatPermissionEdit(permission: "read", action: "allow", expiresIn: "24h")])
    XCTAssertTrue(server.state.withLock { $0.grants.isEmpty })
    let saved = await sheet.save()
    XCTAssertTrue(saved)
    XCTAssertEqual(server.state.withLock { $0.grants.map(\.permission) }, ["read"])
    XCTAssertNotNil(server.state.withLock { $0.grants.first?.expiresAt })
  }

  func testDiscardingTheSheetDoesNotTurnAPendingDenialIntoPolicy() async throws {
    let server = fixture()
    let root = await settings(server)
    let sheet = try editor(root)
    await sheet.apply(.deny("write"))
    XCTAssertTrue(try sheet.store.get(sheet.controls).hasChanges)
    root.closePermissions()
    let saved = await sheet.save()
    XCTAssertFalse(saved)
    let fresh = try editor(root)
    let preview = try await fresh.store.get(fresh.page).value
    XCTAssertEqual(preview.policy(for: "write"), .ask)
    XCTAssertTrue(server.state.withLock { $0.grants.isEmpty })
  }

  func testRestoringDefaultsRemovesOldExceptionsBeforeSavingANewDenial() async throws {
    let server = fixture()
    server.state.withLock { $0.grants = [.init(permission: "read", action: "allow")] }
    let root = await settings(server)
    let sheet = try editor(root)
    await sheet.apply(.reset)
    await sheet.apply(.deny("write"))
    let saved = await sheet.save()
    XCTAssertTrue(saved)
    XCTAssertEqual(server.state.withLock { $0.grants.map(\.permission) }, ["write"])
    XCTAssertEqual(server.state.withLock { $0.grants.first?.action }, "deny")
    XCTAssertNil(server.state.withLock { $0.grants.first?.expiresAt })
  }

  func testCatalogWithoutPermissionsHidesTheSettingsEntry() async {
    let server = fixture()
    server.state.withLock { $0.hasPermissions = false }
    let root = await settings(server)
    XCTAssertEqual(root.connectors.count, 1)
    XCTAssertEqual(
      root.connectors.flatMap { root.snapshot.reconnectAccountIDs(for: $0) }, [API.siblingID])
    XCTAssertFalse(root.canConfigurePermissions(slug: "slack"))
  }

  func testGrantingTheSecondAccountForAnHourPreservesThePrimaryAccount() async throws {
    let root = await settings(fixture())
    let sheet = try accounts(root)
    await sheet.apply(.policy(API.siblingID, .allowHour))
    let response = try await sheet.store.get(sheet.page).value
    let second = try XCTUnwrap(response.policies.first { $0.connectionId == API.siblingID })
    XCTAssertTrue(second.enabled)
    XCTAssertNotNil(second.expiresAt)
    let first = try XCTUnwrap(response.policies.first { $0.connectionId == API.accountID })
    XCTAssertTrue(first.enabled)
    XCTAssertNil(first.expiresAt)
  }

  func testRejectedAccountChangeReadsBackTheOriginalAccess() async throws {
    let server = fixture()
    server.state.withLock { $0.rejectPolicyOnce = true }
    let root = await settings(server)
    let sheet = try accounts(root)
    await sheet.apply(.policy(API.siblingID, .allowAlways))
    let page = try await sheet.store.get(sheet.page).value
    XCTAssertFalse(server.state.withLock { $0.rejectPolicyOnce })
    XCTAssertEqual(page.policies.first { $0.connectionId == API.siblingID }?.enabled, false)
    XCTAssertFalse(root.isUpdatingAccounts)
  }

  func testPoppedAccountScreenCannotRevokeAccessInANewScreen() async throws {
    let server = fixture()
    let root = await settings(server)
    let previous = try accounts(root)
    root.retireAccounts(previous)
    let live = try accounts(root)
    await previous.apply(.policy(API.accountID, .deny))
    let page = try await live.store.get(live.page).value
    XCTAssertEqual(page.policies.first { $0.connectionId == API.accountID }?.enabled, true)
    XCTAssertFalse(server.state.withLock { $0.requests.contains { $0.httpMethod == "PUT" } })
  }
}
