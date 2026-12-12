import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

final class ChatPermissionTests: XCTestCase {
  func testTrustedOriginsAndCallbackValidationCannotPromoteForeignClaims() throws {
    let webURL = URL(string: "https://app.okou.ai")!
    let relative = PermissionHTTPFixture.actionURL()
    let unsupported = relative.replacingOccurrences(
      of: "/connectors/permissions", with: "/connectors/unsupported")
    XCTAssertNil(ChatPermissionAction.trustedURL(unsupported, webURL: webURL))
    for prefix in [
      "", "https://app.okou.ai", "https://api.okou.ai", "https://dev-platform.vm7.ai"
    ] {
      let trusted = try XCTUnwrap(
        ChatPermissionAction.trustedURL(prefix + relative, webURL: webURL))
      let action = try XCTUnwrap(
        ChatPermissionAction(url: trusted, threadID: PermissionHTTPFixture.threadID))
      XCTAssertEqual(action.permission, "mail.send")
    }
    for prefix in [
      "https://evil.invalid", "https://app.okou.ai.evil.invalid",
      "https://app.okou.ai@evil.invalid", "https://files.vm7.ai"
    ] {
      XCTAssertNil(ChatPermissionAction.trustedURL(prefix + relative, webURL: webURL))
    }
    for suffix in [
      "&threadId=\(PermissionHTTPFixture.threadID)", "&callbackPrompt=Continue",
      "&callbackPrompt=%20&threadId=\(PermissionHTTPFixture.threadID)", "&permission=another",
      "&orgId=another", "&userId=another", "&callbackPrompt", "&threadId"
    ] {
      let source = PermissionHTTPFixture.actionURL(callback: false) + suffix
      let url = try XCTUnwrap(ChatPermissionAction.trustedURL(source, webURL: webURL))
      XCTAssertNil(
        ChatPermissionAction(
          url: url, threadID: PermissionHTTPFixture.threadID
        ))
    }
  }

  func testPermissionPatchCarriesOnlyReviewedGrantsAndNeverExtendsADenial() async throws {
    for duration in ChatPermissionAction.Duration.allCases {
      for allow in [false, true] {
        let fixture = PermissionHTTPFixture()
        let service = ChatPermissions(client: fixture.http.client)
        let action = try action(allow ? "allow" : "deny")
        let reviewed = try await service.load(action)
        let receipt = try await service.apply(action, duration: duration, reviewing: reviewed)
        _ = try await service.apply(action, duration: .day, reviewing: receipt)
        let saved = try await service.load(action)
        XCTAssertEqual(saved.metadata?.label, "Gmail")
        XCTAssertEqual(receipt.grants, saved.grants)
        let rule = try XCTUnwrap(saved.grants.first)
        XCTAssertEqual(rule.action, allow ? .allow : .deny)
        if !allow { XCTAssertNil(rule.expiresAt) }

        let writes = fixture.state.withLock { $0.requests.filter { $0.httpMethod != "GET" } }
        XCTAssertEqual(writes.map(\.httpMethod), ["PUT"])
        let request = try XCTUnwrap(writes.first)
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Type"), "iOS")
        XCTAssertEqual(request.url?.path, "/api/connector-permissions")
        let patch = try body(request)
        XCTAssertEqual(
          patch["target"] as? [String: String], ["kind": "builtin", "connectorSlug": "gmail"])
        XCTAssertEqual(patch["mode"] as? String, "patch")
        var expected = ["permission": "mail.send", "action": allow ? "allow" : "deny"]
        if allow { expected["expiresIn"] = duration.rawValue }
        XCTAssertEqual(patch["grants"] as? [[String: String]], [expected])
      }
    }
  }

  func testOnlyTheAddressedMemberCanReviewOrConfirmAnOrdinaryRequest() async throws {
    let fixture = PermissionHTTPFixture()
    let service = ChatPermissions(client: fixture.http.client)
    let origin = fixture.http.baseURL
    let link = PermissionHTTPFixture.actionURL(callback: false)
    func parsed(_ link: String) throws -> ChatPermissionAction {
      let url = try XCTUnwrap(ChatPermissionAction.trustedURL(link, webURL: origin))
      return try XCTUnwrap(ChatPermissionAction(url: url, threadID: PermissionHTTPFixture.threadID))
    }
    let own = try parsed(link)
    let reviewed = try await service.load(own)
    let authorizedReads = fixture.state.withLock { $0.requests }
    for other in [
      link.replacingOccurrences(of: ChatHTTPFixture.workspaceID, with: "org_other"),
      link.replacingOccurrences(of: ChatHTTPFixture.userID, with: "user_other")
    ] {
      let foreign = try parsed(other)
      do {
        _ = try await service.load(foreign)
        XCTFail("A different member cannot review the request")
      } catch ChatError.invalidContract {}
      do {
        _ = try await service.apply(foreign, duration: .hour, reviewing: reviewed)
        XCTFail("A previous review cannot authorize a different member")
      } catch ChatError.invalidContract {}
    }
    XCTAssertEqual(fixture.state.withLock { $0.requests }, authorizedReads)
    _ = try await service.apply(own, duration: .hour, reviewing: reviewed)
    XCTAssertFalse(
      fixture.state.withLock {
        $0.requests.contains { $0.url!.path.hasPrefix("/api/chat-threads/") }
      })
  }

  func testMissingMetadataOrMismatchedThreadCannotWrite() async throws {
    for missingMetadata in [false, true] {
      var state = PermissionHTTPFixture.State()
      state.missingMetadata = missingMetadata

      let fixture = PermissionHTTPFixture(initial: state)
      let service = ChatPermissions(client: fixture.http.client)
      let action = try action()
      let reviewed = try await service.load(action)
      if !missingMetadata { fixture.state.withLock { $0.metadataThreadID = UUID().uuidString } }
      do {
        _ = try await service.apply(action, duration: .hour, reviewing: reviewed)
        XCTFail("Invalid requests must not apply permissions")
      } catch ChatError.invalidContract {}
      XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
    }
  }

  func testExpiredGrantsDoNotOverrideMetadataAndUnknownEndpointUsesItsPolicy() async throws {
    var state = PermissionHTTPFixture.State()
    state.grants = PermissionHTTPFixture.grant(expiration: "2020-01-01T00:00:00Z")
    let fixture = PermissionHTTPFixture(initial: state)
    let snapshot = try await ChatPermissions(client: fixture.http.client).load(try action())
    let metadata = try XCTUnwrap(snapshot.metadata)
    XCTAssertEqual(metadata.policy(for: "mail.send", grants: snapshot.grants, at: .now), .ask)
    XCTAssertTrue(metadata.contains("__unknown__"))
    XCTAssertFalse(metadata.contains("removed.permission"))
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
    XCTAssertEqual(metadata.policy(for: "__unknown__", grants: snapshot.grants, at: .now), .ask)
  }

  func testDescriptorRejectsMismatchedContextAndPreservesLegacyRefAndDeny() throws {
    let source = PermissionHTTPFixture.actionURL(action: "deny").replacingOccurrences(
      of: "connectorSlug=", with: "ref="
    ).replacingOccurrences(of: "Continue%20after%20permission", with: "Continue+after%2Bpermission")
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let url = try XCTUnwrap(ChatPermissionAction.trustedURL(source, webURL: origin))
    let parsed = try XCTUnwrap(
      ChatPermissionAction(
        url: url, threadID: PermissionHTTPFixture.threadID))
    XCTAssertEqual(parsed.action, .deny)
    XCTAssertEqual(parsed.connectorSlug, "gmail")
    XCTAssertEqual(parsed.callbackPrompt, "Continue after+permission")
    XCTAssertEqual(
      parsed.member,
      WorkspaceMemberID(userID: ChatHTTPFixture.userID, workspaceID: ChatHTTPFixture.workspaceID))
    XCTAssertNil(
      ChatPermissionAction(url: url, threadID: UUID().uuidString))
  }

  private func action(_ value: String = "allow") throws -> ChatPermissionAction {
    let url = try XCTUnwrap(
      URL(
        string: PermissionHTTPFixture.actionURL(action: value),
        relativeTo: URL(string: "https://app.okou.ai")!))
    return try XCTUnwrap(
      ChatPermissionAction(
        url: url, threadID: PermissionHTTPFixture.threadID))
  }

  private func body(_ request: URLRequest) throws -> [String: Any] {
    try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(request.httpBody)) as? [String: Any])
  }
}
