import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import ChatData

final class ChatConnectorManagementTests: XCTestCase {
  private typealias Fixture = ConnectorHTTPFixtures

  func testInspectionRejectsAnAccountReturnedForAnotherConnector() async throws {
    let fixture = managementFixture(slug: "gmail")
    let service = ChatComposerAccess(client: fixture.client)
    let entries = try await service.managedConnectorOverview()
    XCTAssertEqual(entries.map(\.target), [.builtin("slack")])
    do {
      _ = try await service.reconnectAccountIDs(for: entries)
      XCTFail("A mismatched inspection was accepted")
    } catch let error as APIClientError {
      guard case .invalidResponse = error else { return XCTFail("Unexpected error: \(error)") }
    }
  }

  func testRenameResetAndDisconnectUseExactAccountTargetAndImpact() async throws {
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        requests.withLock { $0.append(request) }
      },
      handler: { request in
        var request = request
        request.httpBody = chatRequestBody(request)
        switch (request.httpMethod, request.url?.path) {
        case ("PATCH", "/api/connector-accounts/\(Fixture.accountID)"):
          return ChatHTTPResponse(body: Fixture.account())
        case ("GET", "/api/connector-accounts/\(Fixture.accountID)/deletion-impact"):
          return ChatHTTPResponse(
            body: """
              {"connectionId":"\(Fixture.accountID)","explicitSelectionCount":3,"hasSibling":true}
              """)
        case ("DELETE", "/api/connector-accounts/\(Fixture.accountID)"):
          return ChatHTTPResponse(body: "{\"deletedConnectionId\":\"\(Fixture.accountID)\"}")
        default: throw URLError(.unsupportedURL)
        }
      })
    let service = ChatComposerAccess(client: fixture.client)
    try await service.renameAccount(
      target: .builtin("slack"), connectionID: Fixture.accountID,
      displayName: nil)
    let impact = try await service.deletionImpact(
      target: .builtin("slack"),
      connectionID: Fixture.accountID)
    XCTAssertEqual(impact.explicitSelectionCount, 3)
    try await service.disconnectAccount(target: .builtin("slack"), connectionID: Fixture.accountID)
    let saved = requests.withLock { $0 }
    let rename = try JSONSerialization.jsonObject(with: chatRequestBody(saved[0])) as? [String: Any]
    XCTAssertTrue(rename?["displayName"] is NSNull)
    let deletion =
      try JSONSerialization.jsonObject(with: chatRequestBody(saved[2])) as? [String: Any]
    let target = deletion?["target"] as? [String: String]
    XCTAssertEqual(target, ["kind": "builtin", "connectorSlug": "slack"])
  }

  private func managementFixture(kind: String = "available", slug: String = "slack")
    -> ChatHTTPFixture
  {
    ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/connector-account-access" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: Fixture.managedOverview)
      case "/api/connector-accounts/inspect" where request.httpMethod == "POST":
        try Fixture.validateManagedInspection(request)
        return ChatHTTPResponse(body: Fixture.managedInspection(kind: kind, slug: slug))
      default: throw URLError(.unsupportedURL)
      }
    }
  }
}
