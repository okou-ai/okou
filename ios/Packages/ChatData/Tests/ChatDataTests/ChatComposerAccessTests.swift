import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatComposerAccessTests: XCTestCase {
  private typealias FixtureData = ConnectorHTTPFixtures

  func testConnectorListReadsBuiltinAndCustomMemberAccessInOneRequest() async throws {
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture(
      onHandledRequest: { request in
        requests.withLock { $0.append(request) }
      },
      handler: { request in
        guard request.httpMethod == "GET", request.url?.path == "/api/connector-account-access"
        else {
          throw URLError(.unsupportedURL)
        }
        return ChatHTTPResponse(body: FixtureData.managedOverview)
      })
    let service = ChatComposerAccess(client: fixture.client)
    let entries = try await service.connectors()
    XCTAssertEqual(entries.map(\.target), [.builtin("slack"), .custom(FixtureData.customID)])
    let slack = try XCTUnwrap(entries.first)
    XCTAssertEqual(slack.access.accounts.count, 2)
    XCTAssertFalse(slack.access.available)
    let urls = requests.withLock { $0.compactMap(\.url) }
    XCTAssertEqual(urls.count, 1)
    let url = try XCTUnwrap(urls.first)
    XCTAssertNil(URLComponents(url: url, resolvingAgainstBaseURL: false)?.query)
  }

  func testExplicitOffAndInheritedRemoteDefaultHaveDifferentPersistedEffects() async throws {
    let override = Mutex<Bool?>(nil)
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      if path
        == "/api/chat-threads/\(FixtureData.threadID)/remote-access/ssh/\(FixtureData.accountID)",
        ["PUT", "DELETE"].contains(request.httpMethod ?? "")
      {
        if request.httpMethod == "DELETE" {
          XCTAssertTrue(chatRequestBody(request).isEmpty)
          override.withLock { $0 = nil }
        } else {
          struct Body: Decodable { let enabled: Bool }
          let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
          override.withLock { $0 = body.enabled }
        }
        return ChatHTTPResponse(body: "{}")
      }
      if request.httpMethod == "GET",
        path == "/api/chat-threads/\(FixtureData.threadID)/remote-access"
      {
        let value = override.withLock { $0 }
        return ChatHTTPResponse(
          body: """
            {"ssh":[{"connectionId":"\(FixtureData.accountID)","displayName":"Build Mac","defaultEnabled":true,"overrideEnabled":\(value.map { $0 ? "true" : "false" } ?? "null"),"enabled":\(value ?? true)}],"vnc":[]}
            """)
      }
      throw URLError(.unsupportedURL)
    }
    let service = ChatComposerAccess(client: fixture.client)
    try await service.setRemote(
      threadID: FixtureData.threadID, protocol: .ssh, connectionID: FixtureData.accountID,
      enabled: false)
    let disabled = try await service.remoteAccess(threadID: FixtureData.threadID)
    XCTAssertEqual(disabled.ssh.first?.overrideEnabled, false)
    XCTAssertEqual(disabled.ssh.first?.enabled, false)
    try await service.setRemote(
      threadID: FixtureData.threadID, protocol: .ssh, connectionID: FixtureData.accountID,
      enabled: nil)
    let inherited = try await service.remoteAccess(threadID: FixtureData.threadID)
    XCTAssertNil(inherited.ssh.first?.overrideEnabled)
    XCTAssertEqual(inherited.ssh.first?.enabled, true)
  }

  func testBrowserSelectionExplicitlyClearsComputerAndIsReadBack() async throws {
    let selected = Mutex<ChatComputerAccess?>(nil)
    let fixture = ChatHTTPFixture { request in
      if matchesChatRequest(
        request, method: "POST", path: "/api/chat-threads/\(FixtureData.threadID)/computer-use-host"
      ) {
        struct Body: Decodable {
          let cloudBrowserEnabled: Bool
          let computerUseHostId: String?
          enum CodingKeys: String, CodingKey { case cloudBrowserEnabled, computerUseHostId }
          init(from decoder: any Decoder) throws {
            let values = try decoder.container(keyedBy: CodingKeys.self)
            computerUseHostId = try values.decode(String?.self, forKey: .computerUseHostId)
            cloudBrowserEnabled = try values.decode(Bool.self, forKey: .cloudBrowserEnabled)
          }
        }
        let value = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        guard value.cloudBrowserEnabled, value.computerUseHostId == nil else {
          throw URLError(.unsupportedURL)
        }
        selected.withLock {
          $0 = ChatComputerAccess(
            computerUseHostId: value.computerUseHostId,
            cloudBrowserEnabled: value.cloudBrowserEnabled)
        }
        return ChatHTTPResponse(status: 204, body: "")
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(FixtureData.threadID)/metadata")
      {
        let value = try XCTUnwrap(selected.withLock { $0 })
        return ChatHTTPResponse(
          body: """
            {"id":"\(FixtureData.threadID)","computerUseHostId":null,"cloudBrowserEnabled":\(value.cloudBrowserEnabled)}
            """)
      }
      throw URLError(.unsupportedURL)
    }
    let service = ChatComposerAccess(client: fixture.client)
    try await service.setComputerAccess(
      ChatComputerAccess(cloudBrowserEnabled: true), threadID: FixtureData.threadID)
    let value = try await service.computerAccess(threadID: FixtureData.threadID)
    XCTAssertTrue(value.cloudBrowserEnabled)
    XCTAssertNil(value.computerUseHostId)
  }

  func testAccountSearchAndPaginationKeepTheirExactConnectorTarget() async throws {
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(request.url!.path, "/api/connector-accounts/connections")
      let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems!
      XCTAssertTrue(query.contains(URLQueryItem(name: "kind", value: "builtin")))
      XCTAssertTrue(query.contains(URLQueryItem(name: "connectorSlug", value: "slack")))
      XCTAssertTrue(query.contains(URLQueryItem(name: "search", value: "Work")))
      let isSecond = query.contains(URLQueryItem(name: "cursor", value: "page-two"))
      let account = FixtureData.account(
        id: isSecond ? FixtureData.siblingID : FixtureData.accountID)
      return ChatHTTPResponse(
        body: """
          {"connections":[\(account)],"nextCursor":\(isSecond ? "null" : "\"page-two\""),"defaultConnection":\(FixtureData.account())}
          """)
    }
    let service = ChatComposerAccess(client: fixture.client)
    let first = try await service.accounts(target: .builtin("slack"), search: "Work")
    let second = try await service.accounts(
      target: .builtin("slack"), search: "Work", cursor: first.nextCursor)
    XCTAssertEqual(first.connections.map(\.id), [FixtureData.accountID])
    XCTAssertEqual(second.connections.map(\.id), [FixtureData.siblingID])
    XCTAssertNil(second.nextCursor)
    XCTAssertEqual(second.defaultConnection?.id, FixtureData.accountID)
  }

  func testDirectoryConnectionBeforeFirstMessageAddsAnAccountWithoutCreatingAChat() async throws {
    let fixture = ChatHTTPFixture { request in
      switch request.url!.path {
      case "/api/connectors/slack/no-auth":
        struct Account: Decodable {
          let intent: String
          let connectionId: String?
        }
        struct Body: Decodable {
          let account: Account
        }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        XCTAssertEqual(body.account.intent, "add")
        XCTAssertNil(body.account.connectionId)
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      case "/api/connector-catalog/slack":
        return try XCTUnwrap(FixtureData.response(request))
      default: throw URLError(.unsupportedURL)
      }
    }
    let service = ChatConnectorService(client: fixture.client)
    let action = ChatConnectorAction.configuration(
      target: .builtin("slack"), threadID: nil)
    let loaded = try await service.status(action)
    let status = try XCTUnwrap(loaded)
    XCTAssertNil(status.account)
    let result = try await service.start(
      status: status, method: status.builtin?.authMethods.first, values: [:], options: [:])
    XCTAssertEqual(try result.operatedID, FixtureData.accountID)
  }

  func testNewConversationCarriesPendingRemoteChoices() async throws {
    var options = ChatComposerOptions()
    options.initialRemoteAccessOverrides = [
      ChatRemoteOverride(protocol: .vnc, connectionId: FixtureData.siblingID, enabled: true)
    ]
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/chat-threads" {
        struct Body: Decodable {
          let initialRemoteAccessOverrides: [ChatRemoteOverride]
        }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        XCTAssertEqual(body.initialRemoteAccessOverrides.first?.protocol, .vnc)
        XCTAssertEqual(body.initialRemoteAccessOverrides.first?.enabled, true)
        return ChatHTTPResponse(
          status: 201,
          body:
            "{\"id\":\"\(FixtureData.threadID)\",\"createdAt\":\"2026-10-24T00:00:00Z\",\"selectedModel\":null}"
        )
      }
      throw URLError(.unsupportedURL)
    }
    let commands = ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
    let thread = try await commands.createThread(
      modelSelection: ChatModelSelection(), composerOptions: options)
    XCTAssertEqual(thread.id, FixtureData.threadID)
  }
}
