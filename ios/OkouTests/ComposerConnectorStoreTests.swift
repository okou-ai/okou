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
      return try composerResponse(request)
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
final class ComposerConnectorWritebackTests: XCTestCase {
  func testRejectedRemoteWriteKeepsItsBusinessReasonUntilExplicitReadback() async throws {
    let writes = Mutex(0)
    let holdOld = Mutex(false)
    let oldReading = expectation(description: "Old read captured before rejection")
    let oldResponse = HTTPResponseGate()
    let fixture = ChatHTTPFixture.api { request in
      if try matchesSSHOverride(request, enabled: true) {
        writes.withLock { $0 += 1 }
        return ChatHTTPResponse(
          status: 403, body: #"{"error":{"message":"Remote access is blocked"}}"#)
      }
      let response = try composerResponse(request)
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(FixtureData.threadID)/remote-access")
      {
        let shouldHold = holdOld.withLock { value in
          let held = value
          value = false
          return held
        }
        if shouldHold {
          oldReading.fulfill()
          await oldResponse.wait()
        }
      }
      return response
    }
    let thread = ChatThread(
      id: FixtureData.threadID, title: "Remote work",
      selectedModel: nil,
      createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast,
      pinnedAt: nil, pinOrder: nil, indicator: nil)
    let store = makeStore(fixture, thread: thread)
    defer { store.close() }
    await store.refresh()
    let host = try XCTUnwrap(store.hosts(.ssh).first)
    holdOld.withLock { $0 = true }
    let background = Task { await store.refresh() }
    addTeardownBlock {
      background.cancel()
      oldResponse.open()
      await background.value
    }
    await fulfillment(of: [oldReading], timeout: 3)
    await store.setRemote(host, protocol: .ssh, enabled: true)
    XCTAssertTrue(store.error?.contains("Remote access is blocked") == true)
    XCTAssertFalse(store.canSend)
    oldResponse.open()
    await background.value
    XCTAssertTrue(store.error?.contains("Remote access is blocked") == true)
    XCTAssertFalse(store.canSend)
    await store.setRemote(host, protocol: .ssh, enabled: true)
    XCTAssertEqual(writes.withLock { $0 }, 1)
    await store.refresh()
    XCTAssertTrue(store.canSend)
    XCTAssertEqual(store.hosts(.ssh).first?.enabled, false)
    XCTAssertEqual(writes.withLock { $0 }, 1)
  }

  func testUnknownRemoteWriteRequiresReadbackBeforeSendingAndIsNeverReplayed() async throws {
    struct Server: Sendable {
      var enabled = true
      var writes = 0
    }
    let server = Mutex(Server())
    let blocked = Mutex(false)
    let reading = expectation(description: "Settings readback started")
    let response = HTTPResponseGate()
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/remotes/overview"),
        blocked.withLock({ $0 })
      {
        reading.fulfill()
        await response.wait()
      }
      if try matchesSSHOverride(request, enabled: false) {
        server.withLock {
          $0.enabled = false
          $0.writes += 1
        }
        blocked.withLock { $0 = true }
        throw URLError(.networkConnectionLost)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(FixtureData.threadID)/remote-access")
      {
        let enabled = server.withLock { $0.enabled }
        return ChatHTTPResponse(
          body: """
            {"ssh":[{"connectionId":"\(FixtureData.accountID)","displayName":"Build Mac","defaultEnabled":true,"overrideEnabled":\(enabled),"enabled":\(enabled)}],"vnc":[]}
            """)
      }
      return try composerResponse(request)
    }
    let thread = ChatThread(
      id: FixtureData.threadID, title: "Remote work",
      selectedModel: nil,
      createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast,
      pinnedAt: nil, pinOrder: nil, indicator: nil)
    let store = makeStore(fixture, thread: thread)
    defer { store.close() }
    await store.refresh()
    let host = try XCTUnwrap(store.hosts(.ssh).first)
    let saving = Task { await store.setRemote(host, protocol: .ssh, enabled: false) }
    addTeardownBlock {
      saving.cancel()
      response.open()
      await saving.value
    }
    await fulfillment(of: [reading], timeout: 3)
    XCTAssertFalse(store.canSend)
    await store.setRemote(host, protocol: .ssh, enabled: true)
    XCTAssertEqual(server.withLock { $0.writes }, 1)
    blocked.withLock { $0 = false }
    response.open()
    await saving.value
    _ = try await connectedValue(store)
    _ = try await remoteValue(store)
    XCTAssertNotNil(store.notice)
    XCTAssertTrue(store.canSend)
    XCTAssertEqual(store.hosts(.ssh).first?.overrideEnabled, false)
    XCTAssertEqual(server.withLock { $0.writes }, 1)
  }

  func testPartialReadbackCannotConfirmAnUnknownWriteOrReplayIt() async throws {
    struct Server: Sendable {
      var enabled = true
      var unavailable = false
      var writes = 0
    }
    let server = Mutex(Server())
    let fixture = ChatHTTPFixture.api { request in
      if try matchesSSHOverride(request, enabled: false) {
        server.withLock {
          $0.enabled = false
          $0.unavailable = true
          $0.writes += 1
        }
        throw URLError(.networkConnectionLost)
      }
      if matchesChatRequest(request, method: "GET", path: "/api/remotes/overview"),
        server.withLock({ $0.unavailable })
      {
        return ChatHTTPResponse(
          status: 403, body: #"{"error":{"message":"Remote access unavailable"}}"#)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(FixtureData.threadID)/remote-access")
      {
        let enabled = server.withLock { $0.enabled }
        return ChatHTTPResponse(
          body:
            "{\"ssh\":[{\"connectionId\":\"\(FixtureData.accountID)\",\"displayName\":\"Build Mac\",\"defaultEnabled\":true,\"overrideEnabled\":\(enabled),\"enabled\":\(enabled)}],\"vnc\":[]}"
        )
      }
      return try composerResponse(request)
    }
    let thread = ChatThread(
      id: FixtureData.threadID, title: "Remote work",
      selectedModel: nil,
      createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast,
      pinnedAt: nil, pinOrder: nil, indicator: nil)
    let store = makeStore(fixture, thread: thread)
    defer { store.close() }
    await store.refresh()
    let host = try XCTUnwrap(store.hosts(.ssh).first)
    await store.setRemote(host, protocol: .ssh, enabled: false)
    _ = try await connectedValue(store)
    XCTAssertFalse(store.canSend)
    await store.setRemote(host, protocol: .ssh, enabled: true)
    XCTAssertEqual(server.withLock { $0.writes }, 1)
    server.withLock { $0.unavailable = false }
    await store.refresh()
    let confirmed = try await remoteValue(store)
    XCTAssertEqual(confirmed.access?.ssh.first?.enabled, false)
    XCTAssertTrue(store.canSend)
    XCTAssertEqual(server.withLock { $0.writes }, 1)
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

private func matchesSSHOverride(_ request: URLRequest, enabled: Bool) throws -> Bool {
  let path =
    "/api/chat-threads/\(ConnectorHTTPFixtures.threadID)/remote-access/ssh/\(ConnectorHTTPFixtures.accountID)"
  guard matchesChatRequest(request, method: "PUT", path: path) else { return false }
  guard let body = try? JSONDecoder().decode([String: Bool].self, from: chatRequestBody(request)),
    body == ["enabled": enabled]
  else { throw URLError(.unsupportedURL) }
  return true
}

private func composerResponse(_ request: URLRequest) throws -> ChatHTTPResponse {
  typealias FixtureData = ConnectorHTTPFixtures
  guard request.httpMethod == "GET", request.url?.query == nil else {
    throw URLError(.unsupportedURL)
  }
  switch request.url!.path {
  case "/api/connector-account-access":
    return ChatHTTPResponse(body: "[]")
  case "/api/remotes/overview":
    return ChatHTTPResponse(
      body: """
        {"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[{"connectionId":"\(FixtureData.accountID)","displayName":"Build Mac","defaultEnabled":false}],"vncHosts":[]}
        """)
  case "/api/chat-threads/\(FixtureData.threadID)/metadata":
    return ChatHTTPResponse(body: FixtureData.metadata)
  case "/api/chat-threads/\(FixtureData.threadID)/remote-access":
    return ChatHTTPResponse(
      body: """
        {"ssh":[{"connectionId":"\(FixtureData.accountID)","displayName":"Build Mac","defaultEnabled":false,"overrideEnabled":null,"enabled":false}],"vnc":[]}
        """)
  default: throw URLError(.unsupportedURL)
  }
}
