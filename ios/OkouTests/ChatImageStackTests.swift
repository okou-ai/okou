import ChatData
import ChatDomain
import XCTest

@testable import Okou

@MainActor
final class ChatImageStackTests: XCTestCase {
  func testConsecutivePhotoMessagesKeepReadingTargetsAndStopAtVisibleBoundaries() throws {
    let now = Date(timeIntervalSince1970: 1_799_755_200)
    let photo = ChatUserMessage.Part(
      type: "file", fileId: "photo", contentType: "image/jpeg", filenameSnapshot: "photo.jpg")
    let pdf = ChatUserMessage.Part(
      type: "file", fileId: "brief", contentType: "application/pdf", filenameSnapshot: "brief.pdf")
    func event(_ id: String, _ parts: [ChatUserMessage.Part], at time: Date) -> ChatEvent {
      ChatEvent(
        id: id, createdAt: time, eventType: .inputPrompt,
        payload: .init(userMessage: .init(parts: parts)))
    }
    let history = try ChatEventProjection.history(
      rows: [
        event("first", [photo], at: now), event("second", [photo], at: now),
        event("caption", [photo, .init(type: "text", text: "After the edit")], at: now),
        event("third", [photo], at: now), event("file", [pdf], at: now),
        event("fourth", [photo], at: now),
        event("tomorrow", [photo], at: now.addingTimeInterval(86_400))
      ], recovering: false)
    let conversation = ConversationHistoryFixture(count: 0).conversation()
    defer { conversation.close() }
    let projection = ConversationProjection(store: conversation.graph)
    projection.confirmHistory(history)
    let transcript = projection.currentValue
    var list = ConversationRowProjection(
      conversation: conversation, transcript: transcript, window: .init(items: transcript.items),
      isSending: false, models: nil)
    XCTAssertEqual(list.rows.compactMap { $0.message?.id }, history.messages.map(\.id))
    list.stacksImages = true
    let rows = list.rows
    XCTAssertEqual(
      rows.compactMap { $0.message?.id },
      ["first", "caption", "third", "file", "fourth", "tomorrow"])
    XCTAssertEqual(rows.first { $0.id == "first" }?.imageContinuations.map(\.id), ["second"])
  }

  func testReplyStacksAdjacentPicturesAndRetainsLinkedImageDestination() async throws {
    let conversation = ConversationHistoryFixture(count: 0).conversation()
    defer { conversation.close() }
    let text = """
      ![First](/artifacts/image00001.png)

      ![Second](/artifacts/image00002.jpg)

      A different view

      [![Third](/artifacts/image00003.png)](https://destination.invalid/)
      """
    let context = MessageRenderPlan.Context(
      webURL: conversation.webURL, action: nil, permissionMember: nil,
      artifacts: conversation.artifacts, stacksImages: true)
    let rendered = await conversation.messageMarkdown.renderPlan(for: text, context: context)
    guard case .group(let units, _) = try XCTUnwrap(rendered).root else {
      return XCTFail("Expected a sequence of reply content")
    }
    let groups = units.compactMap { unit -> [String]? in
      guard case .imageStack(let images, _) = unit else { return nil }
      return images.map(\.filename)
    }
    XCTAssertEqual(groups, [["image00001.png", "image00002.jpg"]])
    XCTAssertTrue(
      units.contains {
        if case .artifact(_, _, let destination) = $0 {
          return destination?.host == "destination.invalid"
        }
        return false
      })
  }
}
