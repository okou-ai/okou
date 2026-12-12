import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ProjectReadingTests: XCTestCase {
  func testProjectMembershipSurvivesHTTPSynchronizationAndReopenedCache() async throws {
    let thread = "30000000-0000-4000-8000-000000000001"
    let project = "30000000-0000-4000-8000-000000000071"
    let leave = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(thread)","title":"Planning","createdAt":"2026-11-02T00:00:00Z","updatedAt":"2026-11-02T00:00:00Z","sortAt":"2026-11-02T00:00:00Z"}],"latestEventId":"30000000-0000-4000-8000-000000000011","latestSeqId":1}
            """)
      case "/api/chat-threads/events":
        func membership(_ sequence: Int, _ projectJSON: String) -> String {
          """
          {"id":"30000000-0000-4000-8000-00000000001\(sequence)","seqId":\(sequence),"kind":"project_updated","chatThreadId":"\(thread)","projectId":\(projectJSON),"createdAt":"2026-11-02T01:00:00Z"}
          """
        }
        var events = [membership(2, try JSONEncoder().encodeString(project))]
        if leave.withLock({ $0 }) { events.append(membership(3, "null")) }
        return try listEventsResponse(request, path: "/api/chat-threads/events", events: events)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "project-reader", workspaceID: "project-workspace")
    let cache = directory.cache(scope: scope)
    try await cache.replaceThreadList(
      snapshot: Data(#"{"chatThreads":[]}"#.utf8),
      cursor: ChatCacheCursor(eventID: nil, seqID: 0), events: [])
    let service = ChatSync(client: fixture.client, cache: cache)
    let previousCache = await service.cachedThreads()
    XCTAssertNil(previousCache)
    let members = try await service.threads()
    XCTAssertEqual(members.first?.projectId, project)
    XCTAssertEqual(members.first?.sortAt, ISO8601DateFormatter().date(from: "2026-11-02T00:00:00Z"))
    let restarted = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let cached = await restarted.cachedThreads()
    XCTAssertEqual(cached?.first?.projectId, project)
    leave.withLock { $0 = true }
    let unassigned = try await restarted.threads()
    XCTAssertNil(unassigned.first?.projectId)
  }
}
