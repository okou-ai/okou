import ChatData
import ChatDataTestSupport
import ChatDomain
import Observation
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSearchResourceTests: XCTestCase {
  func testSearchTintsOnlyTheMatchedColorEmoji() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat/search", query: ["keyword": "📋 12 🗞️"])
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: """
          {"results":[{"chatThreadId":"thread","matchedMessage":{"chatThreadId":"thread",
          "role":"assistant","content":"📋 12 🗞️ 📋","createdAt":"2026-10-19T12:00:00Z","seqId":5},
          "matchedRanges":[{"start":0,"end":2},{"start":3,"end":5},{"start":6,"end":9}]}]}
          """)
    }
    let results = try await ChatSync(client: fixture.client).searchMessages(keyword: "📋 12 🗞️")
    let snippet = try XCTUnwrap(results.first).displaySnippet
    let tinted = snippet.runs.filter { $0.backgroundColor == OkouColor.brandSubtle }
    XCTAssertEqual(tinted.map { String(snippet[$0.range].characters) }, ["📋", "🗞️"])
    XCTAssertEqual(String(snippet.characters), "… 📋 12 🗞️ 📋 …")
  }

  func testSearchDebounceReplacementClearingDismissalAndWorkspaceIsolation() async throws {
    let started = expectation(description: "Old search started")
    let cancelled = expectation(description: "The old search handler observed cancellation")
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let seen = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      if let empty = try emptySearchResources(request) { return empty }
      XCTAssertEqual(
        request.value(forHTTPHeaderField: "Authorization"), "Bearer local-test-session")
      guard let keyword = query(request, "keyword"),
        matchesChatRequest(
          request, method: "GET", path: "/api/chat/search", query: ["keyword": keyword])
      else { throw URLError(.unsupportedURL) }
      seen.withLock { $0.append(keyword) }
      if keyword == "old" {
        started.fulfill()
        await gate.wait()
        XCTAssertTrue(Task.isCancelled)
        cancelled.fulfill()
      }
      return searchResponse(content: keyword)
    }
    let search = ChatSearchStore(
      sync: ChatSync(client: fixture.client), graph: makeTestWorkspaceGraph(), didFail: { _ in })
    defer { search.close() }
    search.present()
    search.updateQuery("discarded")
    let discarded = try search.stateStore.get(search.messagesValue)
    search.updateQuery("old")
    let old = try search.stateStore.get(search.messagesValue)
    addTeardownBlock { @MainActor in
      search.close()
      gate.open()
      _ = await discarded.result
      _ = await old.result
    }
    await fulfillment(of: [started], timeout: 2)
    search.updateQuery("new")
    let newest = try await search.stateStore.get(search.messagesValue).value
    XCTAssertEqual(newest.first?.matchedMessage.content, "new")
    gate.open()
    await fulfillment(of: [cancelled], timeout: 2)
    let retained = try await search.stateStore.get(search.messagesValue).value
    XCTAssertEqual(retained.first?.matchedMessage.content, "new")
    XCTAssertFalse(seen.withLock { $0.contains("discarded") })
    search.updateQuery("")
    let cleared = try await search.stateStore.get(search.messagesValue).value
    XCTAssertTrue(cleared.isEmpty)
    search.updateQuery("closed")
    let dismissed = try search.stateStore.get(search.messagesValue)
    search.dismiss()
    _ = await dismissed.result
    XCTAssertFalse(search.isPresented)
    let afterDismissal = try await search.stateStore.get(search.messagesValue).value
    XCTAssertTrue(afterDismissal.isEmpty)

    let fresh = SearchUnreadFixture().workspace()
    defer { fresh.close() }
    let freshResults = try await fresh.search.stateStore.get(fresh.search.messagesValue).value
    XCTAssertTrue(freshResults.isEmpty)
    XCTAssertFalse(fresh.search.isPresented)
    XCTAssertTrue(fresh.search.query.isEmpty)
  }

  func testRetryRepeatsOnlyTheFailedQueryAndPublishesItsResult() async throws {
    let attempts = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      if let empty = try emptySearchResources(request) { return empty }
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat/search", query: ["keyword": "retry"])
      else { throw URLError(.unsupportedURL) }
      let first = attempts.withLock {
        $0 += 1
        return $0 == 1
      }
      return first
        ? ChatHTTPResponse(status: 400, errorCode: "BAD_REQUEST", message: "Invalid search")
        : searchResponse(content: "Recovered")
    }
    let search = ChatSearchStore(
      sync: ChatSync(client: fixture.client), graph: makeTestWorkspaceGraph(), didFail: { _ in })
    defer { search.close() }
    search.present()
    search.updateQuery("retry")
    do {
      _ = try await search.stateStore.get(search.messagesValue).value
      XCTFail("The failed search must retain its HTTP error")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 400)
    }
    search.retry()
    let recovered = try await search.stateStore.get(search.messagesValue).value
    XCTAssertEqual(recovered.map(\.matchedMessage.content), ["Recovered"])
    XCTAssertEqual(attempts.withLock { $0 }, 2)
  }

  func testDismissalCancelsEveryInFlightSearchResource() async throws {
    let gates = Dictionary(
      uniqueKeysWithValues: ["/api/chat/search", "/api/workflows", "/api/artifacts/catalog"].map {
        ($0, HTTPResponseGate())
      })
    defer { for gate in gates.values { gate.open() } }
    let pending = expectation(description: "All search resources reached HTTP")
    pending.expectedFulfillmentCount = 3
    let cancelled = expectation(description: "Every original HTTP request observed cancellation")
    cancelled.expectedFulfillmentCount = 3
    let fixture = ChatHTTPFixture.api { request in
      let response: ChatHTTPResponse
      if let empty = try emptySearchResources(request) {
        response = empty
      } else {
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/chat/search", query: ["keyword": "pending"])
        else { throw URLError(.unsupportedURL) }
        response = ChatHTTPResponse(body: #"{"results":[]}"#)
      }
      guard let gate = gates[request.url?.path ?? ""] else { throw URLError(.unsupportedURL) }
      pending.fulfill()
      await gate.wait()
      XCTAssertTrue(Task.isCancelled)
      cancelled.fulfill()
      return response
    }
    let search = ChatSearchStore(
      sync: ChatSync(client: fixture.client), graph: makeTestWorkspaceGraph(), didFail: { _ in })
    defer { search.close() }
    search.present()
    search.updateQuery("pending")
    let workflows = try search.stateStore.get(search.workflowsValue)
    let messages = try search.stateStore.get(search.messagesValue)
    let artifacts = try search.stateStore.get(search.artifactsValue)
    addTeardownBlock { @MainActor in
      search.close()
      for gate in gates.values { gate.open() }
      _ = await workflows.result
      _ = await messages.result
      _ = await artifacts.result
    }
    await fulfillment(of: [pending], timeout: 2)
    search.dismiss()
    await fulfillment(of: [cancelled], timeout: 2)
    XCTAssertFalse(search.isPresented)
    XCTAssertTrue(search.query.isEmpty)
  }
}
