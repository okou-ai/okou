import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RecommendedFollowupTests: XCTestCase {
  func testCompletedTurnRequestsItsKeyOnceAndHidesTheFollowupAfterANewMessage() async throws {
    let run = "60000000-0000-4000-8000-0000000000a1"
    let input = ConversationHistoryFixture.id(1)
    let path = "/api/chat-threads/\(ConversationHistoryFixture.threadID)/followup"
    let fixture = ConversationHistoryFixture(
      rows: [
        try followupRow(1, type: "input.prompt", run: run),
        try followupRow(2, type: "output.message", run: run, content: "Here is the summary.")
      ],
      followup: { request in
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body, ["userEventId": input])
        return ChatHTTPResponse(
          body: """
            {"userEventId":"\(input)","followup":{"prompt":"Turn this into slides","kind":"generate","generationType":"presentation"},"status":"available"}
            """)
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let followup = conversation.recommendedFollowup
    func followupRequests() -> Int {
      fixture.requests.values.withLock { $0.filter { $0 == "POST " + path }.count }
    }

    await conversation.refresh()
    // The latest run is still running, so resolving the follow-up has nothing to request.
    XCTAssertNil(conversation.currentTranscript.followupKey)
    let running = try await conversation.graph.get(followup.value).value
    XCTAssertNil(running)
    XCTAssertEqual(followupRequests(), 0)

    fixture.append(try followupRow(3, type: "run.completed", run: run))
    await conversation.refresh()
    XCTAssertEqual(conversation.currentTranscript.followupKey, input)
    let source = try await conversation.graph.get(followup.value).value
    let shown = ConversationRecommendedFollowup.source(
      source, for: conversation.currentTranscript.followupKey)
    XCTAssertEqual(
      shown?.followups,
      [.init(prompt: "Turn this into slides", kind: .generate, generationType: .presentation)])
    XCTAssertEqual(followupRequests(), 1)

    let host = UIHostingController(rootView: MentionComposerHarness(state: conversation.composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let prompt = try XCTUnwrap(shown?.followups.first?.prompt)
    conversation.composer.editor.selectOrAppendText(prompt)
    XCTAssertEqual(conversation.draft, prompt)
    await conversation.send()
    struct Sent: Decodable {
      let prompt: String
      let threadId: String
    }
    let messages = fixture.requests.sentMessages.withLock { $0 }
    XCTAssertEqual(messages.count, 1)
    let body = try XCTUnwrap(messages.first)
    let sent = try JSONDecoder().decode(Sent.self, from: body)
    XCTAssertEqual(sent.prompt, prompt)
    XCTAssertEqual(sent.threadId, ConversationHistoryFixture.threadID)
    XCTAssertEqual(followupRequests(), 1)
    XCTAssertNil(
      ConversationRecommendedFollowup.source(
        source, for: conversation.currentTranscript.followupKey))
  }

  func testClosingCancelsTheInFlightRequestAndRetiresTheRead() async throws {
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let started = expectation(description: "The follow-up request reached HTTP")
    let cancelled = expectation(description: "Closing cancelled the follow-up request")
    let thread = ConversationHistoryFixture.threadID
    let input = ConversationHistoryFixture.id(1)
    let fixture = ChatHTTPFixture.api { request in
      guard try followupRequestEventID(request, threadID: thread) == input else {
        throw URLError(.unsupportedURL)
      }
      started.fulfill()
      await gate.wait()
      if Task.isCancelled { cancelled.fulfill() }
      return ChatHTTPResponse(
        body: #"{"userEventId":"\#(input)","followup":null,"status":"ineligible"}"#)
    }
    let followup = ConversationRecommendedFollowup(
      sync: ChatSync(client: fixture.client), threadID: thread,
      graph: makeTestWorkspaceGraph(),
      didRequireUpgrade: { _ in XCTFail("A cancelled read must not require an upgrade") },
      sharesContent: { true })
    defer { followup.close() }

    followup.demand(input)
    let original = try followup.store.get(followup.value)
    await fulfillment(of: [started], timeout: 3)
    followup.close()
    await fulfillment(of: [cancelled], timeout: 3)
    guard case .failure = await original.result else {
      return XCTFail("Closing must cancel the original request Task")
    }
    // A closed owner neither accepts a new key nor exposes a read.
    followup.demand(ConversationHistoryFixture.id(2))
    XCTAssertThrowsError(try followup.store.get(followup.value))
  }

  func testWithheldSharingRequestsNoFollowupAndALaterInputAsksAgain() async throws {
    let thread = ConversationHistoryFixture.threadID
    let withheld = ConversationHistoryFixture.id(1)
    let allowed = ConversationHistoryFixture.id(3)
    let record = SharingRecord()
    let fixture = ChatHTTPFixture.api { request in
      let id = try followupRequestEventID(request, threadID: thread)
      record.requested.withLock { $0.append(id) }
      return ChatHTTPResponse(
        body: #"{"userEventId":"\#(id)","followup":null,"status":"ineligible"}"#)
    }
    let followup = ConversationRecommendedFollowup(
      sync: ChatSync(client: fixture.client), threadID: thread,
      graph: makeTestWorkspaceGraph(),
      didRequireUpgrade: { _ in XCTFail("A withheld follow-up must not require an upgrade") },
      sharesContent: { record.shares.withLock { $0 } })
    defer { followup.close() }

    followup.demand(withheld)
    let skipped = try await followup.store.get(followup.value).value
    XCTAssertNil(skipped)
    XCTAssertEqual(record.requested.withLock { $0 }, [])

    // Sharing allowed later applies to the next completed input, not a remembered refusal.
    record.shares.withLock { $0 = true }
    followup.demand(allowed)
    _ = try await followup.store.get(followup.value).value
    XCTAssertEqual(record.requested.withLock { $0 }, [allowed])
  }

  private func followupRow(_ index: Int, type: String, run: String, content: String = "") throws
    -> String
  {
    let payload: [String: Any] =
      type == "input.prompt"
      ? ["userMessage": ["version": 1, "parts": [["type": "text", "text": "Summarize the plan"]]]]
      : ["content": content]
    return try JSONSerialization.string(withJSONObject: [
      "id": ConversationHistoryFixture.id(index),
      "chatThreadId": ConversationHistoryFixture.threadID, "runId": run, "seqId": index,
      "eventType": type, "createdAt": "2026-10-20T00:00:00Z", "payload": payload
    ])
  }
}

/// Whether the account allows sharing, and the follow-up keys the server was asked for.
private final class SharingRecord: Sendable {
  let shares = Mutex(false)
  let requested = Mutex<[String]>([])
}
