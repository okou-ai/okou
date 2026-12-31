import ChatData
import ChatDataTestSupport
import ChatDomain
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

  func testRevokedAccessRemovesBothCursorsAndSavedAccountsBeforeReopening() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      if request.url?.query != nil {
        try request.require(
          "GET", "/api/connector-sync", query: ["accountsSince": "7", "permissionsSince": "2"])
        return .init(status: 403, errorCode: "FORBIDDEN", message: "Access revoked")
      }
      try request.require("GET", "/api/connector-sync")
      return .init(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "accounts":{"throughSeq":7,"reset":true,"deletes":[],"upserts":[
            {"id":"work","connectorSlug":"gitlab","isDefault":true,"chatAccessAllowed":true,"createdAt":"2026-01-01"}]},
          "permissions":{"throughSeq":2,"reset":true,"deletes":[],"upserts":[
            {"id":"one","connectorSlug":"gitlab","permission":"read","action":"allow"}]}}
          """)
    }
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let original = try await access.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(original.map(\.connectionId), ["work"])
    do {
      try await access.refreshDirectory()
      XCTFail("Refresh must surface the loss of access")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 403) }

    let empty = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/connector-sync")
      return .init(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "accounts":{"throughSeq":0,"reset":true,"deletes":[],"upserts":[]},
          "permissions":{"throughSeq":0,"reset":true,"deletes":[],"upserts":[]}}
          """)
    }
    let reopened = ChatComposerAccess(client: empty.client, sync: directory.open(empty)) { true }
    let remaining = try await reopened.accountPolicies(target: .builtin("gitlab"))
    XCTAssertTrue(remaining.isEmpty)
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

  private func revokedPermissionAPI(writeAllowed: Bool = false) -> ChatHTTPFixture {
    ChatHTTPFixture.api { request in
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
      let grants = writeAllowed ? #"{"permission":"write","action":"allow","expiresAt":null}"# : ""
      return .init(
        body: #"{"target":{"kind":"builtin","connectorSlug":"gitlab"},"grants":[\#(grants)]}"#)
    }
  }

  func testBatchCannotRegrantARevokedPermissionOutsideTheReviewedSelection() async throws {
    try await assertBatchStopsAfterRevocation(writeAllowed: false)
    // A matching count is insufficient when the allowed permission changed.
    try await assertBatchStopsAfterRevocation(writeAllowed: true)
  }

  private func assertBatchStopsAfterRevocation(writeAllowed: Bool) async throws {
    let api = revokedPermissionAPI(writeAllowed: writeAllowed)
    let directory = CacheTestDirectory(owner: self)
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api)) { true }
    let service = ChatBatchPermissions(client: api.client)
    let link = PermissionBatchHTTPFixture.actionURL(
      items: [
        ["connectorSlug": "gitlab", "permission": "read"],
        ["connectorSlug": "gitlab", "permission": "write"]
      ], callback: false)
    let action = try XCTUnwrap(
      ChatPermissionBatchAction(value: link, webURL: api.baseURL, threadID: UUID().uuidString))
    let reviewed = try await service.load(action, forDisplay: access)
    XCTAssertEqual(reviewed.allowedCount, 1)
    do {
      _ = try await service.apply(action, duration: .hour, reviewing: reviewed)
      XCTFail("Approving write must not re-grant read")
    } catch ChatError.invalidContract {}
    let current = try await service.load(action)
    XCTAssertEqual(current.allowedCount, writeAllowed ? 1 : 0)
  }

  func testCardDisplaysSavedGrantsButConfirmationReadsCurrentRules() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = revokedPermissionAPI()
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
