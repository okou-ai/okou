import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class ArtifactDirectoryTests: XCTestCase {
  func testFavoritesReplayWithoutMovingTheOwnerCursor() async throws {
    let directory = CacheTestDirectory(owner: self)
    let member = ChatHTTPFixture.userID
    let workspace = ChatHTTPFixture.workspaceID
    let date = "2026-05-20T10:10:30.321456Z"
    let api = ChatHTTPFixture.api { request in
      if request.url?.query == "favoritesSince=-1" {
        try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"artifact":{"id":"a","title":"Photo","kind":"image"}}],"deletes":[],
            "favorites":{"reset":true,"throughSeq":0,"more":false,"deletes":[],
            "upserts":[{"artifactId":"a","createdAt":"\(date)"},{"artifactId":"shared","createdAt":"\(date)"}]}}
            """)
      }
      if request.url?.query?.contains("favoritesSince=0") == true {
        try request.require(
          "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "0"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":[],"favorites":{"reset":false,"throughSeq":1,"more":true,
            "upserts":[],"deletes":["a"]}}
            """)
      }
      if request.url?.query?.contains("favoritesSince=1") == true {
        try request.require(
          "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "1"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":[],"favorites":{"reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":["shared"]}}
            """)
      }
      try request.require(
        "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "2"])
      return .init(
        body: """
          {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
          "upserts":[],"deletes":[],"favorites":{"reset":true,"throughSeq":0,"more":false,
          "upserts":[{"artifactId":"a","createdAt":"\(date)"}],"deletes":[]}}
          """)
    }
    let first = try await directory.open(api).refreshArtifactDirectory()
    XCTAssertEqual(first?.searchable.map(\.id), ["a"])
    XCTAssertEqual(first?.searchable.first?.favoritedAt, date)
    let reopened = directory.open(api)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved, first)
    let removed = try await reopened.refreshArtifactDirectory()
    XCTAssertEqual(removed?.searchable.map(\.id), ["a"])
    XCTAssertNil(removed?.searchable.first?.favoritedAt)
    let offline = directory.open(api)
    let restored = try await offline.cachedArtifactDirectory()
    XCTAssertEqual(restored, removed)
    let reset = try await offline.refreshArtifactDirectory()
    XCTAssertEqual(reset, first)
  }

  func testRejectsOtherMembersBeforeWritingTheCheckpoint() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { _ in
      .init(
        body: """
          {"userId":"other","orgId":"\(ChatHTTPFixture.workspaceID)","reset":true,"throughSeq":0,
          "more":false,"upserts":[],"deletes":[],
          "favorites":{"reset":true,"throughSeq":0,"more":false,"upserts":[],"deletes":[]}}
          """)
    }
    do {
      _ = try await directory.open(api).refreshArtifactDirectory()
      XCTFail("Unexpected member")
    } catch let error as URLError {
      XCTAssertEqual(error.code, .badServerResponse)
    }
    let saved = try await directory.open(api).cachedArtifactDirectory()
    XCTAssertNil(saved)
  }

  func testRestoresACheckpointAndAppliesDeletesBeforeFiltering() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.query == "favoritesSince=-1" {
        try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"threadId":"t","artifact":{"id":"a","title":"Photo","kind":"image"}},
            {"threadId":"t","artifact":{"id":"b","title":"Chat","kind":"shared-thread"}}],"deletes":[]}
            """)
      }
      try request.require(
        "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "-1"])
      return .init(
        body: """
          {"userId":"\(owner)","orgId":"\(workspace)","reset":false,"throughSeq":3,"more":false,
          "upserts":[],"deletes":["a"]}
          """)
    }
    let first = try await directory.open(api).refreshArtifactDirectory()
    XCTAssertEqual(first?.searchable.map(\.id), ["a"])
    let reopened = directory.open(api)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved, first)
    let matches = saved?.mentions(keyword: " PH ", visibleThreads: ["t": "Trip"])
    XCTAssertEqual(matches?.map(\.id), ["a"])
    XCTAssertEqual(matches?.first?.sourceChatThread.title, "Trip")
    XCTAssertTrue(try XCTUnwrap(saved).mentions(keyword: "", visibleThreads: [:]).isEmpty)
    let removed = try await reopened.refreshArtifactDirectory()
    XCTAssertEqual(removed?.searchable, [])
    let restored = try await directory.open(api).cachedArtifactDirectory()
    XCTAssertEqual(restored?.searchable, [])
  }
}
