import ChatDataTestSupport
import ChatDomain
import CryptoKit
import Foundation
import XCTest

@testable import ChatData

@MainActor
final class ConnectorAuthorizationTests: XCTestCase {
  func testBrowserStartRegistersOnlyTheDigestAndCompletesWithTheMatchingProof() async throws {
    let attempt = UUID().uuidString.lowercased()
    let trace = RequestEvidence()
    let api = trace.server { request in
      if request.url?.path == "/api/connectors/github/oauth/start" {
        try request.require("POST", "/api/connectors/github/oauth/start")
        return .init(
          body: """
            {"authorizationUrl":"https://example.org/authorize","oauthAttemptId":"\(attempt)"}
            """)
      }
      try request.require("POST", "/api/connector-oauth/complete")
      return .init(body: #"{"status":"success","username":null}"#)
    }
    let service = ChatConnectorService(client: api.client)
    let method = ChatConnectorMethod(
      id: "oauth", label: "OAuth", description: nil, grantKind: "auth-code", manualFields: [],
      startOptions: [])
    let github = ChatBuiltinConnector(
      slug: "github", label: "GitHub", description: "", authMethods: [method], connectNotice: nil)
    let status = ChatConnectorStatus(
      target: .builtin("github"), builtin: github, custom: nil, account: nil,
      memberAccessAllowed: true)
    let proof = ChatConnectorProof()
    let receipt = try await service.start(
      status: status, method: method, values: [:], options: [:], proof: proof)
    XCTAssertEqual(receipt.oauthAttemptId, attempt)
    XCTAssertNil(receipt.connectionId)
    let start = try trace.single().fields()
    XCTAssertEqual(start["completion"]?["mode"]?.string, "native")
    XCTAssertNil(start["proof"])
    let ticket = String(repeating: "t", count: 43)
    try await service.completeProviderAuthorization(
      attemptID: attempt, proof: proof, result: .browser(ticket: ticket))
    let finished = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(finished["attemptId"]?.string, attempt)
    XCTAssertEqual(finished["kind"]?.string, "return")
    XCTAssertEqual(finished["ticket"]?.string, ticket)
    let value = try XCTUnwrap(finished["proof"]?.string)
    XCTAssertEqual(value.count, 43)
    let digest = SHA256.hash(data: Data(value.utf8)).map { String(format: "%02x", $0) }.joined()
    XCTAssertEqual(start["completion"]?["proofHash"]?.string, digest)
    XCTAssertNotEqual(ChatConnectorProof().binding["proofHash"], digest)
  }

  func testSDKCancellationIsNeverAReceipt() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      try request.require("POST", "/api/connector-oauth/complete")
      return .init(body: #"{"status":"error","message":"Cancelled"}"#)
    }
    let service = ChatConnectorService(client: api.client)
    do {
      try await service.completeProviderAuthorization(
        attemptID: UUID().uuidString.lowercased(), proof: ChatConnectorProof(),
        result: .sdk(parameters: ["state": "state", "error": "access_denied"]))
      XCTFail("Expected cancellation")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 400)
    }
    let body = try trace.single().fields()
    XCTAssertEqual(body["kind"]?.string, "sdk")
    XCTAssertEqual(body["query"]?["error"]?.string, "access_denied")
    XCTAssertNil(body["ticket"])
  }
}
