import ChatData
import ChatDataTestSupport
import XCTest

@MainActor
final class SavedComputersTests: XCTestCase {
  func testLegacyTitleWithoutHostKindStillDecodes() throws {
    let old = """
      {"id":"CC625AD1-C7D3-45F9-91F2-37B767A020AA","displayName":"Studio","osVersion":"macOS"}
      """
    let saved = try JSONDecoder().decode(SavedComputer.self, from: Data(old.utf8))
    XCTAssertEqual(saved.displayName, "Studio")
    XCTAssertNil(saved.hostKind)
  }

  func testRestoresDisplayMetadataAndRequiresFreshAccessAfterRestart() async throws {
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
            "upserts":[{"id":"\(id)","displayName":"Studio","osVersion":"macOS 15",
            "hostKind":"desktop","appVersion":"1.0.0","supportedCapabilities":[]}],"deletes":[],
            "live":{"owned":[{"id":"\(id)","accessAllowed":true,"accessExpiresAt":null,
            "connections":[{"id":"\(id)","kind":"desktop","lastSeenAt":null}]}],
            "shared":[{"id":"\(shared)","displayName":"Lab","accessAllowed":true,"accessExpiresAt":null,
            "connections":[],"sharedWithMe":true}]}}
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
    XCTAssertEqual(first?.map(\.displayName), ["Lab", "Studio"])
    XCTAssertEqual(first?.last?.connections.first?.displayName, "Studio")
    var snapshots: [[SavedComputer]] = []
    let removed = try await directory.open(api).refreshComputers {
      snapshots.append($0)
    }
    XCTAssertEqual(snapshots.map { $0.map(\.displayName) }, [["Studio"], []])
    XCTAssertEqual(snapshots.first?.first?.hostKind, .desktop)
    XCTAssertEqual(removed, [])
    let empty = try await directory.open(api).refreshComputers { XCTAssertTrue($0.isEmpty) }
    XCTAssertEqual(empty, [])
  }
}
