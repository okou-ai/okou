import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class SavedComputersTests: XCTestCase {
  func testRestoresOnlySavedComputersAndRemovesADeletedComputerAfterRestart() async throws {
    let directory = CacheTestDirectory(owner: self)
    let id = UUID().uuidString
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.query == nil {
        try request.require("GET", "/api/remote-devices/sync")
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"id":"\(id)","displayName":"Studio","osVersion":"macOS 15"}],"deletes":[]}
            """)
      }
      try request.require("GET", "/api/remote-devices/sync", query: ["since": "2"])
      return .init(
        body: """
          {"userId":"\(owner)","orgId":"\(workspace)","reset":false,"throughSeq":3,"more":false,
          "upserts":[],"deletes":["\(id)"]}
          """)
    }
    let first = try await directory.open(api).refreshComputers()
    let reopened = directory.open(api)
    let saved = try await reopened.cachedComputers()
    XCTAssertEqual(saved.map(\.displayName), ["Studio"])
    XCTAssertEqual(saved, first)
    let removed = try await reopened.refreshComputers()
    XCTAssertTrue(removed.isEmpty)
    let afterDelete = try await directory.open(api).cachedComputers()
    XCTAssertTrue(afterDelete.isEmpty)
  }
}
