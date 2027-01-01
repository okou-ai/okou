import CCState
import ChatData
import ChatDataTestSupport
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatApprovalTests: XCTestCase {
  func testBothMessagesShareTheTimedDecisionAndItsReceipt() async throws {
    let id = UUID()
    let path = "/api/chat/actions/\(id.uuidString.lowercased())"
    let pending = Self.remoteAction(id)
    let receipt = Self.remoteAction(id, status: "approved")
    let posted = expectation(description: "Decision reached the server")
    let release = HTTPResponseGate()
    let decisions = Mutex<[[String: String]]>([])
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: path, query: ["details": "grouped"]) {
        return pending
      }
      guard matchesChatRequest(request, method: "POST", path: path + "/decision")
      else { throw URLError(.unsupportedURL) }
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      decisions.withLock { $0.append(body) }
      posted.fulfill()
      await release.wait()
      return receipt
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    let markdown = MessageMarkdownCache(baseURL: http.baseURL)
    defer {
      release.open()
      chat.close()
      markdown.clear()
      http.session.invalidateAndCancel()
    }
    let approvals = chat.approvals
    approvals.activate()
    let first = approvals.chatAction(id: id)
    let second = approvals.chatAction(id: id)
    let link = "/actions/\(id.uuidString.lowercased())"
    let host = UIHostingController(
      rootView: VStack {
        ForEach(["First", "Second"], id: \.self) { message in
          MessageBodyView(
            text: "\(message)\n\n\(link)", baseURL: http.baseURL, markdown: markdown,
            actionContext: .init(threadID: storeThreadID), approvals: approvals, loadsActions: true)
        }
      })
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    try await waitForBusinessResult(watching: first.presentation, in: approvals.stateStore) {
      first.current.canDecide
    }
    let earlier = try XCTUnwrap(second.current.review)
    first.select("24h", for: try XCTUnwrap(first.current.review))
    for card in [first, second] {
      XCTAssertNil(card.current.inlineReview)
      XCTAssertEqual(card.current.allowTitle, String(localized: "Allow for 24 hours"))
    }
    let origin = UUID()
    let other = UUID()
    XCTAssertNil(second.decide(earlier, allow: true, control: other))
    let competing = try XCTUnwrap(second.current.review)
    let task = try XCTUnwrap(
      first.decide(try XCTUnwrap(first.current.review), allow: true, control: origin))
    await fulfillment(of: [posted], timeout: 3)
    await second.load()
    XCTAssertEqual(first.current.buttonState(for: origin), .submitting)
    XCTAssertEqual(second.current.buttonState(for: other), .disabled)
    second.select("1h", for: competing)
    XCTAssertEqual(second.current.allowTitle, String(localized: "Allow for 24 hours"))
    XCTAssertNil(second.decide(competing, allow: false, control: other))

    release.open()
    _ = await task.value
    for card in [first, second] {
      let display = try approvals.stateStore.get(card.presentation)
      XCTAssertEqual(
        display.summary.status,
        String(localized: "Approved", table: "Approval") + " · "
          + String(localized: "Task queued", table: "Approval"))
      XCTAssertFalse(display.canDecide)
    }
    XCTAssertNil(second.decide(competing, allow: false, control: other))
    XCTAssertEqual(
      decisions.withLock { $0 },
      [["choice": "approve", "duration": "24h", "reviewedPolicy": "1h,24h"]])
  }

  func testAnotherCopyRefreshingPreservesTheDurationOnlyAcrossTemporaryFailures() async throws {
    let id = UUID()
    let path = "/api/chat/actions/\(id.uuidString.lowercased())"
    let pending = Self.remoteAction(id)
    let checking = expectation(description: "Checking status after a temporary failure")
    let release = HTTPResponseGate()
    let status = Mutex((response: pending, hold: false))
    let http = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: path, query: ["details": "grouped"])
      else { throw URLError(.unsupportedURL) }
      let reply = status.withLock { $0 }
      if reply.hold {
        checking.fulfill()
        await release.wait()
      }
      return reply.response
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    defer {
      release.open()
      chat.close()
      http.session.invalidateAndCancel()
    }
    chat.approvals.activate()
    let first = chat.approvals.chatAction(id: id)
    let second = chat.approvals.chatAction(id: id)
    await first.load()
    first.select("24h", for: try XCTUnwrap(first.current.review))
    let earlier = try XCTUnwrap(first.current.review)

    status.withLock {
      $0.response = .init(status: 503, errorCode: "UNAVAILABLE", message: "Offline")
    }
    await second.load()
    XCTAssertEqual(
      first.current.summary.status,
      String(localized: "Unable to load this request.", table: "Approval"))
    XCTAssertFalse(first.current.canDecide)

    status.withLock { $0 = (response: pending, hold: true) }
    let retry = Task { await first.load() }
    await fulfillment(of: [checking], timeout: 3)
    for card in [first, second] {
      XCTAssertEqual(card.current.summary.status, String(localized: "Loading request…"))
      XCTAssertFalse(card.current.canDecide)
    }
    release.open()
    await retry.value
    XCTAssertEqual(second.current.allowTitle, String(localized: "Allow for 24 hours"))
    XCTAssertNil(first.decide(earlier, allow: true, control: UUID()))

    status.withLock {
      $0.response = .init(status: 403, errorCode: "FORBIDDEN", message: "Access lost")
      $0.hold = false
    }
    await second.load()
    XCTAssertFalse(first.current.canDecide)
    status.withLock { $0.response = pending }
    await first.load()
    XCTAssertEqual(second.current.allowTitle, String(localized: "Allow for 1 hour"))
  }

  func testChangedPolicyRequiresNewReviewAndDoesNotAffectAnotherChat() async throws {
    let id = UUID()
    let path = "/api/chat/actions/\(id.uuidString.lowercased())"
    let original = Self.remoteAction(id)
    let revised = Self.remoteAction(id, durations: ["1h"])
    let receipt = Self.remoteAction(id, status: "approved")
    let settled = Mutex(false)
    let decisions = Mutex(0)
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: path, query: ["details": "grouped"]) {
        if settled.withLock({ $0 }) { return receipt }
        return decisions.withLock { $0 == 0 } ? original : revised
      }
      guard matchesChatRequest(request, method: "POST", path: path + "/decision")
      else { throw URLError(.unsupportedURL) }
      decisions.withLock { $0 += 1 }
      return .init(status: 409, errorCode: "CONFLICT", message: "Review policy")
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    let other = http.approvalConversation(threadID: UUID().uuidString)
    defer {
      chat.close()
      other.close()
      http.session.invalidateAndCancel()
    }
    chat.approvals.activate()
    other.approvals.activate()
    let first = chat.approvals.chatAction(id: id)
    let second = chat.approvals.chatAction(id: id)
    let unrelated = other.approvals.chatAction(id: id)
    await first.load()
    await unrelated.load()
    XCTAssertEqual(
      unrelated.current.status, String(localized: "Unable to load this request.", table: "Approval")
    )
    XCTAssertFalse(unrelated.current.canDecide)
    first.select("24h", for: try XCTUnwrap(first.current.review))
    let old = try XCTUnwrap(second.current.review)
    let decision = try XCTUnwrap(first.decide(old, allow: true, control: UUID()))
    _ = await decision.value
    let warning = String(localized: "Options changed. Review before approving.", table: "Approval")
    XCTAssertEqual(second.current.summary.status, warning)
    XCTAssertEqual(second.current.allowTitle, String(localized: "Allow for 1 hour"))

    // Another message loads the revised pending request while the original card stays visible.
    await second.load()
    XCTAssertEqual(first.current.summary.status, warning)
    XCTAssertNil(first.current.inlineReview)
    XCTAssertTrue(first.current.canDecide)
    XCTAssertNil(second.decide(old, allow: true, control: UUID()))

    settled.withLock { $0 = true }
    await first.load()
    XCTAssertEqual(
      second.current.summary.status,
      String(localized: "Approved", table: "Approval") + " · "
        + String(localized: "Task queued", table: "Approval"))
    XCTAssertFalse(second.current.canDecide)
    XCTAssertEqual(decisions.withLock { $0 }, 1)
  }

  func testUnconfirmedInlineApprovalStillRequiresReviewAfterAnotherCopyLoads() async throws {
    let id = UUID()
    let path = "/api/chat/actions/\(id.uuidString.lowercased())"
    let pending = ChatHTTPResponse(
      body: """
        {"actionId":"\(id.uuidString)","schemaVersion":1,"threadId":"\(storeThreadID)",
         "status":"pending","continued":false,"request":{"actionType":"browser.authorize","arguments":{}},
         "dialog":{"title":"Allow cloud browser access?","description":"Use the cloud browser in this chat.",
           "details":[],"reviewRequired":false,"actions":[{"id":"approve","durations":[]},{"id":"deny"}]}}
        """)
    let status = Mutex(pending)
    let decisions = Mutex<[[String: String]]>([])
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: path, query: ["details": "grouped"]) {
        return status.withLock { $0 }
      }
      guard matchesChatRequest(request, method: "POST", path: path + "/decision")
      else { throw URLError(.unsupportedURL) }
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      decisions.withLock { $0.append(body) }
      return .init(status: 503, errorCode: "UNAVAILABLE", message: "Decision unavailable")
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    defer {
      chat.close()
      http.session.invalidateAndCancel()
    }
    chat.approvals.activate()
    let first = chat.approvals.chatAction(id: id)
    await first.load()
    let inline = try XCTUnwrap(first.current.inlineReview)
    let decision = try XCTUnwrap(first.decide(inline, allow: true, control: UUID()))
    _ = await decision.value

    let second = chat.approvals.chatAction(id: id)
    status.withLock { $0 = .init(status: 503, errorCode: "UNAVAILABLE", message: "Offline") }
    await second.load()
    XCTAssertEqual(
      first.current.summary.status,
      String(localized: "Unable to load this request.", table: "Approval"))
    XCTAssertFalse(first.current.canDecide)

    status.withLock { $0 = pending }
    await second.load()
    for card in [first, second] {
      XCTAssertEqual(
        card.current.summary.status,
        String(localized: "Decision unconfirmed. Check the request status.", table: "Approval"))
      XCTAssertNil(card.current.inlineReview)
      XCTAssertTrue(card.current.canDecide)
    }
    XCTAssertNil(second.decide(inline, allow: true, control: UUID()))
    XCTAssertEqual(decisions.withLock { $0 }, [["choice": "approve"]])
  }

  func testDenialRemainsLockedUntilReadbackConfirmsTheReceipt() async throws {
    let id = UUID()
    let path = "/api/chat/actions/\(id.uuidString.lowercased())"
    let pending = Self.remoteAction(id)
    let denied = Self.remoteAction(id, status: "denied")
    let decisions = Mutex<[[String: String]]>([])
    let checking = expectation(description: "Checking the result of the failed request")
    let release = HTTPResponseGate()
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: path, query: ["details": "grouped"]) {
        if decisions.withLock({ $0.isEmpty }) { return pending }
        checking.fulfill()
        await release.wait()
        return denied
      }
      guard matchesChatRequest(request, method: "POST", path: path + "/decision")
      else { throw URLError(.unsupportedURL) }
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      decisions.withLock { $0.append(body) }
      return .init(status: 503, errorCode: "UNAVAILABLE", message: "Decision unavailable")
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    defer {
      release.open()
      chat.close()
      http.session.invalidateAndCancel()
    }
    chat.approvals.activate()
    let first = chat.approvals.chatAction(id: id)
    await first.load()
    let second = chat.approvals.chatAction(id: id)
    let review = try XCTUnwrap(second.current.review)
    let deny = UUID()
    let decision = try XCTUnwrap(first.decide(review, allow: false, control: deny))
    await fulfillment(of: [checking], timeout: 3)
    XCTAssertEqual(first.current.buttonState(for: deny), .submitting)
    XCTAssertNil(second.decide(review, allow: true, control: UUID()))

    release.open()
    _ = await decision.value
    XCTAssertEqual(first.current.buttonState(for: deny), .disabled)
    XCTAssertEqual(second.current.summary.status, String(localized: "Denied"))
    XCTAssertEqual(decisions.withLock { $0 }, [["choice": "deny"]])
  }

  private static func remoteAction(
    _ id: UUID, durations: [String] = ["1h", "24h"], status: String = "pending"
  ) -> ChatHTTPResponse {
    let options = durations.map { "\"\($0)\"" }.joined(separator: ",")
    let actions =
      status == "pending" ? #"{"id":"approve","durations":[\#(options)]},{"id":"deny"}"# : ""
    return .init(
      body: """
        {"actionId":"\(id.uuidString)","schemaVersion":1,"threadId":"\(storeThreadID)",
         "status":"\(status)","continued":\(status == "approved"),
         "request":{"actionType":"remote.access","arguments":{"items":[
           {"deviceId":"\(storeRunID)","service":"control","reason":"Inspect logs","operations":["exec"]}]}},
         "dialog":{"title":"Allow control of Mac?","description":"Inspect logs","details":["Across chats"],
           "groups":[{"type":"group","title":"1 device","icon":"terminal","description":"Run commands",
             "previewCount":4,"items":[{"label":"Mac","icon":"monitor"}]}],
           "reviewRequired":true,"actions":[\(actions)]}}
        """)
  }
}
