import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatThreadPinTests: XCTestCase {
  func testMovingAPinWritesItsNewRankAndTheSidebarKeepsTheConfirmedOrder() async throws {
    let fixture = PinOrderFixture()
    let store = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, readRetrySleep: { _ in })
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.list.refresh()
    await store.projects.activate()
    let first = PinOrderFixture.id(1)
    let second = PinOrderFixture.id(2)
    let third = PinOrderFixture.id(3)
    XCTAssertEqual(try pinnedRows(store), [first, second, third])
    let initial = try store.sidebar.stateStore.get(store.sidebar.presentation)
    XCTAssertEqual(initial.pinNeighbors(of: second), .init(above: first, below: third))

    await store.list.movePinned(third, beside: first, placement: .before)
    XCTAssertEqual(fixture.writes.map(\.threadID), [third])
    XCTAssertEqual(fixture.writes.last?.pinOrder, "Zz")
    XCTAssertNotNil(UUID(uuidString: try XCTUnwrap(fixture.writes.last?.eventID)))
    XCTAssertEqual(try pinnedRows(store), [third, first, second])
    XCTAssertNil(store.list.error)

    // Down from the top lands between the next two pins; refresh keeps the confirmed rank.
    await store.list.movePinned(third, beside: first, placement: .after)
    XCTAssertEqual(fixture.writes.last?.pinOrder, "a0V")
    await store.list.refresh(waitForCurrent: true)
    XCTAssertEqual(try pinnedRows(store), [first, third, second])
    let moves = fixture.writes
    XCTAssertEqual(moves.map(\.threadID), [third, third])
    XCTAssertEqual(Set(moves.compactMap { UUID(uuidString: $0.eventID) }).count, 2)
  }

  func testProjectPinsKeepTheirNeighborsAndConfirmedOrderAcrossDisclosure() async throws {
    let fixture = PinOrderFixture()
    let store = fixture.http.workspace()
    defer { await store.close().value }
    await store.list.refresh()
    await store.projects.activate()
    let project = PinOrderFixture.project
    let first = PinOrderFixture.id(4)
    let second = PinOrderFixture.id(5)
    let initial = try store.graph.get(store.sidebar.presentation)
    let group = try XCTUnwrap(initial.projects.first)
    XCTAssertNil(group.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(
      initial.pinNeighbors(of: second), .init(above: first, below: nil, projectID: project))

    store.projects.toggle(project)
    let opened = try XCTUnwrap(group.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(opened.threadIDs, [first, second])
    store.selectChat(second)
    store.projects.toggle(project)
    await store.list.movePinned(second, beside: first, placement: .before, projectID: project)
    await store.list.refresh(waitForCurrent: true)
    let updated = try store.graph.get(store.sidebar.presentation)
    XCTAssertEqual(fixture.writes.map(\.threadID), [second])
    XCTAssertEqual(
      updated.pinNeighbors(of: second), .init(above: nil, below: first, projectID: project))
    XCTAssertEqual(try pinnedRows(store), (1...3).map(PinOrderFixture.id))
    store.projects.toggle(project)
    let reopened = try XCTUnwrap(
      updated.projects.first?.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(reopened.threadIDs, [second, first])
    XCTAssertEqual(store.selectedThreadID, second)
  }

  private func pinnedRows(_ store: WorkspaceStore) throws -> [String] {
    try store.sidebar.stateStore.get(store.sidebar.presentation).chats.threads
      .filter { store.sidebar.row(for: $0).marks.isPinned }.map(\.id)
  }
}

/// Workspace and project pins confirm each rank write through the event stream.
private final class PinOrderFixture: Sendable {
  struct Write: Decodable, Sendable {
    var threadID = ""
    let pinOrder: String
    let eventId: String
    var eventID: String { eventId }

    enum CodingKeys: CodingKey { case pinOrder, eventId }
  }
  struct Server: Sendable {
    var writes: [Write] = []
    var events: [String] = []
  }
  final class ServerBox: Sendable { let value = Mutex(Server()) }
  static let project = "69000000-0000-4000-8000-000000000200"
  private let server: ServerBox
  var writes: [Write] { server.value.withLock { $0.writes } }
  let http: ChatHTTPFixture

  static func id(_ value: Int) -> String {
    "69000000-0000-4000-8000-\(String(format: "%012d", value))"
  }

  init() {
    let state = ServerBox()
    server = state
    http = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      }
      let path = request.url?.path ?? ""
      switch (request.httpMethod, path) {
      case ("GET", "/api/projects/snapshot"):
        return ChatHTTPResponse(
          body:
            "{\"latestEventId\":null,\"latestSeqId\":0,\"projects\":[{\"id\":\"\(Self.project)\",\"name\":\"Launch\",\"createdAt\":\"2026-11-10T00:00:00Z\",\"updatedAt\":\"2026-11-10T00:00:00Z\"}]}"
        )
      case ("GET", "/api/chat-threads/snapshot"):
        // Chats 4 and 5 are the project's; their ranks sit after the workspace pins.
        let rows = (1...5).map { index in
          let project = index > 3 ? "\"\(Self.project)\"" : "null"
          return """
            {"id":"\(Self.id(index))",
            "title":"Pin \(index)","projectId":\(project),
            "createdAt":"2026-11-11T00:00:00Z","updatedAt":"2026-11-11T00:00:00Z",
            "sortAt":"2026-11-11T00:0\(index):00Z","pinnedAt":"2026-11-11T00:00:00Z",
            "archived":false,"renamedAt":null,"pinOrder":"a\(index > 3 ? index + 1 : index - 1)"}
            """
        }
        return ChatHTTPResponse.threadSnapshot(
          archive:
            "{\"chatThreads\":[\(rows.joined(separator: ","))]}"
        )
      case ("GET", "/api/chat-threads/events"):
        let since = try listEventsCursor(request, path: "/api/chat-threads/events")
        let events = state.value.withLock { Array($0.events.dropFirst(since)) }
        return ChatHTTPResponse(
          body: "{\"events\":[\(events.joined(separator: ","))],\"hasMore\":false}")
      case ("GET", "/api/indicators"):
        return ChatHTTPResponse(body: "{\"threads\":{},\"unreadAt\":{}}")
      default:
        guard request.httpMethod == "POST",
          let threadID = (1...5).map(Self.id).first(where: {
            path == "/api/chat-threads/\($0)/pin-order"
          })

        else { throw URLError(.unsupportedURL) }
        var write = try JSONDecoder().decode(Write.self, from: chatRequestBody(request))
        write.threadID = threadID
        state.value.withLock { state in
          state.writes.append(write)
          state.events.append(
            """
            {"id":"\(write.eventID)","seqId":\(state.events.count + 1),"kind":"sort_touched","chatThreadId":"\(write.threadID)","pinOrder":"\(write.pinOrder)","createdAt":"2026-11-11T01:00:00Z"}
            """)
        }
        return ChatHTTPResponse(status: 204, body: "")
      }
    }
  }
}
