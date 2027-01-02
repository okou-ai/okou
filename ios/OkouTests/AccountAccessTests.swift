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
    let sync = ChatSync(client: client)
    let commands = ChatCommands(client: client, sync: sync)
    let root = ComposerConnectorStore(
      service: ChatComposerAccess(client: client, sync: sync),
      authorizationService: commands.connectorActions,
      graph: makeTestWorkspaceGraph(), threadID: API.threadID,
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

  private func directoryFixture(reset: Bool = false) -> ChatHTTPFixture {
    let grantID = UUID().uuidString
    return ChatHTTPFixture.api { request in
      let path = "/api/connector-sync"
      let target = #"{"kind":"builtin","connectorSlug":"slack"}"#
      if matchesChatRequest(
        request, method: "GET", path: path,
        query: ["accountsSince": "2", "permissionsSince": "2"])
      {
        let deletes = reset ? "[]" : #"["\#(API.accountID)"]"#
        return ChatHTTPResponse(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":3,"reset":\(reset),"deletes":\(deletes),"upserts":[]},
            "permissions":{"throughSeq":2,"reset":false,"deletes":[],"upserts":[]}}
            """)
      }
      if matchesChatRequest(request, method: "GET", path: path)
        || matchesChatRequest(
          request, method: "GET", path: path,
          query: ["accountsSince": "1", "permissionsSince": "1"])
      {
        let first = request.url?.query == nil
        let seq = first ? 1 : 2
        let account = try API.syncedAccount(
          id: API.accountID, slug: "slack", label: first ? "Work" : "Renamed",
          authMethod: "api-token", allowed: first)
        return ChatHTTPResponse(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":\(seq),"reset":\(first),"deletes":[],"upserts":[\(account)]},
            "permissions":{"throughSeq":\(seq),"reset":\(first),"deletes":[],"upserts":[
              {"id":"\(grantID)","connectorSlug":"slack","permission":"read",
              "action":"\(first ? "allow" : "deny")","expiresAt":null}]}}
            """)
      }
      if matchesChatRequest(request, method: "GET", path: "/api/remotes/overview") {
        return ChatHTTPResponse(
          body: """
            {"computerUseHosts":[],"cloudBrowserAvailable":false,"cloudBrowserEnabledByDefault":false,
            "sshHosts":[],"vncHosts":[]}
            """)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-account-access",
        query: ["directorySlugs": ""])
      {
        return ChatHTTPResponse(body: "[]")
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-account-access",
        query: ["directorySlugs": "slack"])
      {
        return ChatHTTPResponse(
          body:
            #"[{"target":\#(target),"label":"Slack","icon":null,"hasPermissions":true,"accounts":[]}]"#
        )
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-catalog/slack/permissions")
      {
        return try API.permissionCatalog(
          slug: "slack", label: "Slack", permissions: [["name": "read"], ["name": "write"]])
      }
      return try API.inspectAccount(
        request, id: API.accountID, slug: "slack", authMethod: "api-token",
        scopeMismatch: request.url?.query == nil ? nil : false)
    }
  }

  func testOpenSettingsReflectsRemoteRevocationWithoutASelectedChat() async throws {
    let workspace = directoryFixture().workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let root = workspace.modelStore.openSettingsConnectors()
    await root.refresh()
    let connector = try XCTUnwrap(root.connectors.first)
    let accounts = try XCTUnwrap(root.openAccounts(connector, managesAccounts: true))
    let original = try await accounts.store.get(accounts.page).value
    XCTAssertEqual(original.policies.first?.enabled, true)
    let sheet = try editor(root)
    await sheet.apply(.deny("write"))
    let before = try await sheet.store.get(sheet.page).value
    XCTAssertEqual(before.policy(for: "read"), .allow)

    await workspace.refresh([.connectorAccounts])

    let after = try await sheet.store.get(sheet.page).value
    XCTAssertEqual(after.policy(for: "read"), .deny)
    XCTAssertEqual(after.draft.edits["write"]?.action, "deny")
    let updated = try await accounts.store.get(accounts.page).value
    XCTAssertEqual(updated.policies.first?.enabled, false)
    XCTAssertEqual(updated.accounts.first?.displayName, "Renamed")
  }

  func testOpenAccountManagerReflectsRenameAndLastAccountDeletion() async throws {
    try await checkOpenManager(reset: false)
  }

  func testOpenAccountManagerClearsAccountsOnDirectoryReset() async throws {
    try await checkOpenManager(reset: true)
  }

  private func checkOpenManager(reset: Bool) async throws {
    let workspace = directoryFixture(reset: reset).workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let thread = ChatThread(
      id: API.threadID, title: "Work", createdAt: .now, updatedAt: .now, sortAt: .now)
    workspace.list.insertCreated(thread)
    workspace.selectedThreadID = thread.id
    let root = try XCTUnwrap(workspace.selectedConversation?.modelSelection?.connectors)
    await root.refresh()
    let connector = try XCTUnwrap(root.connectors.first)
    let manager = try XCTUnwrap(root.openAccounts(connector, managesAccounts: true))
    let original = try await manager.store.get(manager.page).value
    XCTAssertEqual(original.accounts.first?.displayName, "Work")

    await workspace.refresh([.connectorAccounts])
    let renamed = try await manager.store.get(manager.page).value
    XCTAssertEqual(renamed.accounts.first?.displayName, "Renamed")
    XCTAssertEqual(renamed.policies.first?.enabled, false)

    await workspace.refresh([.connectorAccounts])
    let empty = try await manager.store.get(manager.page).value
    XCTAssertTrue(empty.accounts.isEmpty)
    XCTAssertTrue(empty.policies.isEmpty)
    XCTAssertNil(empty.nextCursor)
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
    XCTAssertTrue(
      server.state.withLock { state in
        state.requests.contains {
          matchesChatRequest(
            $0, method: "GET", path: "/api/connector-account-access",
            query: ["directorySlugs": "slack"])
        }
      })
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
    XCTAssertEqual(response.accounts.map(\.id).sorted(), [API.accountID, API.siblingID])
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
