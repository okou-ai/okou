import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ChatConnectorAccessStoreTests: XCTestCase {
  private typealias FixtureData = ConnectorHTTPFixtures

  func testSupportedPermissionEntryRemainsAvailableWithAllAccountsOff() async throws {
    for kind in ["supported", "unsupported", "custom"] {
      var state = ConnectorAccessHTTPFixture.State()
      state.custom = kind == "custom"
      state.hasPermissions = kind != "unsupported"
      state.enabled = [FixtureData.accountID: false, FixtureData.siblingID: false]
      state.defaultID = nil
      let fixture = makeFixture(state)
      let store = makeStore(fixture)
      defer { store.close() }
      await store.refresh()
      let connector = try XCTUnwrap(store.connectors.first)
      XCTAssertEqual(
        store.canConfigurePermissions(slug: connector.target.connectorSlug), kind == "supported")
      if kind == "supported" {
        try await store.service.savePermissions(
          slug: "slack",
          edits: [ChatPermissionEdit(permission: "read", action: "allow", expiresIn: "24h")])
        let permissions = try await store.service.permissions(slug: "slack")
        XCTAssertEqual(
          permissions.metadata.policy(for: "read", grants: permissions.grants, at: .now), .allow)
        let access = try await store.service.connectorAccess(
          target: .builtin("slack"), threadID: FixtureData.threadID)
        XCTAssertFalse(access.available)
        XCTAssertNil(access.currentConnectionId)
      }
    }
  }

  private func makeFixture(_ state: ConnectorAccessHTTPFixture.State = .init())
    -> ConnectorAccessHTTPFixture
  {
    ConnectorAccessHTTPFixture(initial: state, onUnhandledRequest: { XCTFail($0) })
  }

  private func makeStore(_ fixture: ConnectorAccessHTTPFixture, thread: ChatThread? = nil)
    -> ComposerConnectorStore
  {
    ComposerConnectorStore(
      service: ChatComposerAccess(client: fixture.http.client),
      authorizationService: ChatConnectorService(client: fixture.http.client),
      webURL: fixture.http.baseURL, graph: makeTestWorkspaceGraph(), threadID: thread?.id,
      didFail: { _ in })
  }
}
