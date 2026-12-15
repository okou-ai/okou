import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ComposerConnectorStoreTests: XCTestCase {
  func testNewChatUsesCloudBrowserDefaultAndRetainsPendingOverride() async throws {
    let fixture = ChatHTTPFixture.api { request in
      if request.url!.path == "/api/remotes/overview" {
        return ChatHTTPResponse(
          body: """
            {"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[],"vncHosts":[]}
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
    XCTAssertFalse(store.computerAccess.cloudBrowserEnabled)
    XCTAssertNil(store.pendingOptions.computerAccess)

    await store.setComputerAccess(ChatComputerAccess(cloudBrowserEnabled: true))
    await store.refresh()
    _ = try await remoteValue(store)
    XCTAssertTrue(store.computerAccess.cloudBrowserEnabled)
    XCTAssertEqual(store.pendingOptions.computerAccess?.cloudBrowserEnabled, true)

    await store.setComputerAccess(ChatComputerAccess(cloudBrowserEnabled: false))
    XCTAssertFalse(store.computerAccess.cloudBrowserEnabled)
    XCTAssertEqual(store.pendingOptions.computerAccess?.cloudBrowserEnabled, false)
  }
}

@MainActor
extension XCTestCase {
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
