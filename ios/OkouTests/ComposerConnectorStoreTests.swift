import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComposerConnectorStoreTests: XCTestCase {
  func testNewChatOffersOnlineComputersAndRetainsItsSelectionWhenItGoesOffline() async throws {
    let status = Mutex("online")
    let fixture = ChatHTTPFixture.api { request in
      if request.url!.path == "/api/remotes/overview" {
        return ChatHTTPResponse(
          body: """
            {"computerUseHosts":[{"id":"\(FixtureData.accountID)","displayName":"Studio Mac","status":"\(status.withLock { $0 })"},{"id":"\(FixtureData.siblingID)","displayName":"Travel Mac","status":"offline"},{"id":"\(FixtureData.customID)","displayName":"Travel Mac","status":"offline"}],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[],"vncHosts":[]}
            """)
      }
      if matchesChatRequest(request, method: "GET", path: "/api/connector-account-access") {
        return ChatHTTPResponse(body: "[]")
      }
      throw URLError(.unsupportedURL)
    }
    let store = makeStore(fixture)
    defer { store.close() }
    await store.refresh()
    _ = try await remoteValue(store)
    XCTAssertEqual(store.visibleComputerUseHosts.map(\.id), [FixtureData.accountID])

    await store.setComputerAccess(ChatComputerAccess(computerUseHostId: FixtureData.accountID))
    status.withLock { $0 = "offline" }
    await store.refresh()
    _ = try await remoteValue(store)
    XCTAssertEqual(store.visibleComputerUseHosts.map(\.id), [FixtureData.accountID])
    XCTAssertEqual(store.pendingOptions.computerAccess?.computerUseHostId, FixtureData.accountID)

    await store.setComputerAccess(ChatComputerAccess())
    XCTAssertTrue(store.visibleComputerUseHosts.isEmpty)
    XCTAssertNil(store.pendingOptions.computerAccess?.computerUseHostId)
  }
}

@MainActor
extension XCTestCase {
  fileprivate typealias FixtureData = ConnectorHTTPFixtures

  fileprivate func connectedValue(_ store: ComposerConnectorStore) async throws
    -> [ChatComposerConnector]
  {
    let resources = try XCTUnwrap(store.resources)
    return try await resources.store.get(resources.connected).value
  }

  fileprivate func remoteValue(_ store: ComposerConnectorStore) async throws
    -> ComposerConnectorResources.Remote
  {
    let resources = try XCTUnwrap(store.resources)
    return try await resources.store.get(resources.remote).value
  }

  fileprivate func makeStore(_ fixture: ChatHTTPFixture, thread: ChatThread? = nil)
    -> ComposerConnectorStore
  {
    ComposerConnectorStore(
      service: ChatComposerAccess(client: fixture.client),
      authorizationService: ChatConnectorService(client: fixture.client),
      webURL: URL(string: "https://app.example.invalid")!, graph: makeTestWorkspaceGraph(),
      threadID: thread?.id, didFail: { _ in })
  }
}
