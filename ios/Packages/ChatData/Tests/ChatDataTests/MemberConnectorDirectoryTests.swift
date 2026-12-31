import ChatData
import ChatDataTestSupport
import Foundation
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
    let bootstrap = try await directory.open(api).refreshConnectorDirectory()
    XCTAssertFalse(bootstrap)
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let restored = try await access.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(restored.map(\.enabled), [true, false])
    let rules = try await access.permissions(slug: "gitlab")
    XCTAssertEqual(rules.grants.map(\.action), [.deny])
    let changed = try await access.refreshDirectory()
    XCTAssertTrue(changed)
    let reopened = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let remaining = try await reopened.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(remaining.map(\.connectionId), ["personal"])
    let updated = try await reopened.permissions(slug: "gitlab")
    XCTAssertTrue(updated.grants.isEmpty)
  }

  func testLocalOverviewUsesOnlyCustomIdentitiesAndInspectsTheSavedDefault() async throws {
    let directory = CacheTestDirectory(owner: self)
    let accountID = "a0000000-0000-4000-a000-000000000001"
    let api = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/connector-sync" {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":9,"reset":true,"upserts":[
              {"id":"\(accountID)","connectorSlug":"gitlab","displayName":"Work","isDefault":true,
               "chatAccessAllowed":true,"chatAccessExpiresAt":"2020-01-01T00:00:00Z","createdAt":"2026-01-01"}
            ],"deletes":[]},"permissions":{"throughSeq":0,"reset":true,"upserts":[],"deletes":[]}}
            """)
      }
      if request.url?.path == "/api/connector-account-access" {
        try request.require(
          "GET", "/api/connector-account-access", query: ["directorySlugs": "gitlab"])
        return .init(
          body: """
            [{"target":{"kind":"builtin","connectorSlug":"gitlab"},"label":"GitLab","hasPermissions":true,"accounts":[]},
             {"target":{"kind":"custom","customConnectorId":"relay"},"label":"Relay","hasPermissions":false,
              "accounts":[{"connectionId":"online","displayName":"Shared","enabled":true}]}]
            """)
      }
      try request.require(
        "POST", "/api/connector-accounts/inspect", query: ["includeSetup": "true"])
      return .init(
        body: """
          {"results":[{"kind":"available","connectionId":"\(accountID)","target":{"kind":"builtin","connectorSlug":"gitlab"},
           "authMethod":"oauth","connectionStatus":"connected","setup":{"scopeMismatch":true}}]}
          """)
    }
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let overview = try await access.connectors()
    XCTAssertEqual(overview.map(\.label), ["GitLab", "Relay"])
    XCTAssertEqual(overview.first?.access.accounts.first?.displayName, "Work")
    XCTAssertEqual(overview.first?.access.available, false)
    XCTAssertEqual(overview.last?.access.accounts.first?.connectionId, "online")
    let page = try await access.accounts(target: .builtin("gitlab"))
    XCTAssertEqual(page.defaultConnection?.id, accountID)
    XCTAssertEqual(page.defaultConnection?.ready, false)
  }

  func testCardDisplaysSavedGrantsButConfirmationReadsCurrentRules() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/connector-sync" {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":1,"reset":true,"deletes":[],"upserts":[
              {"id":"one","connectorSlug":"gitlab","isDefault":true,"chatAccessAllowed":true,"createdAt":"2026-01-01"}]},
            "permissions":{"throughSeq":3,"reset":true,"deletes":[],"upserts":[
              {"id":"active","connectorSlug":"gitlab","permission":"read","action":"allow"},
              {"id":"old","connectorSlug":"gitlab","permission":"write","action":"allow","expiresAt":"2020-01-01T00:00:00Z"}]}}
            """)
      }
      if request.url?.path == "/api/connector-catalog/gitlab/permissions" {
        return .init(
          body: """
            {"permissions":{"connectorSlug":"gitlab","label":"GitLab","permissions":[{"name":"read"},{"name":"write"}],
             "defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"deny"}}}
            """)
      }
      try request.require(
        "GET", "/api/connector-permissions", query: ["kind": "builtin", "connectorSlug": "gitlab"])
      return .init(body: #"{"target":{"kind":"builtin","connectorSlug":"gitlab"},"grants":[]}"#)
    }
    let link = try XCTUnwrap(
      URL(
        string:
          "https://app.example.invalid/connectors/permissions?connectorSlug=gitlab&permission=read"
          + "&userId=\(ChatHTTPFixture.userID)&orgId=\(ChatHTTPFixture.workspaceID)"))
    let action = try XCTUnwrap(ChatPermissionAction(url: link, threadID: UUID().uuidString))
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let permissions = ChatPermissions(client: api.client)
    let display = try await permissions.load(action, forDisplay: access)
    XCTAssertTrue(display.fromDirectory)
    XCTAssertEqual(display.grants.map(\.permission), ["read"])
    let live = try await permissions.load(action)
    XCTAssertFalse(live.fromDirectory)
    XCTAssertTrue(live.grants.isEmpty)
  }
}
