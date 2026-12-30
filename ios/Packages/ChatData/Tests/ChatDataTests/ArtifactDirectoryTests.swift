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
            "upserts":[{"artifact":{"id":"a","title":"Photo","kind":"image"}},
            {"artifact":{"id":"b","title":"Chat","kind":"shared-thread"}}],"deletes":[]}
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
    XCTAssertEqual(first?.map(\.id), ["a"])
    let reopened = directory.open(api)
    let saved = try await reopened.cachedArtifactDirectory()
    XCTAssertEqual(saved, first)
    let removed = try await reopened.refreshArtifactDirectory()
    XCTAssertEqual(removed, [])
    let restored = try await directory.open(api).cachedArtifactDirectory()
    XCTAssertEqual(restored, [])
  }
}
