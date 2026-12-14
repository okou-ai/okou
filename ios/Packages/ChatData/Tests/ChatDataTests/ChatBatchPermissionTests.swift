import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import ChatData

final class ChatBatchPermissionTests: XCTestCase {
  private typealias FixtureData = PermissionBatchHTTPFixture

  func testForeignMalformedAndMismatchedBatchLinksCannotBecomeActions() throws {
    let accepted = try action()
    XCTAssertEqual(accepted.threadID, FixtureData.threadID)
    let valid = FixtureData.actionURL()
    let rejected = [
      "https://evil.invalid" + valid,
      valid.replacingOccurrences(
        of: "/connectors/permissions", with: "/connectors/unsupported"),
      "https://app.okou.ai.evil.invalid" + valid,
      "https://user@app.okou.ai" + valid,
      valid + "#extra", valid + "&action=allow", valid + "&ref=gmail",
      valid + "&expiresIn=invalid", valid + "&expiresIn", valid + "&extra=%FF",
      valid.replacingOccurrences(of: "action=allow", with: "action=deny"),
      valid.replacingOccurrences(of: "orgId=", with: "unrecognized="),
      valid.replacingOccurrences(of: ChatHTTPFixture.userID, with: "%20"),
      valid + "&userId=another",
      valid.replacingOccurrences(of: FixtureData.threadID, with: UUID().uuidString),
      valid.replacingOccurrences(of: "callbackPrompt=", with: "unexpected="),
      " " + valid, valid + "\n"
    ]
    for value in rejected {
      XCTAssertNil(
        ChatPermissionBatchAction(
          value: value, webURL: URL(string: "https://app.okou.ai")!,
          threadID: FixtureData.threadID), value)
    }
  }

  func testBatchApplyUsesWriteReceiptsAndPreservesGrantsMadeAfterReview() async throws {
    var state = FixtureData.State()
    let originalExpiry = "2098-01-01T00:00:00Z"
    state.failReadbackAfterWrite = true
    let fixture = fixture(state)
    let service = ChatBatchPermissions(client: fixture.http.client)
    let action = try action()
    let reviewed = try await service.load(action)
    fixture.state.withLock { $0.grants = [FixtureData.Grant(expiresAt: originalExpiry)] }
    let result = try await service.apply(action, duration: .week, reviewing: reviewed)
    XCTAssertTrue(result.allAllowed)
    XCTAssertEqual(result.allowedCount, 4)
    XCTAssertEqual(
      result.groups.first?.grant(for: action.items[0])?.expiresAt?.formatted(.iso8601),
      originalExpiry)
    let requests = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } }
    XCTAssertEqual(requests.count, 2)
    XCTAssertTrue(requests.allSatisfy { $0.url?.path == "/api/connector-permissions" })
    let bodies = try requests.map {
      try JSONSerialization.jsonObject(with: chatRequestBody($0)) as! [String: Any]
    }
    let targets = bodies.map { $0["target"] as? [String: String] }
    XCTAssertEqual(
      targets,
      [
        ["kind": "builtin", "connectorSlug": "gmail"],
        ["kind": "builtin", "connectorSlug": "google-drive"]
      ])
    let grants = bodies.flatMap { $0["grants"] as! [[String: String]] }
    XCTAssertEqual(grants.count, 3)
    XCTAssertTrue(grants.allSatisfy { $0["action"] == "allow" && $0["expiresIn"] == "7d" })
    for request in requests {
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Type"), "iOS")
      XCTAssertEqual(
        request.value(forHTTPHeaderField: "Authorization"), "Bearer local-test-session")
    }
    fixture.state.withLock { $0.grantReadStatus = 200 }
    let saved = try await service.load(action)
    XCTAssertTrue(saved.allAllowed)
    XCTAssertEqual(
      saved.groups.first?.grant(for: action.items[0])?.expiresAt?.formatted(.iso8601),
      originalExpiry)
    _ = try await service.apply(action, duration: .always, reviewing: saved)
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 2)
  }

  func testBatchOwnerMustMatchBeforeReviewAndAgainAtConfirmation() async throws {
    let fixture = fixture()
    let service = ChatBatchPermissions(client: fixture.http.client)
    let own = try action()
    let reviewed = try await service.load(own)
    let reads = fixture.state.withLock { $0.requests }
    for id in [ChatHTTPFixture.workspaceID, ChatHTTPFixture.userID] {
      let other = try action(
        FixtureData.actionURL().replacingOccurrences(of: id, with: id + "_other"))
      do {
        _ = try await service.load(other)
        XCTFail("A foreign batch cannot be reviewed")
      } catch ChatError.invalidContract {}
      do {
        _ = try await service.apply(other, duration: .hour, reviewing: reviewed)
        XCTFail("A foreign batch cannot be confirmed")
      } catch ChatError.invalidContract {}
    }
    XCTAssertEqual(fixture.state.withLock { $0.requests }, reads)
    fixture.state.withLock { $0.metadataThreadID = UUID().uuidString }
    do {
      _ = try await service.apply(own, duration: .hour, reviewing: reviewed)
      XCTFail("An old review cannot grant access after the chat changes")
    } catch ChatError.invalidContract {}
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testAMissingConnectorBlocksTheWholeBatchBeforeTheFirstWrite() async throws {
    var state = FixtureData.State()
    state.metadataStatus["google-drive"] = 404
    let server = fixture(state)
    let service = ChatBatchPermissions(client: server.http.client)
    let batch = try action()
    let reviewed = try await service.load(batch)
    do {
      _ = try await service.apply(batch, duration: .hour, reviewing: reviewed)
      XCTFail("A missing connector must not leave a partial grant")
    } catch ChatError.invalidContract {}
    XCTAssertTrue(server.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  private func fixture(_ state: FixtureData.State = .init()) -> FixtureData {
    FixtureData(initial: state, onUnhandledRequest: { XCTFail($0) })
  }

  private func action(_ source: String = FixtureData.actionURL()) throws
    -> ChatPermissionBatchAction
  {
    try XCTUnwrap(
      ChatPermissionBatchAction(
        value: source, webURL: URL(string: "https://app.okou.ai")!,
        threadID: FixtureData.threadID))
  }
}
