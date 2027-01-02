import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@MainActor
final class MemberConnectorDirectoryTests: XCTestCase {
  private typealias API = ConnectorHTTPFixtures

  func testRestoresTwoAccountsAndThenAppliesADeletionAndPermissionReset() async throws {
    let directory = CacheTestDirectory(owner: self)
    let grantID = UUID().uuidString
    let work = try API.syncedAccount(id: API.accountID, slug: "gitlab", label: "Work")
    let personal = try API.syncedAccount(
      id: API.siblingID, slug: "gitlab", label: "Personal", isDefault: false, allowed: false,
      createdAt: "2026-01-02T00:00:00Z")
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.path == "/api/connector-catalog/gitlab/permissions" {
        try request.require("GET", "/api/connector-catalog/gitlab/permissions")
        return try API.permissionCatalog(
          slug: "gitlab", label: "GitLab", permissions: [["name": "read"]])
      }
      if request.url?.query == nil {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)",
            "accounts":{"throughSeq":2,"reset":true,"upserts":[\(work),\(personal)],"deletes":[]},
            "permissions":{"throughSeq":1,"reset":true,"deletes":[],"upserts":[
              {"id":"\(grantID)","connectorSlug":"gitlab","permission":"read","action":"deny","expiresAt":null}]}}
            """)
      }
      try request.require(
        "GET", "/api/connector-sync", query: ["accountsSince": "2", "permissionsSince": "1"])
      return .init(
        body: """
          {"userId":"\(owner)","orgId":"\(workspace)",
          "accounts":{"throughSeq":3,"reset":false,"upserts":[],"deletes":["\(API.accountID)"]},
          "permissions":{"throughSeq":5,"reset":true,"upserts":[],"deletes":[]}}
          """)
    }
    let bootstrap = try await directory.open(api).refreshConnectorDirectory()
    XCTAssertFalse(bootstrap)
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api))
    let restored = try await access.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(restored.map(\.enabled), [true, false])
    let rules = try await access.permissions(slug: "gitlab")
    XCTAssertEqual(rules.grants.map(\.action), [.deny])
    let changed = try await access.refreshDirectory()
    XCTAssertTrue(changed)
    let reopened = ChatComposerAccess(client: api.client, sync: directory.open(api))
    let remaining = try await reopened.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(remaining.map(\.connectionId), [API.siblingID])
    let updated = try await reopened.permissions(slug: "gitlab")
    XCTAssertTrue(updated.grants.isEmpty)
  }

  func testRevokedAccessRemovesBothCursorsAndSavedAccountsBeforeReopening() async throws {
    let directory = CacheTestDirectory(owner: self)
    let work = try API.syncedAccount(id: API.accountID, slug: "gitlab", label: "Work")
    let grantID = UUID().uuidString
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
          "accounts":{"throughSeq":7,"reset":true,"deletes":[],"upserts":[\(work)]},
          "permissions":{"throughSeq":2,"reset":true,"deletes":[],"upserts":[
            {"id":"\(grantID)","connectorSlug":"gitlab","permission":"read","action":"allow","expiresAt":null}]}}
          """)
    }
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api))
    let original = try await access.accountPolicies(target: .builtin("gitlab"))
    XCTAssertEqual(original.map(\.connectionId), [API.accountID])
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
    let reopened = ChatComposerAccess(client: empty.client, sync: directory.open(empty))
    let remaining = try await reopened.accountPolicies(target: .builtin("gitlab"))
    XCTAssertTrue(remaining.isEmpty)
  }

  func testLocalOverviewUsesOnlyCustomIdentitiesAndInspectsTheSavedDefault() async throws {
    let directory = CacheTestDirectory(owner: self)
    let accountID = API.accountID
    let work = try API.syncedAccount(
      id: accountID, slug: "gitlab", label: "Work", expiresAt: "2020-01-01T00:00:00Z")
    let api = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/connector-sync" {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":9,"reset":true,"upserts":[\(work)],"deletes":[]},
            "permissions":{"throughSeq":0,"reset":true,"upserts":[],"deletes":[]}}
            """)
      }
      if request.url?.path == "/api/connector-account-access" {
        try request.require(
          "GET", "/api/connector-account-access", query: ["directorySlugs": "gitlab"])
        return .init(
          body: """
            [{"target":{"kind":"builtin","connectorSlug":"gitlab"},"label":"GitLab","icon":null,
              "hasPermissions":true,"accounts":[]},
             {"target":{"kind":"custom","customConnectorId":"\(API.customID)"},"label":"Relay","icon":null,
              "hasPermissions":false,"accounts":[{"connectionId":"\(API.siblingID)","displayName":"Shared",
              "authMethod":"api-token","externalId":null,"externalUsername":null,"externalEmail":null,"enabled":true}]}]
            """)
      }
      return try API.inspectAccount(request, id: accountID, slug: "gitlab", scopeMismatch: true)
    }
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api))
    let overview = try await access.connectors()
    XCTAssertEqual(overview.map(\.label), ["GitLab", "Relay"])
    XCTAssertEqual(overview.first?.access.accounts.first?.displayName, "Work")
    XCTAssertEqual(overview.first?.access.available, false)
    XCTAssertEqual(overview.last?.access.accounts.first?.connectionId, API.siblingID)
    let page = try await access.accounts(target: .builtin("gitlab"))
    XCTAssertEqual(page.defaultConnection?.id, accountID)
    XCTAssertEqual(page.defaultConnection?.ready, false)
  }

  private func revokedPermissionAPI() throws -> ChatHTTPFixture {
    let work = try API.syncedAccount(id: API.accountID, slug: "gitlab", label: "Work")
    let activeID = UUID().uuidString
    let expiredID = UUID().uuidString
    return ChatHTTPFixture.api { request in
      if request.url?.path == "/api/connector-sync" {
        try request.require("GET", "/api/connector-sync")
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "accounts":{"throughSeq":1,"reset":true,"deletes":[],"upserts":[\(work)]},
            "permissions":{"throughSeq":3,"reset":true,"deletes":[],"upserts":[
              {"id":"\(activeID)","connectorSlug":"gitlab","permission":"read","action":"allow","expiresAt":null},
              {"id":"\(expiredID)","connectorSlug":"gitlab","permission":"write","action":"allow","expiresAt":"2020-01-01T00:00:00Z"}]}}
            """)
      }
      if request.url?.path == "/api/connector-catalog/gitlab/permissions" {
        try request.require("GET", "/api/connector-catalog/gitlab/permissions")
        return try API.permissionCatalog(
          slug: "gitlab", label: "GitLab", permissions: [["name": "read"], ["name": "write"]],
          unknownPolicy: "deny")
      }
      throw URLError(.unsupportedURL)
    }
  }

  func testDirectoryFiltersExpiredGrants() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = try revokedPermissionAPI()
    let access = ChatComposerAccess(client: api.client, sync: directory.open(api))
    let display = try await access.permissions(slug: "gitlab")
    XCTAssertEqual(display.grants.map(\.permission), ["read"])
  }
}
