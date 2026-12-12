import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

private typealias FixtureData = ConnectorHTTPFixtures

@MainActor
final class ChatConnectorTests: XCTestCase {
  private let webURL = URL(string: "https://app.example.invalid")!
  private func action(_ path: String = "/connectors/slack/connect") throws -> ChatConnectorAction {
    try XCTUnwrap(
      ChatConnectorAction.parse(
        path
          + "?threadId=\(FixtureData.threadID)&callbackPrompt=Continue",
        webURL: webURL, threadID: FixtureData.threadID))
  }
  func testTrustedReferencesFenceOriginThreadAndMalformedCallbacks() throws {
    let normal = try action()
    XCTAssertEqual(normal.kind, .connect(slug: "slack"))
    XCTAssertEqual(normal.threadID, FixtureData.threadID)
    XCTAssertEqual(normal.callbackPrompt, "Continue")
    XCTAssertEqual(try action("/connectors/_internal/connect").kind, .connect(slug: "_internal"))
    XCTAssertEqual(
      try action("/connectors/slack/reconnect/\(FixtureData.accountID)").kind,
      .reconnect(target: .builtin("slack"), connectionID: FixtureData.accountID))
    for origin in [
      "https://evil.invalid", "https://app.example.invalid.evil.invalid",
      "http://app.example.invalid", "https://user@app.example.invalid",
      "https://app.example.invalid:8443"
    ] {
      XCTAssertNil(
        ChatConnectorAction.parse(
          origin + "/connectors/slack/connect", webURL: webURL,
          threadID: FixtureData.threadID))
    }
    for value in [
      "/connectors/slack/connect?threadId=\(FixtureData.siblingID)&callbackPrompt=Continue",
      "/connectors/slack/connect?threadId=\(FixtureData.siblingID)",
      "/connectors/slack/connect?callbackPrompt=Continue",
      "/connectors/slack/connect?threadId=\(FixtureData.threadID)&threadId=\(FixtureData.siblingID)",
      "/connectors/_internal/authorize",
      "/connectors/slack/reconnect/not-an-id",
      "/connectors/custom:bad/reconnect/\(FixtureData.accountID)",
      "/connectors/custom:\(FixtureData.customID)/reconnect/not-an-id"
    ] {
      XCTAssertEqual(
        ChatConnectorAction.parse(
          value, webURL: webURL, threadID: FixtureData.threadID)?
          .kind, .unavailable, value)
    }
  }
  func testAccountConfirmationValidatesExactTargetAndRequiresCallback() throws {
    let path = "/connectors/accounts/\(FixtureData.accountID)/member-approval"
    let valid =
      path
      + "?kind=custom&customConnectorId=\(FixtureData.customID)&threadId=\(FixtureData.threadID)&requestId=\(FixtureData.attemptID)&callbackPrompt=Continue"
    let approval = try XCTUnwrap(
      ChatConnectorAction.parse(valid, webURL: webURL, threadID: FixtureData.threadID))
    XCTAssertTrue(approval.isMemberApproval)
    XCTAssertEqual(approval.threadID, FixtureData.threadID)
    XCTAssertEqual(
      approval.kind,
      .memberApproval(
        target: .custom(FixtureData.customID), connectionID: FixtureData.accountID,
        requestID: FixtureData.attemptID))
    for suffix in [
      "?kind=builtin&connectorSlug=slack",
      "?kind=custom&customConnectorId=\(FixtureData.customID)&connectorSlug=slack&threadId=\(FixtureData.threadID)&requestId=\(FixtureData.attemptID)&callbackPrompt=Continue"
    ] {
      XCTAssertEqual(
        ChatConnectorAction.parse(
          path + suffix, webURL: webURL,
          threadID: FixtureData.threadID)?.kind,
        .unavailable)
    }
  }
  func testOldChatApprovalCannotRequestMemberAccess() throws {
    let link =
      "/connectors/accounts/\(FixtureData.accountID)/select?kind=builtin&connectorSlug=slack&threadId=\(FixtureData.threadID)&callbackPrompt=Continue"
    let legacy = try XCTUnwrap(
      ChatConnectorAction.parse(link, webURL: webURL, threadID: FixtureData.threadID))
    XCTAssertEqual(legacy.kind, .unavailable)
    XCTAssertFalse(legacy.isMemberApproval)
  }

  func testWrongAccountIdentityNeverGrantsReadiness() async throws {
    for body in [
      FixtureData.account(id: FixtureData.siblingID),
      FixtureData.account().replacingOccurrences(of: "slack", with: "github")
    ] {
      let fixture = ChatHTTPFixture.api { request in
        guard
          FixtureData.matchesBuiltinRead(
            request, path: "/api/connector-accounts/\(FixtureData.accountID)", slug: "slack")
        else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(body: body)
      }
      do {
        _ = try await ChatConnectorService(client: fixture.client).account(
          id: FixtureData.accountID, target: .builtin("slack"))
        XCTFail("Expected account identity rejection")
      } catch APIClientError.invalidResponse {}
    }
  }
  func testMalformedAccountInventoryCannotBecomeAnAddIntent() async throws {
    let responses = [
      "{\"connections\":[],\"nextCursor\":null}",
      "{\"connections\":[],\"defaultConnection\":null}"
    ]
    for body in responses {
      let fixture = ChatHTTPFixture.api { request in
        if request.url?.path == "/api/connector-accounts/connections" {
          return ChatHTTPResponse(body: body)
        }
        return try XCTUnwrap(FixtureData.response(request))
      }
      do {
        _ = try await ChatConnectorService(client: fixture.client).status(action())
        XCTFail("Expected incomplete account inventory rejection")
      } catch APIClientError.incompatibleData {}
    }
  }
  func testAccountPageRejectsForeignTargetsAndMalformedDefaultIdentity() async throws {
    let responses = [
      "{\"connections\":[],\"nextCursor\":null,\"defaultConnection\":\(FixtureData.account(custom: true))}",
      "{\"connections\":[],\"nextCursor\":null,\"defaultConnection\":\(FixtureData.account(id: "not-an-id"))}",
      "{\"connections\":[\(FixtureData.account(custom: true))],\"nextCursor\":null,\"defaultConnection\":null}"
    ]
    for body in responses {
      let fixture = ChatHTTPFixture.api { request in
        if request.url?.path == "/api/connector-accounts/connections" {
          return ChatHTTPResponse(body: body)
        }
        return try XCTUnwrap(FixtureData.response(request))
      }
      do {
        _ = try await ChatConnectorService(client: fixture.client).status(action())
        XCTFail("Expected account inventory identity rejection")
      } catch APIClientError.invalidResponse {}
    }
  }
  func testMismatchedThreadRejectsAnOldActionBeforeConnectorReads() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET",
        request.url?.path == "/api/chat-threads/\(FixtureData.threadID)/metadata"
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: FixtureData.metadata.replacingOccurrences(
          of: FixtureData.threadID, with: FixtureData.siblingID))
    }
    let status = try await ChatConnectorService(client: fixture.client).status(action())
    XCTAssertNil(status)
  }
  func testOAuthCompletionAndOperationReceiptDoNotBorrowDefaultIdentity() async throws {
    let fixture = ChatHTTPFixture.api { request in
      XCTAssertEqual(
        request.url!.path, "/api/connector-accounts/oauth-completions/\(FixtureData.attemptID)")
      XCTAssertEqual(connectorQuery("kind", in: request), "custom")
      XCTAssertEqual(connectorQuery("customConnectorId", in: request), FixtureData.customID)
      return ChatHTTPResponse(status: 404, body: "{\"error\":{\"message\":\"Pending\"}}")
    }
    let result = try await ChatConnectorService(client: fixture.client).oauthCompletion(
      attemptID: FixtureData.attemptID, target: .custom(FixtureData.customID))
    XCTAssertNil(result)
    for body in [
      "{}", "{\"connectionId\":\"not-an-id\"}"
    ] {
      let receipt = try JSONDecoder().decode(ChatConnectorReceipt.self, from: Data(body.utf8))
      XCTAssertThrowsError(try receipt.operatedID)
    }
  }
}

private func connectorQuery(_ name: String, in request: URLRequest) -> String? {
  let items = request.url.flatMap {
    URLComponents(url: $0, resolvingAgainstBaseURL: false)
  }?.queryItems
  return items?.first { $0.name == name }?.value
}
