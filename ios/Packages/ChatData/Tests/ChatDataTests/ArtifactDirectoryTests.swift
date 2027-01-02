import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import ChatData

@MainActor
final class ArtifactDirectoryTests: XCTestCase {
  func testFavoritesReplayWithoutMovingTheOwnerCursor() async throws {
    let directory = CacheTestDirectory(owner: self)
    let member = ChatHTTPFixture.userID
    let workspace = ChatHTTPFixture.workspaceID
    let photoID = UUID().uuidString
    let sharedID = UUID().uuidString
    let date = "2026-05-20T10:10:30.321456Z"
    let api = ChatHTTPFixture.api { request in
      if request.url?.query == "favoritesSince=-1" {
        try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"threadId":null,"artifact":{"id":"\(photoID)","title":"Photo","kind":"image",
            "thumbnail":null,"createdAt":"2026-05-20T00:00:00Z",
            "category":"image","updatedAt":"2026-05-20T00:00:00Z"}}],"deletes":[],
            "favorites":{"reset":true,"throughSeq":0,"more":false,"deletes":[],
            "upserts":[{"artifactId":"\(photoID)","createdAt":"\(date)"},{"artifactId":"\(sharedID)","createdAt":"\(date)"}]}}
            """)
      }
      if request.url?.query?.contains("favoritesSince=0") == true {
        try request.require(
          "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "0"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":[],"favorites":{"reset":false,"throughSeq":1,"more":true,
            "upserts":[],"deletes":["\(photoID)"]}}
            """)
      }
      if request.url?.query?.contains("favoritesSince=1") == true {
        try request.require(
          "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "1"])
        return .init(
          body: """
            {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":[],"favorites":{"reset":false,"throughSeq":2,"more":false,
            "upserts":[],"deletes":["\(sharedID)"]}}
            """)
      }
      try request.require(
        "GET", "/api/artifacts/sync", query: ["since": "2", "favoritesSince": "2"])
      return .init(
        body: """
          {"userId":"\(member)","orgId":"\(workspace)","reset":false,"throughSeq":2,"more":false,
          "upserts":[],"deletes":[],"favorites":{"reset":true,"throughSeq":0,"more":false,
          "upserts":[{"artifactId":"\(photoID)","createdAt":"\(date)"}],"deletes":[]}}
          """)
    }
    let first = try await directory.open(api).refreshArtifactDirectory()
    XCTAssertEqual(first?.searchable.map(\.id), [photoID])
    XCTAssertEqual(first?.searchable.first?.favoritedAt, date)
    let reopened = directory.open(api)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved, first)
    let removed = try await reopened.refreshArtifactDirectory()
    XCTAssertEqual(removed?.searchable.map(\.id), [photoID])
    XCTAssertNil(removed?.searchable.first?.favoritedAt)
    let offline = directory.open(api)
    let restored = try await offline.cachedArtifactDirectory()
    XCTAssertEqual(restored, removed)
    let reset = try await offline.refreshArtifactDirectory()
    XCTAssertEqual(reset, first)
  }

  func testRejectsOtherMembersBeforeWritingTheCheckpoint() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
      return .init(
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
            "upserts":[{"threadId":"t","artifact":{"id":"a","title":"Photo","kind":"image",
            "category":"image","updatedAt":"2026-01-01T00:00:00Z"}},
            {"threadId":"t","artifact":{"id":"b","title":"Chat","kind":"shared-thread",
            "category":"other","updatedAt":"2026-01-01T00:00:00Z"}}],"deletes":[]}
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
    let matches = saved?.mentions(keyword: " PH ", threads: [chat("t", "Trip")])
    XCTAssertEqual(matches?.map(\.id), ["a"])
    XCTAssertEqual(matches?.first?.sourceChatThread.title, "Trip")
    XCTAssertTrue(try XCTUnwrap(saved).mentions(keyword: "", threads: []).isEmpty)
    let removed = try await reopened.refreshArtifactDirectory()
    XCTAssertEqual(removed?.searchable, [])
    let restored = try await directory.open(api).cachedArtifactDirectory()
    XCTAssertEqual(restored?.searchable, [])
  }

  func testRankedMentionsUseTheRestoredDirectoryAndVisibleProject() async throws {
    let directory = CacheTestDirectory(owner: self)
    let currentID = UUID().uuidString
    let teamID = UUID().uuidString
    let otherID = UUID().uuidString
    let hiddenID = UUID().uuidString
    let imageID = UUID().uuidString
    let briefID = UUID().uuidString
    let slidesID = UUID().uuidString
    let sheetID = UUID().uuidString
    let siteID = UUID().uuidString
    let hiddenArtifactID = UUID().uuidString
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
      return .init(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "reset":true,"throughSeq":6,"more":false,"deletes":[],"upserts":[
          {"threadId":"\(currentID)","artifact":{"id":"\(imageID)","title":"Report.png","kind":"file",
          "thumbnail":null,"createdAt":"2026-01-09T00:00:00Z","category":"image","updatedAt":"2026-01-09T00:00:00Z"}},
          {"threadId":"\(currentID)","artifact":{"id":"\(briefID)","title":"Report brief.md","kind":"file",
          "thumbnail":null,"createdAt":"2026-01-02T00:00:00Z","category":"document","updatedAt":"2026-01-02T00:00:00Z"}},
          {"threadId":"\(currentID)","artifact":{"id":"\(slidesID)","title":"Report slides","kind":"presentation",
          "thumbnail":null,"createdAt":"2026-01-01T00:00:00Z","category":"presentation","updatedAt":"2026-01-01T00:00:00Z"}},
          {"threadId":"\(teamID)","artifact":{"id":"\(sheetID)","title":"Report.xlsx","kind":"file",
          "thumbnail":null,"createdAt":"2026-01-03T00:00:00Z","category":"spreadsheet","updatedAt":"2026-01-03T00:00:00Z"}},
          {"threadId":"\(otherID)","artifact":{"id":"\(siteID)","title":"Brief site","kind":"hosted-site",
          "thumbnail":null,"createdAt":"2026-01-04T00:00:00Z","category":"website","updatedAt":"2026-01-04T00:00:00Z"}},
          {"threadId":"\(hiddenID)","artifact":{"id":"\(hiddenArtifactID)","title":"Brief","kind":"file",
          "thumbnail":null,"createdAt":"2026-01-05T00:00:00Z","category":"document","updatedAt":"2026-01-05T00:00:00Z"}}]}
          """)
    }
    _ = try await directory.open(api).refreshArtifactDirectory()
    let saved = try await directory.open(api).cachedArtifactDirectory()
    let index = try XCTUnwrap(saved)
    var hidden = chat(hiddenID, "Private")
    hidden.isHidden = true
    let threads = [
      chat(currentID, "Current", "p"), chat(teamID, "Team", "p"), chat(otherID, "Other"), hidden
    ]
    let ranked = index.mentions(keyword: "", threads: threads, ranked: true, threadID: currentID)
    XCTAssertEqual(ranked.map(\.id), [briefID, slidesID, sheetID])
    let matches = index.mentions(
      keyword: "BRIEF", threads: threads, ranked: true, threadID: currentID)
    XCTAssertEqual(matches.map(\.id), [siteID, briefID])
    let newChat = index.mentions(keyword: "", threads: threads, ranked: true, projectID: "p")
    XCTAssertEqual(newChat.map(\.id), [sheetID, briefID, slidesID])
    XCTAssertEqual(index.mentions(keyword: "png", threads: threads).first?.id, imageID)
  }

  func testLegacyCheckpointRestoresMentionMetadataOnTheNextSync() async throws {
    let directory = CacheTestDirectory(owner: self)
    let id = UUID().uuidString
    let threadID = UUID().uuidString
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
      return .init(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "reset":true,"throughSeq":1,"more":false,"deletes":[],"upserts":[
          {"threadId":"\(threadID)","artifact":{"id":"\(id)","title":"Report.pdf","kind":"file",
          "thumbnail":null,"createdAt":"2026-01-01T00:00:00Z","category":"document","updatedAt":"2026-01-01T00:00:00Z"}}]}
          """)
    }
    // Older clients discarded mention metadata when saving the checkpoint.
    let cache = directory.cache(scope: api.memberScope)
    let legacy = ChatSearchArtifact(id: id, kind: "file", title: "Report.pdf")
    try await cache.saveArtifactDirectory(
      ArtifactDirectory(
        userId: ChatHTTPFixture.userID, orgId: ChatHTTPFixture.workspaceID, throughSeq: 1,
        rows: [id: .init(artifact: legacy, threadId: threadID)], favorites: nil))
    let reopened = directory.open(api)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved?.searchable.first?.id, id)
    let threads = [chat(threadID, "Writing")]
    XCTAssertEqual(saved?.mentions(keyword: "", threads: threads, ranked: true).map(\.id), [])
    let fresh = try await reopened.refreshArtifactDirectory()
    let matches = fresh?.mentions(keyword: "", threads: threads, ranked: true)
    XCTAssertEqual(matches?.first?.id, id)
  }

  private func chat(_ id: String, _ title: String, _ project: String? = nil) -> ChatThread {
    ChatThread(
      id: id, title: title, projectId: project, createdAt: .distantPast, updatedAt: .distantPast,
      sortAt: .distantPast)
  }
}
