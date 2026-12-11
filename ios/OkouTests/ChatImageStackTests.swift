import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatImageStackTests: XCTestCase {
  func testConsecutivePhotoMessagesKeepReadingTargetsAndStopAtVisibleBoundaries() async throws {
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
        event("tomorrow", [photo], at: now.addingTimeInterval(86_400)),
        // Leave content after the last target so it can scroll to the top of the viewport.
        event("after", [pdf], at: now.addingTimeInterval(86_400)),
        event("end", [pdf], at: now.addingTimeInterval(86_400))
      ])
    let conversation = ConversationHistoryFixture(count: 0).conversation()
    defer { conversation.close() }
    let projection = ConversationProjection(store: conversation.graph)
    projection.confirmHistory(history)
    let transcript = projection.currentValue
    let list = ConversationRowProjection(
      conversation: conversation, transcript: transcript, window: .init(items: transcript.items),
      isSending: false, models: nil)
    let scroll = ConversationCollectionScroll()
    let view = ConversationCollectionView(
      rows: list.rows, markdown: conversation.messageMarkdown,
      renderContext: { _ in
        .init(webURL: conversation.webURL, action: nil, permissionMember: nil, artifacts: nil)
      }, anchor: ConversationScrollAnchor(), scroll: scroll,
      followsBottom: false, phaseChanged: { _ in }, metricsChanged: { _ in },
      rowsPresented: { _ in }, refresh: {}, content: { row, _ in Text(row.id).frame(height: 120) })
    let host = UIHostingController(rootView: view.frame(height: 150))
    let window = try await mountNativeHost(host) { _ in scroll.captureReadingPosition() != nil }
    defer { unmount(window) }
    for id in ["tomorrow", "first", "file", "second", "caption", "fourth", "third"] {
      scroll.scrollTo(id, anchor: .top)
      let expected = id == "second" ? "first" : id
      try await eventually(message: "Scrolling to \(id) should land on \(expected)") {
        scroll.captureReadingPosition()?.messageID == expected
      }
    }
  }

  func testReplyStacksAdjacentPicturesAndRetainsLinkedImageDestination() async throws {
    let fixture = ConversationHistoryFixture(
      rows: [],
      artifactResources: { request in
        guard request.httpMethod == "GET", let url = request.url else {
          throw URLError(.unsupportedURL)
        }
        let pictures = ["image00001.png", "image00002.jpg"]
        let link = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
          .first { $0.name == "url" }?.value
        guard
          pictures.contains(where: { name in
            url.path == "/api/artifact-references/\(name)"
              || (url.path == "/api/artifacts/by-url" && link == "/artifacts/\(name)")
          })
        else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(status: 404, body: #"{"error":{"message":"Image unavailable"}}"#)
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let text = """
      ![First](/artifacts/image00001.png)

      ![Second](/artifacts/image00002.jpg)

      A different view

      [![Third](/artifacts/image00003.png)](https://destination.invalid/)
      """
    let viewer = conversation.artifacts
    let content = await conversation.messageMarkdown.content(for: text)
    let images = MessageArtifactBody.resources(content, resolve: viewer.resource)
    var cards: [MessageArtifactCard] = []
    MessageArtifactBody.forEachReplyPart(
      in: content, resolve: viewer.resource,
      markdown: { _ in },
      card: { result in
        cards.append(result.view(viewer: viewer, images: images, group: nil, loadsContent: false))
      })
    var openedURLs: [URL] = []
    func open(_ filename: String) throws {
      let card = try XCTUnwrap(cards.first { $0.resource.filename == filename }, filename)
      card.open(card.resource, thumbnail: nil) { openedURLs.append($0) }
    }
    try open("image00001.png")
    let first = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(first.artifact.filename, "image00001.png")
    viewer.navigateImage(1, content: try XCTUnwrap(first.pendingImageStack), previewID: first.id)
    let second = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(second.artifact.filename, "image00002.jpg")
    viewer.navigateImage(1, content: try XCTUnwrap(second.pendingImageStack), previewID: second.id)
    XCTAssertEqual(viewer.preview?.artifact.filename, "image00002.jpg")
    viewer.dismiss()
    try open("image00003.png")
    XCTAssertEqual(openedURLs.map(\.absoluteString), ["https://destination.invalid/"])
    XCTAssertNil(viewer.preview)
  }
}
