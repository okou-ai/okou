import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class MemberConnectorDirectoryTests: XCTestCase {
  func testRestoresTwoAccountsAndThenAppliesADeletionAndPermissionReset() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.path == "/api/connector-catalog/gitlab/permissions" {
        return .init(
          body: """
            {"permissions":{"connectorSlug":"gitlab","label":"GitLab","permissions":[{"name":"read"}],
            "defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}
            """)
      }
      if request.url?.query == nil {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)",
            "accounts":{"throughSeq":2,"reset":true,"upserts":[
              {"id":"work","connectorSlug":"gitlab","isDefault":true,"chatAccessAllowed":true,"createdAt":"2026-01-01"},
              {"id":"personal","connectorSlug":"gitlab","isDefault":false,"chatAccessAllowed":false,"createdAt":"2026-01-02"}
            ],"deletes":[]},"permissions":{"throughSeq":1,"reset":true,"deletes":[],
            "upserts":[{"id":"grant","connectorSlug":"gitlab","permission":"read","action":"deny"}]}}
            """)
      }
      try request.require(
        "GET", "/api/connector-sync", query: ["accountsSince": "2", "permissionsSince": "1"])
      return .init(
        body: """
          {"userId":"\(owner)","orgId":"\(workspace)",
          "accounts":{"throughSeq":3,"reset":false,"upserts":[],"deletes":["work"]},
          "permissions":{"throughSeq":5,"reset":true,"upserts":[],"deletes":[]}}
          """)
    }
    try await directory.open(api).refreshConnectorDirectory()
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let restored = try await access.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(restored.map(\.enabled), [true, false])
    let rules = try await access.permissions(slug: "gitlab")
    XCTAssertEqual(rules.grants.map(\.action), [.deny])
    try await access.refreshDirectory()
    let reopened = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let remaining = try await reopened.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(remaining.map(\.connectionId), ["personal"])
    let updated = try await reopened.permissions(slug: "gitlab")
    XCTAssertTrue(updated.grants.isEmpty)
  }
}
