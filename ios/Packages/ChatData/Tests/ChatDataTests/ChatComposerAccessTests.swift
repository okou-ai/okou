import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatComposerAccessTests: XCTestCase {
  private typealias FixtureData = ConnectorHTTPFixtures

  func testBrowserSelectionExplicitlyClearsComputerAndIsReadBack() async throws {
    let selected = Mutex<ChatComputerAccess?>(nil)
    let fixture = ChatHTTPFixture.api { request in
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

  func testDirectoryConnectionBeforeFirstMessageAddsAnAccountWithoutCreatingAChat() async throws {
    let fixture = ChatHTTPFixture.api { request in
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
    let fixture = ChatHTTPFixture.api { request in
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
    let commands = fixture.commands
    let thread = try await commands.createThread(
      modelSelection: ChatModelSelection(), composerOptions: options)
    XCTAssertEqual(thread.id, FixtureData.threadID)
  }
}
