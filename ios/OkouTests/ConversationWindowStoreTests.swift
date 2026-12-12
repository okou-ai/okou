import ChatData
import XCTest

@testable import Okou

@MainActor
final class ConversationWindowStoreTests: XCTestCase {
  func testRecreatedStoreHydratesFullHistoryWithAnInitialWindow() async throws {
    let fixture = ConversationHistoryFixture()
    let cacheDirectory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "workspace")
    let original = fixture.conversation(cache: cacheDirectory.cache(scope: scope))
    defer { original.close() }
    await original.refresh()
    await original.loadEarlierMessages()
    let history = original.messages
    let readingID = try XCTUnwrap(original.visibleMessages.first?.id)
    original.rememberReadingPosition(
      ConversationReadingPosition(messageID: readingID, offset: -42))
    original.close()

    let restored = fixture.conversation(cache: cacheDirectory.cache(scope: scope))
    defer { restored.close() }
    await restored.refresh()
    XCTAssertEqual(restored.messages, history)
    XCTAssertEqual(restored.messages.count, 100)
    let visible = restored.visibleMessages.map(\.id)
    XCTAssertEqual(visible.last, history.last?.id)
    XCTAssertEqual(visible, Array(history.map(\.id).suffix(visible.count)))
    XCTAssertNil(restored.readingPosition)
  }

  func testFailedSendAndRetryRemainVisibleWhileReadingOlderHistory() async throws {
    let fixture = ConversationHistoryFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    await conversation.loadEarlierMessages()
    conversation.draft = "Keep this input"
    await conversation.send()
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertTrue(pending.needsRetry)
    XCTAssertEqual(conversation.visibleMessages.last?.id, pending.id)
    await conversation.retry(pending)
    XCTAssertEqual(conversation.pending.map(\.id), [pending.id])
    XCTAssertEqual(conversation.visibleMessages.filter { $0.id == pending.id }.count, 1)
    conversation.resetRenderWindowToLatest()
    XCTAssertEqual(conversation.visibleMessages.last?.id, pending.id)
  }
}
