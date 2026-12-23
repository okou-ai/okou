import ChatDataTestSupport
import Foundation
import XCTest

@testable import ChatData

private typealias FixtureData = ConnectorHTTPFixtures

@MainActor
final class ChatConnectorInputTests: XCTestCase {
  func testStripeStartsWithTheAppCallbackAndAddIntent() async throws {
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/connector-catalog/stripe" where request.httpMethod == "GET":
        return ChatHTTPResponse(
          body: FixtureData.catalog(grantKind: "auth-code", slug: "stripe"))
      case "/api/connectors/stripe/oauth/start" where request.httpMethod == "POST":
        XCTAssertEqual(request.httpMethod, "POST")
        let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSDictionary
        XCTAssertEqual(
          body,
          [
            "account": ["intent": "add"], "authMethod": "oauth", "callbackTarget": "app",
            "nativeCallback": "ios-https"
          ])
        return ChatHTTPResponse(
          body: """
            {"oauthAttemptId":"\(FixtureData.attemptID)","authorizationUrl":"https://provider.example.invalid/authorize"}
            """)
      default: return try XCTUnwrap(FixtureData.response(request))
      }
    }
    let service = ChatConnectorService(client: fixture.client)
    let loaded = try await service.status(
      .configuration(
        target: .builtin("stripe"), threadID: FixtureData.threadID))
    let status = try XCTUnwrap(loaded)
    let receipt = try await service.start(
      status: status, method: status.builtin?.authMethods.first, values: [:], options: [:])
    XCTAssertEqual(receipt.oauthAttemptId, FixtureData.attemptID)
    XCTAssertNil(receipt.nativeCallbackUrl)
  }

  func testCustomReconnectSendsOnlyEditedFieldsAndPreservesVariableSpaces() async throws {
    let fields = """
      [{"key":"saved","label":"Saved key","kind":"secret","required":true},
       {"key":"name","label":"Name","kind":"variable","required":true},
       {"key":"blank","label":"Optional","kind":"secret","required":false}]
      """
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/custom-connectors/\(FixtureData.customID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(
          body: FixtureData.custom(mode: "manual", fieldsJSON: fields))
      case "/api/connector-accounts/\(FixtureData.accountID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(
          body: FixtureData.account(
            custom: true, connected: false, missingRequiredFieldsJSON: #"["name"]"#))
      case "/api/custom-connectors/\(FixtureData.customID)/values" where request.httpMethod == "PUT":
        XCTAssertEqual(request.httpMethod, "PUT")
        let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSDictionary
        XCTAssertEqual(
          body,
          [
            "account": ["intent": "reconnect", "connectionId": FixtureData.accountID],
            "values": [["key": "name", "kind": "variable", "value": "Desk One"]]
          ])
        return ChatHTTPResponse(
          body: FixtureData.custom(
            mode: "manual", fieldsJSON: fields, connectionID: FixtureData.accountID))
      default: return try XCTUnwrap(FixtureData.response(request))
      }
    }
    let service = ChatConnectorService(client: fixture.client)
    let loaded = try await service.status(
      .configuration(
        target: .custom(FixtureData.customID),
        threadID: FixtureData.threadID, connectionID: FixtureData.accountID))
    let status = try XCTUnwrap(loaded)
    let custom = try XCTUnwrap(status.custom)
    XCTAssertFalse(custom.canSubmit(values: ["name": "\u{FEFF} "], account: status.account))
    let edits = ["name": "\u{FEFF}Desk One\t", "blank": "\n", "undeclared": "unused"]
    XCTAssertFalse(custom.canSubmit(values: edits, account: nil))
    let receipt = try await service.start(status: status, method: nil, values: edits, options: [:])
    XCTAssertEqual(try receipt.operatedID, FixtureData.accountID)
  }

  func testCustomConnectTrimsEdgesAndPreservesInternalSpacesInSecrets() async throws {
    let connectorDetails = """
      "id":"\(FixtureData.customID)","slug":"_internal","displayName":"Internal service",
      "kind":"http","authMode":"manual","prefixTemplates":["https://internal.example.invalid/"],
      "fields":[{"key":"secret","label":"Secret","kind":"secret","required":true},
                {"key":"blank","label":"Optional","kind":"secret","required":false}],
      "headerInjections":[{"name":"Authorization","valueTemplate":"{{secrets.secret}}"}],
      "queryInjections":[],"permissionBundleRef":null,"storageVersion":1,
      "createdAt":"2026-10-21T00:00:00Z","updatedAt":"2026-10-21T00:00:00Z"
      """
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/custom-connectors/\(FixtureData.customID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\(connectorDetails)}")
      case "/api/custom-connectors/\(FixtureData.customID)/values" where request.httpMethod == "PUT":
        XCTAssertEqual(request.httpMethod, "PUT")
        let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSDictionary
        XCTAssertEqual(
          body,
          [
            "account": ["intent": "add"],
            "values": [["key": "secret", "kind": "secret", "value": "Bearer tok-123"]]
          ])
        return ChatHTTPResponse(
          body: "{\(connectorDetails),\"connectionId\":\"\(FixtureData.accountID)\"}")
      default: return try XCTUnwrap(FixtureData.response(request))
      }
    }
    let service = ChatConnectorService(client: fixture.client)
    let loaded = try await service.status(
      .configuration(target: .custom(FixtureData.customID), threadID: FixtureData.threadID))
    let status = try XCTUnwrap(loaded)
    let custom = try XCTUnwrap(status.custom)
    XCTAssertFalse(custom.canSubmit(values: ["secret": "\u{FEFF} \n "], account: nil))
    let values = ["secret": "\u{FEFF} Bearer tok-123 \t\n", "blank": "   "]
    XCTAssertTrue(custom.canSubmit(values: values, account: nil))
    let receipt = try await service.start(status: status, method: nil, values: values, options: [:])
    XCTAssertEqual(try receipt.operatedID, FixtureData.accountID)
  }
}
