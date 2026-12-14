import ChatDataTestSupport
import Foundation
import XCTest

@testable import ChatData

@MainActor
final class ChatCacheTests: XCTestCase {
  func testSignOutPurgesOnlyTheCurrentAccountsWorkspaceAndAvatar() async throws {
    let root = CacheTestDirectory(owner: self).url
    let http = ChatHTTPFixture { request in
      guard matchesChatRequest(request, method: "GET", path: "/avatar", query: ["v": "1"])
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: "avatar")
    }
    let image = http.baseURL.appending(path: "avatar").appending(queryItems: [
      .init(name: "v", value: "1")
    ])
    let otherVersion = http.baseURL.appending(path: "avatar").appending(queryItems: [
      .init(name: "v", value: "2")
    ])
    let active = WorkspacePresentation(
      id: "org", name: "Private workspace", imageURL: image, hasImage: true)
    let second = WorkspacePresentation(id: "other", name: "Another workspace")
    func cache(_ user: String = "a", _ environment: String = "prod") -> IdentityPresentationCache {
      IdentityPresentationCache(
        environment: environment, userID: user, directory: root, session: http.session)
    }
    let original = cache()
    try await original.saveWorkspaces([second, active], activeID: active.id)
    let avatar = try await original.image(entity: "profile", url: image)
    XCTAssertEqual(avatar, Data("avatar".utf8))
    try await original.close()
    for isolated in [cache("b"), cache("a", "staging")] {
      let names = await isolated.workspaces()
      let bytes = await isolated.cachedImage(entity: "profile", url: image)
      XCTAssertTrue(names.isEmpty)
      XCTAssertNil(bytes)
      try await isolated.saveWorkspaces([second], activeID: second.id)
      try await isolated.close()
    }
    let restored = cache()
    let ordered = await restored.workspaces()
    let photo = await restored.cachedImage(entity: "profile", url: image)
    let wrongVersion = await restored.cachedImage(entity: "profile", url: otherVersion)
    let wrongEntity = await restored.cachedImage(entity: "workspace:org", url: image)
    XCTAssertEqual(ordered, [active, second])
    XCTAssertEqual(photo, avatar)
    XCTAssertNil(wrongVersion)
    XCTAssertNil(wrongEntity)
    try await restored.close(removeFiles: true)
    for (reader, expected) in [
      (cache(), []), (cache("b"), [second]), (cache("a", "staging"), [second])
    ] {
      let names = await reader.workspaces()
      let bytes = await reader.cachedImage(entity: "profile", url: image)
      XCTAssertEqual(names, expected)
      XCTAssertNil(bytes)
      try await reader.close()
    }
  }

  func testRollbackReopenAndReplayAreScopedToOneOriginUserAndWorkspace() async throws {
    let directory = CacheTestDirectory(owner: self)
    let owner = scope()
    let first = directory.cache(scope: owner)
    let snapshot = Data(#"{"chatThreads":[]}"#.utf8)
    let cursor = ChatCacheCursor(eventID: nil, seqID: 10)
    try await first.replaceThreadList(snapshot: snapshot, cursor: cursor, events: [event(11)])
    let conflict = ChatCacheEvent(id: event(11).id, seqID: 13, data: Data("other".utf8))
    do {
      try await first.appendThreadEvents([event(12), conflict])
      XCTFail("The entire inconsistent page should be rejected")
    } catch {
      let read = try await first.loadThreadList()
      XCTAssertEqual(read?.events, [event(11)])
    }
    try await first.appendThreadEvents([event(11), event(13)])
    let head = ChatCacheCursor(eventID: event(1).id, seqID: 1)
    try await first.replaceHistory(
      threadID: fixtureThread, rows: [event(1)], cursor: head, schemaVersion: 8)
    await first.close()
    do {
      try await first.appendHistory(
        threadID: fixtureThread, rows: [event(2)],
        cursor: ChatCacheCursor(eventID: event(2).id, seqID: 2), schemaVersion: 8)
      XCTFail("An old connection wrote after shutdown")
    } catch ChatCacheError.unavailable {}
    let next = directory.cache(scope: owner)
    let list = try await next.loadThreadList()
    XCTAssertEqual(list?.snapshot, snapshot)
    XCTAssertEqual(list?.snapshotCursor, cursor)
    XCTAssertEqual(list?.events, [event(11), event(13)])
    let history = try await next.loadHistory(threadID: fixtureThread)
    XCTAssertEqual(history?.rows, [event(1)])
    let other = try XCTUnwrap(URL(string: "https://other.example.invalid"))
    for foreign in [
      ChatCacheScope(apiBaseURL: other, userID: owner.userID, workspaceID: owner.workspaceID),
      ChatCacheScope(
        apiBaseURL: owner.apiBaseURL, userID: "user-b", workspaceID: owner.workspaceID),
      ChatCacheScope(apiBaseURL: owner.apiBaseURL, userID: owner.userID, workspaceID: "workspace-b")
    ] {
      let reader = directory.cache(scope: foreign)
      let inbox = try await reader.loadThreadList()
      let messages = try await reader.loadHistory(threadID: fixtureThread)
      XCTAssertNil(inbox)
      XCTAssertNil(messages)
    }
  }

  func testSharedCacheImportsThePrivateCacheWithoutReplacingNewerExtensionHistory() async throws {
    let legacyRoot = CacheTestDirectory(owner: self)
    let sharedRoot = CacheTestDirectory(owner: self)
    let legacy = legacyRoot.cache(scope: scope())
    try await legacy.replaceThreadList(
      snapshot: Data(#"{"chatThreads":[]}"#.utf8),
      cursor: ChatCacheCursor(eventID: nil, seqID: 0), events: [])
    for thread in ["chat", "other"] {
      try await legacy.replaceHistory(
        threadID: thread, rows: [event(1)],
        cursor: ChatCacheCursor(eventID: event(1).id, seqID: 1), schemaVersion: 8)
    }
    let extensionCache = sharedRoot.cache(scope: scope())
    try await extensionCache.replaceHistory(
      threadID: "chat", rows: [event(1), event(2)],
      cursor: ChatCacheCursor(eventID: event(2).id, seqID: 2), schemaVersion: 8)
    let app = sharedRoot.cache(scope: scope(), migratingFrom: legacyRoot.url)
    let list = try await app.loadThreadList()
    XCTAssertEqual(list?.snapshot, Data(#"{"chatThreads":[]}"#.utf8))
    let newest = try await app.loadHistory(threadID: "chat")
    XCTAssertEqual(newest?.rows, [event(1), event(2)])
    let imported = try await app.loadHistory(threadID: "other")
    XCTAssertEqual(imported?.rows, [event(1)])
    let retained = try await legacy.loadHistory(threadID: "chat")
    XCTAssertEqual(retained?.rows, [event(1)])
  }

  func testARejectedCursorCanMoveBackwardsWithoutAcceptingStaleAppOrExtensionWrites() async throws {
    let directory = CacheTestDirectory(owner: self)
    let app = directory.cache(scope: scope())
    let other = directory.cache(scope: scope())
    let old = ChatCacheCursor(eventID: event(10).id, seqID: 10)
    let advanced = ChatCacheCursor(eventID: event(11).id, seqID: 11)
    let empty = ChatCacheCursor(eventID: nil, seqID: 0)
    try await app.replaceThreadList(snapshot: Data("old".utf8), cursor: old, events: [])
    try await other.appendThreadEvents([event(11)], startingAt: old)
    let staleReset = try await app.replaceThreadList(
      snapshot: Data(), cursor: empty, events: [], startingAt: old, afterExpiry: true)
    XCTAssertFalse(staleReset)
    let before = try await other.loadThreadList()
    XCTAssertEqual(before?.events, [event(11)])
    XCTAssertEqual(before?.snapshot, Data("old".utf8))
    let accepted = try await app.replaceThreadList(
      snapshot: Data("new".utf8), cursor: empty, events: [], startingAt: advanced, afterExpiry: true
    )
    XCTAssertTrue(accepted)
    let lateTail = try await other.appendThreadEvents([event(12)], startingAt: advanced)
    XCTAssertFalse(lateTail)
    let restored = try await directory.cache(scope: scope()).loadThreadList()
    XCTAssertEqual(restored?.snapshot, Data("new".utf8))
    XCTAssertEqual(restored?.snapshotCursor, empty)
    XCTAssertEqual(restored?.events, [])
  }

  func testDamagedDatabaseIsDiscarded() async throws {
    let directory = CacheTestDirectory(owner: self)
    try await writeInitialCache(directory: directory)
    let cacheDirectory = directory.url.appendingPathComponent("ChatCache", isDirectory: true)
    let files = try FileManager.default.contentsOfDirectory(
      at: cacheDirectory, includingPropertiesForKeys: nil)
    let database = try XCTUnwrap(files.first(where: { $0.pathExtension == "sqlite" }))
    for file in files { try FileManager.default.removeItem(at: file) }
    try Data("not a SQLite database".utf8).write(to: database)

    let reopened = directory.cache(scope: scope())
    let discarded = try await reopened.loadThreadList()
    XCTAssertNil(discarded)
    try await reopened.replaceThreadList(
      snapshot: Data("new".utf8), cursor: ChatCacheCursor(eventID: nil, seqID: 0), events: [])
    await reopened.close()
    let fresh = try await directory.cache(scope: scope()).loadThreadList()
    XCTAssertEqual(fresh?.snapshot, Data("new".utf8))
  }

  private func writeInitialCache(directory: CacheTestDirectory) async throws {
    let cache = directory.cache(scope: scope())
    try await cache.replaceThreadList(
      snapshot: Data("old".utf8), cursor: ChatCacheCursor(eventID: nil, seqID: 0), events: [])
    await cache.close()
  }

  private func scope() -> ChatCacheScope {
    ChatCacheScope(
      apiBaseURL: URL(string: "https://api.example.invalid")!, userID: "user-a",
      workspaceID: "workspace-a")
  }

  private func event(_ sequence: Int) -> ChatCacheEvent {
    ChatCacheEvent(
      id: "event-\(sequence)", seqID: sequence, data: Data("row-\(sequence)".utf8))
  }
}
