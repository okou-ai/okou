import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ComputerDirectoryTests: XCTestCase {
  func testCurrentEmptyPersonalDirectoryStillLoadsSharedComputers() async throws {
    let host = UUID()
    let http = ChatHTTPFixture.api { request in
      let user = ChatHTTPFixture.userID
      let org = ChatHTTPFixture.workspaceID
      if matchesChatRequest(
        request, method: "GET", path: "/api/remote-devices/sync", query: ["live": "1"])
      {
        return .init(
          body: """
            {"userId":"\(user)","orgId":"\(org)","reset":true,"throughSeq":0,"more":false,
            "upserts":[],"deletes":[],"live":{"owned":[],"shared":[]}}
            """)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/sync/frontier", query: ["devices": "0"])
      {
        let current = #"{"action":"upToDate","headSeq":0}"#
        return .init(
          body: """
            {"userId":"\(user)","orgId":"\(org)","chatThreads":\(current),"projects":\(current),
            "artifacts":\(current),"artifactFavorites":\(current),"connectorAccounts":\(current),
            "connectorPermissions":\(current),"devices":\(current)}
            """)
      }
      guard matchesChatRequest(request, method: "GET", path: "/api/remote-devices/directory")
      else { throw URLError(.unsupportedURL) }
      return .init(
        body: """
          {"devices":[{"id":"\(host)","displayName":"Studio","sharedWithMe":true,
          "accessAllowed":true,"accessExpiresAt":null,
          "connections":[{"id":"\(host)","kind":"standalone","displayName":"Studio","lastSeenAt":null}]}]}
          """)
    }
    let cache = CacheTestDirectory(owner: self).cache(scope: http.memberScope)
    let sync = ChatSync(client: http.client, cache: cache)
    let first = try await sync.refreshComputers { _ in }
    XCTAssertEqual(first, [])
    try await sync.refreshSyncFrontier()
    let resources = WorkspaceResources(client: http.client, sync: sync)
    defer { resources.close() }
    let computers = try await resources.store.get(resources.remoteDevices.computers).value
    XCTAssertTrue(computers.mine.isEmpty)
    XCTAssertEqual(computers.shared.map(\.id), [host])
    XCTAssertTrue(try resources.store.get(resources.remoteDevices.savedComputers).isEmpty)
  }
}
