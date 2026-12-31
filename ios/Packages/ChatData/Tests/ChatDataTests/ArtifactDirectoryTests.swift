import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class ArtifactDirectoryTests: XCTestCase {
  func testRestoresACheckpointAndAppliesDeletesBeforeFiltering() async throws {
    let directory = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.query == nil {
        try request.require("GET", "/api/artifacts/sync")
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"threadId":"t","artifact":{"id":"a","title":"Photo","kind":"image"}},
            {"threadId":"t","artifact":{"id":"b","title":"Chat","kind":"shared-thread"}}],"deletes":[]}
            """)
      }
      try request.require("GET", "/api/artifacts/sync", query: ["since": "2"])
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
