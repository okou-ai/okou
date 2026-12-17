import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ConversationActivitySummaryTests: XCTestCase {
  func testWithheldSharingRequestsNoSummaryAndTheNextRefreshAsksAgain() async throws {
    let thread = ConversationHistoryFixture.threadID
    let run = "60000000-0000-4000-8000-0000000000a1"
    let record = SharingRecord()
    let requested = expectation(description: "The refresh requested the Run's summary")
    let fixture = ChatHTTPFixture.api { request in
      let runID = try activitySummaryRequestRunID(request, threadID: thread)
      record.requested.withLock { $0.append(runID) }
      requested.fulfill()
      return ChatHTTPResponse(body: #"{"runId":"\#(runID)","status":"ineligible","messages":[]}"#)
    }
    let scheduled = expectation(description: "The Run's summary scheduled its refresh")
    scheduled.assertForOverFulfill = false
    let clock = ConnectorPollingClock(didSchedule: { _ in scheduled.fulfill() })
    let lifecycleTasks = LifecycleTasks()
    let summary = ConversationActivitySummary(
      sync: ChatSync(client: fixture.client), threadID: thread, graph: makeTestWorkspaceGraph(),
      didRequireUpgrade: { _ in XCTFail("A withheld summary must not require an upgrade") },
      sharesContent: { record.shares.withLock { $0 } }, sleep: clock.sleep,
      lifecycleTasks: lifecycleTasks)
    // close() cancels the summary's polling; await its owned Tasks so none outlives this case.
    defer {
      summary.close()
      await lifecycleTasks.close().value
    }

    summary.demand(run)
    let withheld = try await summary.store.get(summary.value).value
    XCTAssertNil(withheld)
    XCTAssertEqual(record.requested.withLock { $0 }, [])

    // Sharing allowed later applies to the Run's next refresh, not a remembered refusal.
    record.shares.withLock { $0 = true }
    await fulfillment(of: [scheduled], timeout: 3)
    clock.advance(.seconds(15))
    await fulfillment(of: [requested], timeout: 3)
    let refreshed = try await summary.store.get(summary.value).value
    XCTAssertEqual(refreshed?.summary.runId, run)
    XCTAssertEqual(record.requested.withLock { $0 }, [run])
  }
}

/// The activity summary API reads one Run's summary in a POST to the Run's thread.
private func activitySummaryRequestRunID(_ request: URLRequest, threadID: String) throws
  -> String
{
  guard
    matchesChatRequest(
      request, method: "POST", path: "/api/chat-threads/\(threadID)/activity-summary"),
    let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
    body.count == 1, let runID = body["runId"], isAPIUUID(runID)
  else { throw URLError(.unsupportedURL) }
  return runID
}
