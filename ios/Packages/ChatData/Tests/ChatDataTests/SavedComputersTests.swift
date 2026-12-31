import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class SavedComputersTests: XCTestCase {
  func testRestoresOnlySavedTitlesAndRequiresFreshAccessAfterRestart() async throws {
    let directory = CacheTestDirectory(owner: self)
    let id = UUID().uuidString
    let shared = UUID().uuidString
    let api = ChatHTTPFixture.api { request in
      let owner = ChatHTTPFixture.userID
      let workspace = ChatHTTPFixture.workspaceID
      if request.url?.query == "live=1" {
        try request.require("GET", "/api/remote-devices/sync", query: ["live": "1"])
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)","reset":true,"throughSeq":2,"more":false,
            "upserts":[{"id":"\(id)","displayName":"Studio","osVersion":"macOS 15"}],"deletes":[],
            "live":{"owned":[{"id":"\(id)","connections":[{"id":"\(id)","kind":"desktop"}]}],
            "shared":[{"id":"\(shared)","displayName":"Team","connections":[],"sharedWithMe":true}]}}
            """)
      }
      if request.url?.query?.contains("since=2") == true {
        try request.require("GET", "/api/remote-devices/sync", query: ["live": "1", "since": "2"])
        return .init(
          body: """
            {"userId":"\(owner)","orgId":"\(workspace)","reset":false,"throughSeq":3,"more":false,
            "upserts":[],"deletes":["\(id)"],"live":{"owned":[],"shared":[]}}
            """)
      }
      try request.require("GET", "/api/remote-devices/sync", query: ["live": "1", "since": "3"])
      return .init(
        body: """
          {"userId":"\(owner)","orgId":"\(workspace)","reset":false,"throughSeq":3,"more":false,
          "upserts":[],"deletes":[],"live":{"owned":[],"shared":[]}}
          """)
    }
    let first = try await directory.open(api).refreshComputers { _ in }
    XCTAssertEqual(first?.map(\.displayName), ["Studio", "Team"])
    XCTAssertEqual(first?.first?.connections.first?.displayName, "Studio")
    var titles: [[String]] = []
    let removed = try await directory.open(api).refreshComputers {
      titles.append($0.map(\.displayName))
    }
    XCTAssertEqual(titles, [["Studio"], []])
    XCTAssertEqual(removed, [])
    let empty = try await directory.open(api).refreshComputers { XCTAssertTrue($0.isEmpty) }
    XCTAssertEqual(empty, [])
  }
}
