import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ConversationRefreshTests: XCTestCase {
  func testCloseCancelsHistoryAndPreventsFutureReadsOrPublication() async throws {
    let began = expectation(description: "History HTTP began")
    let cancelled = expectation(description: "Close cancelled original history HTTP")
    let gate = HTTPResponseGate()
    let fixture = ConversationHistoryFixture(
      count: 2,
      beforeEventRows: { _ in
        await withTaskCancellationHandler {
          began.fulfill()
          await gate.wait()
        } onCancel: {
          cancelled.fulfill()
        }
      })
    let conversation = fixture.conversation()
    let reading = Task { await conversation.refresh() }
    addTeardownBlock { @MainActor in
      conversation.close()
      reading.cancel()
      gate.open()
      await reading.value
    }
    await fulfillment(of: [began], timeout: 3)
    conversation.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    await reading.value
    let completedRequests = fixture.requests.values.withLock { $0 }
    await conversation.refresh()
    XCTAssertEqual(fixture.requests.values.withLock { $0 }, completedRequests)
    XCTAssertTrue(conversation.messages.isEmpty)
    XCTAssertNil(conversation.history)
  }

  func testHistoryDenialsKeepConfirmedMessagesAndRequireExplicitRecovery() async throws {
    for status in [401, 403, 426] {
      let responseStatus = Mutex(200)
      let fixture = ConversationHistoryFixture(
        count: 2, eventRowsStatus: { responseStatus.withLock { $0 } })
      let conversation = fixture.conversation()
      defer { conversation.close() }
      await conversation.refresh()
      let confirmed = conversation.messages
      fixture.appendMessage()
      responseStatus.withLock { $0 = status }
      await conversation.refresh()
      XCTAssertEqual(conversation.messages.last?.id, ConversationHistoryFixture.id(2))
      XCTAssertNotNil(conversation.syncError)
      XCTAssertEqual(conversation.messages, confirmed)
      XCTAssertEqual(conversation.needsUpgrade, status == 426)
      responseStatus.withLock { $0 = 200 }
      XCTAssertNotNil(conversation.syncError)
      await conversation.refresh()
      if status == 426 {
        XCTAssertEqual(conversation.messages.last?.id, ConversationHistoryFixture.id(2))
        XCTAssertTrue(conversation.needsUpgrade)
      } else {
        XCTAssertEqual(conversation.messages.last?.id, ConversationHistoryFixture.id(3))
        XCTAssertNil(conversation.syncError)
      }
      XCTAssertTrue(fixture.requests.sentMessages.withLock { $0.isEmpty })
    }
  }
}

/// The external server can finish after client cancellation; cleanup must release it.
