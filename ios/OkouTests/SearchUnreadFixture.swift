import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Observation
import Synchronization
import XCTest

@testable import Okou

func query(_ request: URLRequest, _ name: String) -> String? {
  request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?
    .queryItems?.first { $0.name == name }?.value
}

/// Search also lists workflows and syncs the personal directory; the fixtures answer both with
/// nothing, so each test exercises only the message search it is about.
func emptySearchResources(_ request: URLRequest) throws -> ChatHTTPResponse? {
  switch request.url?.path {
  case "/api/workflows":
    guard matchesChatRequest(request, method: "GET", path: "/api/workflows") else {
      throw URLError(.unsupportedURL)
    }
    return ChatHTTPResponse(body: "[]")
  case "/api/artifacts/sync":
    var parameters = query(request, "since").map { ["since": $0] } ?? [:]
    parameters["favoritesSince"] = "-1"
    guard matchesChatRequest(request, method: "GET", path: "/api/artifacts/sync", query: parameters)
    else { throw URLError(.unsupportedURL) }
    return ChatHTTPResponse(
      body: """
        {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
        "reset":true,"throughSeq":0,"more":false,"upserts":[],"deletes":[]}
        """)
  default: return nil
  }
}

func searchResponse(content: String) -> ChatHTTPResponse {
  let range = (content as NSString).range(of: "needle")
  let start = range.location == NSNotFound ? 0 : range.location
  let end = range.location == NSNotFound ? min(3, content.utf16.count) : NSMaxRange(range)
  let text = try! JSONEncoder().encodeString(content)
  return ChatHTTPResponse(
    body: """
      {"results":[{"chatThreadId":"\(SearchUnreadFixture.id(2))","matchedMessage":{"chatThreadId":"\(SearchUnreadFixture.id(2))","role":"assistant","content":\(text),"createdAt":"2026-10-19T12:00:00Z","seqId":5,"runId":null},"matchedRanges":[{"start":\(start),"end":\(end)}]}]}
      """)
}

final class SearchUnreadFixture: Sendable {
  static let timestamp = "2026-10-19T12:00:00Z"
  static let nextTimestamp = "2026-10-19T12:01:00Z"
  struct State {
    var unread: Set<Int> = [1, 2, 3, 5]
    var marker = SearchUnreadFixture.timestamp
    var firstChatActive = true
    var failWrites = false
    var failNextRead = false
    var dropReadResponse = false
    var dropUnreadResponse = false
    var writes: [String] = []
    var readEvents: [String?] = []
    var bulkReadGate: HTTPResponseGate?
    var bulkReadStarted: (@Sendable () -> Void)?
    var readGate: HTTPResponseGate?
    var readStarted: (@Sendable () -> Void)?
    var readCancelled: (@Sendable () -> Void)?
    var readFinished: (@Sendable () -> Void)?
    var indicatorsGate: HTTPResponseGate?
    var indicatorsStarted: (@Sendable () -> Void)?
    var historyOffline = false
    var historyGate: HTTPResponseGate?
    var historyStarted: (@Sendable () -> Void)?
  }
  final class LockedState: Sendable { let value = Mutex(State()) }
  let state: LockedState
  let http: ChatHTTPFixture
  init(onUnhandledRequest: @escaping @Sendable (String) -> Void = { XCTFail($0) }) {
    let state = LockedState()
    self.state = state
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { [state] request in
      if let empty = try emptySearchResources(request) { return empty }
      let path = request.url?.path ?? ""
      switch (request.httpMethod, path) {
      case ("GET", "/api/connector-sync"):
        return try emptyConnectorSync(request)
      case ("GET", "/api/feature-switches/enabled"):
        return ChatHTTPResponse(body: "{\"enabled\":[]}")
      case ("GET", "/api/chat/search"):
        return searchResponse(content: "A matching needle in another conversation")
      case ("GET", "/api/chat-threads/snapshot"):
        let threads = (1...40).map { index in
          """
          {"id":"\(Self.id(index))","title":"Chat \(index)","createdAt":"\(Self.timestamp)","updatedAt":"\(Self.timestamp)","sortAt":"\(Self.timestamp)","pinnedAt":null,"renamedAt":null,"muted":\(index == 3),"archived":\(index == 5)}
          """
        }.joined(separator: ",")
        return ChatHTTPResponse.threadSnapshot(
          archive: "{\"chatThreads\":[\(threads)]}")
      case ("GET", "/api/chat-threads/events"):
        return try ChatHTTPResponse.emptyThreadChanges(request)
      case ("GET", "/api/indicators"):
        let gate = state.value.withLock { value -> HTTPResponseGate? in
          let gate = value.indicatorsGate
          value.indicatorsGate = nil
          value.indicatorsStarted?()
          value.indicatorsStarted = nil
          return gate
        }
        if let gate { await gate.wait() }
        return state.value.withLock { value in
          var indicators = value.unread.filter { !value.firstChatActive || $0 != 1 }.sorted().map {
            "\"\(Self.id($0))\":\"unread\""
          }
          if value.firstChatActive { indicators.append("\"\(Self.id(1))\":\"active\"") }
          let timestamps = value.unread.sorted().map { "\"\(Self.id($0))\":\"\(value.marker)\"" }
            .joined(separator: ",")
          return ChatHTTPResponse(
            body:
              "{\"threads\":{\(indicators.joined(separator: ","))},\"unreadAt\":{\(timestamps)}}"
          )
        }
      case ("POST", "/api/chat-thread-unreads/mark-read"):
        guard (try? JSONSerialization.jsonObject(with: chatRequestBody(request))) is [String: Any]
        else { throw URLError(.unsupportedURL) }
        let gate = state.value.withLock { value -> HTTPResponseGate? in
          let gate = value.bulkReadGate
          value.bulkReadGate = nil
          value.bulkReadStarted?()
          value.bulkReadStarted = nil
          return gate
        }
        if let gate { await gate.wait() }
        return try state.value.withLock { value in
          if value.failWrites {
            throw URLError(.cannotConnectToHost)
          }
          value.unread.formIntersection([3])
          return ChatHTTPResponse(status: 204, body: "")
        }
      default:
        return try await Self.threadResponse(request, path: path, state: state)
      }
    }
  }
  private static func threadResponse(
    _ request: URLRequest, path: String, state: LockedState
  ) async throws -> ChatHTTPResponse {
    guard path.hasPrefix("/api/chat-threads/") else { throw URLError(.unsupportedURL) }
    let id = String(path.dropFirst("/api/chat-threads/".count).prefix(36))
    guard let number = Int(id.suffix(12)), (1...40).contains(number), id == Self.id(number)
    else { throw URLError(.unsupportedURL) }
    let threadPath = "/api/chat-threads/\(id)"
    switch (request.httpMethod, path) {
    case ("POST", threadPath + "/mark-read"), ("POST", threadPath + "/mark-unread"):
      let read = path == threadPath + "/mark-read"
      let eventID = query(request, "throughEventId")
      if let eventID {
        guard read, number == 1, [rowID(161), rowID(163)].contains(eventID) else {
          throw URLError(.unsupportedURL)
        }
      }
      let (gate, cancelled, finished) = state.value.withLock { value in
        let gate = read ? value.readGate : nil
        let cancelled = read ? value.readCancelled : nil
        let finished = read ? value.readFinished : nil
        if read {
          value.readGate = nil
          value.readCancelled = nil
          value.readFinished = nil
          value.readStarted?()
          value.readStarted = nil
        }
        return (gate, cancelled, finished)
      }
      defer { finished?() }
      if let gate {
        await withTaskCancellationHandler {
          await gate.wait()
        } onCancel: {
          cancelled?()
        }
      }
      let response = state.value.withLock { value in
        if read && value.failNextRead {
          value.failNextRead = false
          return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Try later\"}}")
        }
        if value.failWrites {
          return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Try later\"}}")
        }
        value.writes.append(read ? "read" : "unread")
        guard read else {
          value.unread.insert(number)
          return ChatHTTPResponse.noReadMarker
        }
        value.readEvents.append(eventID)
        let through = eventID == rowID(161) ? timestamp : value.marker
        if through == value.marker { value.unread.remove(number) }
        return ChatHTTPResponse(body: #"{"lastReadAt":"\#(through)"}"#)
      }
      if state.value.withLock({ read ? $0.dropReadResponse : $0.dropUnreadResponse }) {
        throw URLError(.networkConnectionLost)
      }
      return response
    case ("POST", threadPath + "/usage"):
      try requireRunUsageRequest(request, threadID: id, runIDs: [rowID(162)])
      return ChatHTTPResponse(body: #"{"runs":[]}"#)
    case ("GET", threadPath + "/event-snapshot"):
      return missingHistorySnapshot()
    case ("GET", threadPath + "/event-rows"):
      return try await historyResponse(request, id: id, state: state)
    case ("GET", threadPath):
      return ChatHTTPResponse.noReadMarker
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func historyResponse(
    _ request: URLRequest, id: String, state: LockedState
  ) async throws -> ChatHTTPResponse {
    let gate = state.value.withLock { value -> HTTPResponseGate? in
      let gate = value.historyGate
      value.historyGate = nil
      value.historyStarted?()
      value.historyStarted = nil
      return gate
    }
    if let gate { await gate.wait() }
    let count = state.value.withLock { $0.marker == nextTimestamp ? 163 : 161 }
    let (after, limit) = try requireChatEventRowsRequest(request, threadID: id) { sequence in
      (1...count).contains(sequence) ? rowID(sequence) : nil
    }
    if state.value.withLock({ $0.historyOffline }) { throw URLError(.secureConnectionFailed) }
    let last = min(count, after + limit)
    let rows = (after..<last).map { index in
      let sequence = index + 1
      let terminal = sequence == 161 || sequence == 163
      let time = sequence > 161 ? nextTimestamp : timestamp
      let run = sequence > 161 ? rowID(162) : "62000000-0000-4000-8000-999999999999"
      return """
        {"id":"\(rowID(sequence))","chatThreadId":"\(id)","seqId":\(sequence),"runId":\(terminal || sequence == 162 ? "\"\(run)\"" : "null"),"createdAt":"\(time)","eventType":"\(terminal ? "run.completed" : "output.message")","payload":\(terminal ? "null" : "{\"content\":\"History message \(sequence)\"}")}
        """
    }.joined(separator: ",")
    return ChatHTTPResponse(
      body: """
        {"rows":[\(rows)],"cursor":{"lastEventId":"\(rowID(last))","lastSeqId":\(last)},"hasMore":\(last < count)}
        """)
  }

  @MainActor func workspace() -> WorkspaceStore {
    http.workspace()
  }
  static func id(_ index: Int) -> String { String(format: "62000000-0000-4000-8000-%012d", index) }
  static func rowID(_ index: Int) -> String {
    String(format: "63000000-0000-4000-8000-%012d", index)
  }
}
