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
    let layout = UICollectionViewFlowLayout()
    let collection = UICollectionView(frame: .zero, collectionViewLayout: layout)
    let dataSource = UICollectionViewDiffableDataSource<Int, String>(collectionView: collection) {
      _, _, _ in nil
    }
    for stacked in [false, true] {
      list.stacksImages = stacked
      let rows = list.rows
      let view = ConversationCollectionView(
        rows: rows, markdown: conversation.messageMarkdown,
        renderContext: { _ in
          .init(webURL: conversation.webURL, action: nil, permissionMember: nil, artifacts: nil)
        }, anchor: ConversationScrollAnchor(), scroll: ConversationCollectionScroll(),
        followsBottom: false, phaseChanged: { _ in }, metricsChanged: { _ in },
        rowsPresented: { _ in }, refresh: {}, content: { _, _ in EmptyView() })
      var snapshot = NSDiffableDataSourceSnapshot<Int, String>()
      snapshot.appendSections([0])
      snapshot.appendItems(rows.map(\.id))
      await dataSource.applySnapshotUsingReloadData(snapshot)
      let context = ConversationPositionInput(
        source: view, collection: collection, dataSource: dataSource, layout: layout,
        displayedRows: Dictionary(uniqueKeysWithValues: rows.map { ($0.id, $0) }),
        displayedWidth: 0, displayedCategory: .unspecified, traits: collection.traitCollection,
        stopped: false)
      for message in history.messages {
        let target = try XCTUnwrap(context.indexPath(for: message.id), message.id)
        XCTAssertEqual(
          dataSource.itemIdentifier(for: target),
          stacked && message.id == "second" ? "first" : message.id)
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
        let paths = ["/artifacts/image00001.png", "/artifacts/image00002.jpg"]
        let link = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
          .first { $0.name == "url" }?.value
        guard
          (url.path == "/api/artifacts/by-url" && paths.contains(link ?? ""))
            || paths.contains(where: {
              url.path == "/api/artifact-references/" + String($0.dropFirst("/artifacts/".count))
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
    let message = try await MessageBodyInteraction.present(
      text, conversation: conversation, webURL: conversation.webURL, stacksImages: true)
    defer { message.close() }
    let stackTitle = String(localized: "\(2) images")
    func card(stacked: Bool) -> NSObject? {
      message.elements.first {
        ($0 as? UIAccessibilityIdentification)?.accessibilityIdentifier == "generated-result-card"
          && $0.accessibilityTraits.contains(.button)
          && ($0.accessibilityLabel == stackTitle) == stacked
      }
    }
    try await eventually { card(stacked: true) != nil && card(stacked: false) != nil }
    XCTAssertTrue(try XCTUnwrap(card(stacked: true)).accessibilityActivate())
    let viewer = conversation.artifacts
    let first = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(first.artifact.filename, "image00001.png")
    viewer.navigateImage(1, content: try XCTUnwrap(first.pendingImageStack), previewID: first.id)
    let second = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(second.artifact.filename, "image00002.jpg")
    viewer.navigateImage(1, content: try XCTUnwrap(second.pendingImageStack), previewID: second.id)
    XCTAssertEqual(viewer.preview?.artifact.filename, "image00002.jpg")
    viewer.dismiss()
    XCTAssertTrue(try XCTUnwrap(card(stacked: false)).accessibilityActivate())
    XCTAssertEqual(message.openedURLs.map(\.absoluteString), ["https://destination.invalid/"])
    XCTAssertNil(viewer.preview)
  }
}
