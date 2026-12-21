import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceFeatureSwitchCacheTests: XCTestCase {
  func testComputersFollowConfirmedWorkspaceSwitchAndFallBackWhenRemoved() async throws {
    let directory = CacheTestDirectory(owner: self)
    let enabled = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/feature-switches/enabled" {
        let on = enabled.withLock { $0 }
        return ChatHTTPResponse(body: on ? #"{"enabled":["computers"]}"# : #"{"enabled":[]}"#)
      }
      return try ModelHTTPFixtures.response(request)
    }
    let scope = ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "org")
    let workspace = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: directory.cache(scope: scope),
      readRetrySleep: { _ in })
    defer { await workspace.close().value }
    let resources = workspace.settingsResources
    let visible = resources.remoteDevices.computersEnabled
    XCTAssertFalse(try resources.store.get(visible))
    _ = try await resources.featureSnapshot.refresh()
    XCTAssertFalse(try resources.store.get(visible))
    enabled.withLock { $0 = true }
    _ = try await resources.featureSnapshot.refresh()
    XCTAssertTrue(try resources.store.get(visible))
    enabled.withLock { $0 = false }
    _ = try await resources.featureSnapshot.refresh()
    XCTAssertFalse(try resources.store.get(visible))
  }

  func testRelaunchUsesScopedSwitchesWhileRefreshingThenReplacesTheWholeSnapshot() async throws {
    let directory = CacheTestDirectory(owner: self)
    let reads = Mutex(0)
    let refresh = HTTPResponseGate()
    let began = expectation(description: "The reopened workspace requested fresh switches")
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/feature-switches/enabled" else {
        return try ModelHTTPFixtures.response(request)
      }
      let read = reads.withLock {
        $0 += 1
        return $0
      }
      switch read {
      case 1:
        return ChatHTTPResponse(
          body: #"{"enabled":["cachedExample"]}"#)
      case 2:
        began.fulfill()
        await refresh.wait()
        return ChatHTTPResponse(body: #"{"enabled":[]}"#)
      default:
        throw URLError(.notConnectedToInternet)
      }
    }
    let scope = ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "org")
    func open() -> WorkspaceStore {
      WorkspaceStore(
        client: fixture.client, webURL: fixture.baseURL, cache: directory.cache(scope: scope),
        readRetrySleep: { _ in })
    }
    let first = open()
    defer { await first.close().value }
    _ = try await first.settingsResources.store.get(first.settingsResources.featureSwitches).value
    await first.close().value

    let reopened = open()
    defer {
      let closing = reopened.close()
      refresh.open()
      await closing.value
    }
    let resources = reopened.settingsResources
    let live = try resources.store.get(resources.featureSwitches)
    let available = expectation(description: "The cached switches are usable before HTTP returns")
    let useCache = Task {
      await reopened.newModelSelection.open()
      let switches = try await resources.featureSnapshot.available(whileRefreshing: live)
      XCTAssertEqual(
        reopened.modelStore.lastKnownFeatureSwitches?.isEnabled("cachedExample"), true)
      XCTAssertEqual(switches.effectiveSwitches["cachedExample"], true)
      XCTAssertEqual(reopened.modelStore.configuration?.switches, switches.effectiveSwitches)
      XCTAssertTrue(reopened.newModelSelection.canSend)
      available.fulfill()
    }
    await fulfillment(of: [began, available], timeout: 4)
    refresh.open()
    try await useCache.value
    _ = try await live.value
    XCTAssertEqual(
      reopened.modelStore.lastKnownFeatureSwitches?.isEnabled("cachedExample"), false)
    XCTAssertEqual(reopened.modelStore.configuration?.switches, [:])
    XCTAssertEqual(reads.withLock { $0 }, 2)
    await reopened.close().value

    let offline = open()
    defer { await offline.close().value }
    let pending = try offline.settingsResources.store.get(offline.settingsResources.featureSwitches)
    let beforeFailure = try await offline.settingsResources.featureSnapshot.available(
      whileRefreshing: pending)
    XCTAssertEqual(beforeFailure.effectiveSwitches, [:])
    guard case .failure = await pending.result else { return XCTFail("Expected offline refresh") }
    XCTAssertEqual(offline.modelStore.lastKnownFeatureSwitches?.effectiveSwitches, [:])
    await offline.close().value
    let saved = await ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
      .cachedFeatureSwitches()
    XCTAssertEqual(saved?.effectiveSwitches, [:])
    let otherAPI = URL(string: "https://different.example.invalid")!
    for other in [
      ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "other", workspaceID: "org"),
      ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "other"),
      ChatCacheScope(apiBaseURL: otherAPI, userID: "user", workspaceID: "org")
    ] {
      let cached = await ChatSync(client: fixture.client, cache: directory.cache(scope: other))
        .cachedFeatureSwitches()
      XCTAssertNil(cached)
    }
  }
}
