import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

extension WorkspaceStore {
  /// Prepare just the composer in tests that do not start sidebar or realtime synchronization.
  func prepareWorkspaceComposer() async {
    prepareWorkspaceComposer(restoring: await readWorkspaceDraft())
  }
}

extension HTTPResponseGate {
  /// Install the cancellation observer before exposing the request to the test.
  func wait(started: XCTestExpectation? = nil, cancelled: XCTestExpectation) async {
    await withTaskCancellationHandler {
      started?.fulfill()
      await wait()
    } onCancel: {
      cancelled.fulfill()
    }
  }
}

let storeThreadID = "40000000-0000-4000-8000-000000000001"
let storeRunID = "40000000-0000-4000-8000-000000000003"
let storeDate = "2026-09-17T10:00:00.000Z"

/// All list fixtures serve a snapshot with an empty event tail. Check shared operations before
/// a scenario can record a request or release a waiter.
func workspaceStoreFixture(
  file: StaticString = #filePath, line: UInt = #line, handler: @escaping ChatHTTPFixture.Handler
) -> ChatHTTPFixture {
  ChatHTTPFixture.api(file: file, line: line) { request in
    let path = request.url?.path ?? ""
    switch path {
    case "/api/chat-threads/snapshot":
      try requireListSnapshotRead(request)
    case "/api/chat-threads/events":
      _ = try listEventsCursor(request, path: path)
    case "/api/indicators",
      "/api/chat-threads/\(storeThreadID)/event-snapshot",
      "/api/chat-threads/\(storeThreadID)/metadata":
      guard matchesChatRequest(request, method: "GET", path: path) else {
        throw URLError(.unsupportedURL)
      }
    case "/api/chat/events/catch-up":
      guard matchesChatRequest(request, method: "POST", path: path) else {
        throw URLError(.unsupportedURL)
      }
    default: break
    }
    return try await handler(request)
  }
}

func historyEvent(
  sequence: Int, type: String, payload: String = "null", id: String? = nil,
  runID: String? = storeRunID, revokesEventID: String? = nil, threadID: String = storeThreadID
) -> String {
  """
  {"id":"\(id ?? storeEventID(sequence))","chatThreadId":"\(threadID)","runId":\(runID.map { "\"\($0)\"" } ?? "null"),"revokesEventId":\(revokesEventID.map { "\"\($0)\"" } ?? "null"),"contextType":null,"contextId":null,"runEventSequenceNumber":null,"runEventId":null,"seqId":\(sequence),"createdAt":"\(storeDate)","eventType":"\(type)","payload":\(payload)}
  """
}

func emptyConnectorSync(_ request: URLRequest) throws -> ChatHTTPResponse {
  let path = "/api/connector-sync"
  let reset = matchesChatRequest(request, method: "GET", path: path)
  guard
    reset
      || matchesChatRequest(
        request, method: "GET", path: path, query: ["accountsSince": "0", "permissionsSince": "0"])
  else { throw URLError(.unsupportedURL) }
  let page = #"{"throughSeq":0,"reset":\#(reset),"upserts":[],"deletes":[]}"#
  return ChatHTTPResponse(
    body: """
      {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
      "accounts":\(page),"permissions":\(page)}
      """)
}

func historyPage(rows: [String], lastSequence: Int) -> ChatHTTPResponse {
  ChatHTTPResponse(
    body: """
      {"rows":[\(rows.joined(separator: ","))],"cursor":{"lastEventId":"\(storeEventID(lastSequence))","lastSeqId":\(lastSequence)},"hasMore":false}
      """)
}

/// A chat with one durable answer serves only the rows following the caller's validated cursor.
func answerHistoryPage(_ request: URLRequest) throws -> ChatHTTPResponse {
  let page = try requireChatEventRowsRequest(request, threadID: storeThreadID) {
    $0 == 1 ? storeEventID(1) : nil
  }
  let answer = historyEvent(sequence: 1, type: "output.message", payload: #"{"content":"Answer"}"#)
  return historyPage(rows: page.after == 0 ? [answer] : [], lastSequence: 1)
}

func storeEventID(_ sequence: Int) -> String {
  String(format: "50000000-0000-4000-8000-%012d", sequence)
}

func threadSnapshot(title: String, threadIDs: [String] = [storeThreadID], hasDraft: Bool = false)
  -> ChatHTTPResponse
{
  let threads = threadIDs.map { id in
    """
    {"id":"\(id)","title":"\(title)","hasDraft":\(hasDraft),"sortAt":"\(storeDate)","createdAt":"\(storeDate)","updatedAt":"\(storeDate)","pinnedAt":null,"renamedAt":null,"archived":false,"selectedModel":"gpt-5.6-sol","serviceTier":null,"computerUseHostId":null,"cloudBrowserEnabled":false}
    """
  }
  return ChatHTTPResponse.threadSnapshot(
    archive: """
      {"chatThreads":[\(threads.joined(separator: ","))]}
      """)
}

func missingHistorySnapshot() -> ChatHTTPResponse {
  ChatHTTPResponse(
    status: 404,
    body: "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}")
}
