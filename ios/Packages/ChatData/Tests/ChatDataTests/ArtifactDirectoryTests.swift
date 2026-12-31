import ChatData
import ChatDataTestSupport
import ChatDomain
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
            "upserts":[{"artifact":{"id":"a","title":"Photo","kind":"image",
            "category":"image","updatedAt":"2026-05-20T00:00:00Z"}}],"deletes":[],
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
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
      return .init(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "reset":true,"throughSeq":6,"more":false,"deletes":[],"upserts":[
          {"threadId":"here","artifact":{"id":"image","title":"Report.png","kind":"file",
          "category":"image","updatedAt":"2026-01-09T00:00:00Z"}},
          {"threadId":"here","artifact":{"id":"a","title":"Report brief.md","kind":"file",
          "category":"document","updatedAt":"2026-01-02T00:00:00Z"}},
          {"threadId":"here","artifact":{"id":"b","title":"Report slides","kind":"presentation",
          "category":"presentation","updatedAt":"2026-01-01T00:00:00Z"}},
          {"threadId":"team","artifact":{"id":"c","title":"Report.xlsx","kind":"file",
          "category":"spreadsheet","updatedAt":"2026-01-03T00:00:00Z"}},
          {"threadId":"other","artifact":{"id":"d","title":"Brief site","kind":"hosted-site",
          "category":"website","updatedAt":"2026-01-04T00:00:00Z"}},
          {"threadId":"hidden","artifact":{"id":"e","title":"Brief","kind":"file",
          "category":"document","updatedAt":"2026-01-05T00:00:00Z"}}]}
          """)
    }
    _ = try await directory.open(api).refreshArtifactDirectory()
    let saved = try await directory.open(api).cachedArtifactDirectory()
    let index = try XCTUnwrap(saved)
    var hidden = chat("hidden", "Private")
    hidden.isHidden = true
    let threads = [
      chat("here", "Current", "p"), chat("team", "Team", "p"), chat("other", "Other"), hidden
    ]
    let ranked = index.mentions(keyword: "", threads: threads, ranked: true, threadID: "here")
    XCTAssertEqual(ranked.map(\.id), ["a", "b", "c"])
    let matches = index.mentions(keyword: "BRIEF", threads: threads, ranked: true, threadID: "here")
    XCTAssertEqual(matches.map(\.id), ["d", "a"])
    let newChat = index.mentions(keyword: "", threads: threads, ranked: true, projectID: "p")
    XCTAssertEqual(newChat.map(\.id), ["c", "a", "b"])
    XCTAssertEqual(index.mentions(keyword: "png", threads: threads).first?.id, "image")
  }

  func testLegacyCheckpointRestoresMentionMetadataOnTheNextSync() async throws {
    let directory = CacheTestDirectory(owner: self)
    func client(metadata: String) -> ChatHTTPFixture {
      ChatHTTPFixture.api { request in
        try request.require("GET", "/api/artifacts/sync", query: ["favoritesSince": "-1"])
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "reset":true,"throughSeq":1,"more":false,"deletes":[],"upserts":[
            {"threadId":"t","artifact":{"id":"a","title":"Report.pdf","kind":"file"\(metadata)}}]}
            """)
      }
    }
    let legacy = client(metadata: "")
    _ = try await directory.open(legacy).refreshArtifactDirectory()
    let current = client(metadata: #","category":"document","updatedAt":"2026-01-01T00:00:00Z""#)
    let reopened = directory.open(current, scope: legacy.memberScope)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved?.searchable.first?.id, "a")
    let fresh = try await reopened.refreshArtifactDirectory()
    let matches = fresh?.mentions(keyword: "", threads: [chat("t", "Writing")], ranked: true)
    XCTAssertEqual(matches?.first?.id, "a")
  }

  private func chat(_ id: String, _ title: String, _ project: String? = nil) -> ChatThread {
    ChatThread(
      id: id, title: title, projectId: project, createdAt: .distantPast, updatedAt: .distantPast,
      sortAt: .distantPast)
  }
}
