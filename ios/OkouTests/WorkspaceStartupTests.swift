import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceStartupTests: XCTestCase {
  func testStartupLoadsChatsAndRealtimeAndPreservesTheDraft()
    async throws
  {
    let realtime = expectation(description: "Realtime starts independently of navigation")
    let requestedRealtime = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return threadSnapshot(title: "Existing chat")
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
      case "/api/realtime/token" where request.httpMethod == "GET":
        if requestedRealtime.withLock({ requested in
          guard !requested else { return false }
          requested = true
          return true
        }) {
          realtime.fulfill()
        }
        return ChatHTTPResponse(status: 401, errorCode: "UNAUTHORIZED", message: "No live updates")
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = fixture.workspace()
    store.newChatDraft = "Input entered before navigation finishes"
    let startup = Task { await store.start(userID: "user", workspaceID: "workspace") }
    addTeardownBlock { @MainActor in
      let closing = store.close()
      startup.cancel()
      await startup.value
      await closing.value
    }
    await fulfillment(of: [realtime], timeout: 3)
    try await waitForBusinessResult(
      watching: store.list.threadsValue, in: store.graph
    ) { store.list.threads.first?.title == "Existing chat" }
    await startup.value
    XCTAssertEqual(store.newChatDraft, "Input entered before navigation finishes")
    XCTAssertNil(store.selectedThreadID)
  }

  func testTokenUpgradeClosesWorkspaceBeforeAnotherRefresh() async throws {
    let release = HTTPResponseGate()
    let started = expectation(description: "Token request began")
    let requests = Mutex<[String]>([])
    let fixture = workspaceStoreFixture { request in
      let path = request.url?.path ?? ""
      requests.withLock { $0.append(path) }
      switch path {
      case "/api/realtime/token" where matchesChatRequest(request, method: "GET", path: path):
        started.fulfill()
        await release.wait()
        return ChatHTTPResponse(status: 426, errorCode: "IOS_UPDATE_REQUIRED", message: "Upgrade")
      case "/api/chat-threads/snapshot": return threadSnapshot(title: "Chat")
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators": return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = fixture.workspace()
    defer {
      release.open()
      await store.close().value
    }
    await store.start(userID: "user", workspaceID: "workspace")
    await fulfillment(of: [started], timeout: 3)
    XCTAssertFalse(store.needsUpgrade)
    release.open()
    try await waitForBusinessResult(watching: store) { store.needsUpgrade }
    XCTAssertTrue(store.isClosed)
    let before = requests.withLock { $0 }
    await store.refresh()
    XCTAssertEqual(requests.withLock { $0 }, before)
  }

  func testStartupRestoresCachedProjectsBeforeNetworkAndPreservesArchiveVisibility() async throws {
    let cacheDirectory = CacheTestDirectory(owner: self)
    let archivedID = "40000000-0000-4000-8000-000000000004"
    let projectID = "30000000-0000-4000-8000-000000000071"
    let snapshot = Self.cachedSnapshot(archivedID: archivedID, projectID: projectID)
    let catchUpStarted = expectation(
      description: "Cached chats are shown before network catch-up")
    let releaseCatchUp = HTTPResponseGate()
    defer { releaseCatchUp.open() }
    let holdCatchUp = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/chat-threads/snapshot": return snapshot
      case "/api/projects/snapshot":
        return ChatHTTPResponse(
          body: """
            {"latestEventId":null,"latestSeqId":0,"projects":[{
            "id":"\(projectID)","name":"Cached Project",\
            "createdAt":"\(storeDate)","updatedAt":"\(storeDate)"}]}
            """)
      case "/api/projects/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/chat-threads/events":
        if holdCatchUp.withLock({ $0 }) {
          catchUpStarted.fulfill()
          await releaseCatchUp.wait()
        }
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
      case "/api/realtime/token" where request.httpMethod == "GET":
        return ChatHTTPResponse(
          status: 401, errorCode: "UNAUTHORIZED", message: "No live updates")
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace")
    let cache = cacheDirectory.cache(scope: scope)
    let previous = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: cache,
      projectDisclosure: ProjectDisclosureStorage(scope: scope, directory: cacheDirectory.url))
    await previous.prepareWorkspaceComposer()
    await previous.list.refresh()
    await previous.projects.activate()
    await previous.projects.expand(projectID)?.value
    XCTAssertNil(previous.list.error)
    await previous.close().value
    await cache.close()

    holdCatchUp.withLock { $0 = true }
    let store = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: cacheDirectory.cache(scope: scope),
      projectDisclosure: ProjectDisclosureStorage(scope: scope, directory: cacheDirectory.url))
    defer { store.close() }
    store.startNewChat()
    let startup = Task { await store.start(userID: "user", workspaceID: "workspace") }
    addTeardownBlock { @MainActor in
      let closing = store.close()
      startup.cancel()
      releaseCatchUp.open()
      await startup.value
      await closing.value
    }
    await fulfillment(of: [catchUpStarted], timeout: 2)
    try assertCachedProjectSidebar(store, projectID: projectID)
    let expected = ["Recent cached chat"]
    XCTAssertEqual(
      store.list.threads(archived: false).map(\.title), expected)
    releaseCatchUp.open()
    await startup.value
    XCTAssertEqual(
      store.list.threads(archived: false).map(\.title), expected)
    XCTAssertEqual(
      store.list.threads(archived: true).map(\.title),
      ["Archived cached chat"])
    XCTAssertNil(store.list.error)
  }

  private static func cachedSnapshot(archivedID: String, projectID: String) -> ChatHTTPResponse {
    ChatHTTPResponse.threadSnapshot(
      archive: """
        {"chatThreads":[
          {"id":"\(storeThreadID)","projectId":"\(projectID)",\
        "title":"Recent cached chat",\
        "sortAt":"\(storeDate)","createdAt":"\(storeDate)","updatedAt":"\(storeDate)","pinnedAt":null,"renamedAt":null,"archived":false},
          {"id":"\(archivedID)","title":"Archived cached chat",\
        "sortAt":"\(storeDate)","createdAt":"\(storeDate)","updatedAt":"\(storeDate)","pinnedAt":null,"renamedAt":null,"archived":true}
        ]}
        """)
  }

  private func assertCachedProjectSidebar(_ store: WorkspaceStore, projectID: String) throws {
    let cached = try store.sidebar.stateStore.get(store.sidebar.presentation)
    XCTAssertEqual(cached.projects.map(\.project.name), ["Cached Project"])
    let projects = try store.graph.get(store.projects.presentation)
    let restored = try XCTUnwrap(cached.projects.first?.expandedSection(in: projects))
    XCTAssertEqual(
      restored.threads.map { store.sidebar.row(for: $0).title }, ["Recent cached chat"])
    XCTAssertTrue(store.projects.isExpanded(projectID))
    XCTAssertTrue(cached.chats.isEmpty)
    XCTAssertEqual(
      store.list.threads(archived: false).map(\.title),
      ["Recent cached chat"])
  }

  func testClosingOrCancellingStartupKeepsCachedChatsAndStopsCatchUp() async throws {
    for cancelStartup in [false, true] {
      let cacheDirectory = CacheTestDirectory(owner: self)
      let catchUpStarted = expectation(
        description: "Thread catch-up starts after cached chats")
      let cachePrimed = Mutex(false)
      let releaseCatchUp = HTTPResponseGate()
      let fixture = ChatHTTPFixture.api { request in
        switch request.url?.path {
        case "/api/chat-threads/snapshot":
          try requireListSnapshotRead(request)
          return threadSnapshot(title: "Cached chat")
        case "/api/chat-threads/events":
          if cachePrimed.withLock({ $0 }) {
            catchUpStarted.fulfill()
            await releaseCatchUp.wait()
          }
          return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
        case "/api/indicators":
          return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
        case "/api/realtime/token" where request.httpMethod == "GET":
          return ChatHTTPResponse(
            status: 401, errorCode: "UNAUTHORIZED", message: "No live updates")
        default: throw URLError(.unsupportedURL)
        }
      }
      let cache = cacheDirectory.cache(
        scope: ChatCacheScope(
          apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace"))
      try await ChatSync(client: fixture.client, cache: cache).prefetchThreadList()
      cachePrimed.withLock { $0 = true }
      let store = WorkspaceStore(
        client: fixture.client, webURL: fixture.baseURL, cache: cache)
      defer {
        let closing = store.close()
        releaseCatchUp.open()
        await closing.value
      }
      let startup = Task { await store.start(userID: "user", workspaceID: "workspace") }
      await fulfillment(of: [catchUpStarted], timeout: 2)
      XCTAssertEqual(store.list.threads.map(\.title), ["Cached chat"])

      var closing: Task<Void, Never>?
      if cancelStartup {
        startup.cancel()
      } else {
        closing = store.close()
      }
      releaseCatchUp.open()
      await startup.value
      await closing?.value

      XCTAssertEqual(store.list.threads.map(\.title), ["Cached chat"])
    }
  }
}
