import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RemoteConsentTests: XCTestCase {
  private let requestID = UUID().uuidString.lowercased()

  func testOnlyCanonicalCompletedApprovalLinksBecomeCards() throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let path = "/actions/" + requestID
    let absolute = origin.absoluteString + path
    let id = try XCTUnwrap(UUID(uuidString: requestID))
    let url = try XCTUnwrap(URL(string: absolute))
    func blocks(_ text: String, streaming: Bool = false) -> [MessageActionBody.Block] {
      MessageActionBody.blocks(
        AttributedString(text), webURL: origin, threadID: storeThreadID,
        isStreaming: streaming)
    }
    XCTAssertEqual(blocks(path), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute + "?utm_source=chatgpt.com"), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute + "#allow"), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute, streaming: true), [.markdown(AttributedString(absolute))])
    for text in [
      "https://app.okou.ai.evil.test" + path, "https://user@app.okou.ai" + path,
      "." + path, path + "/", "/actions/invalid",
      "/actions/00000000-0000-0000-0000-000000000000"
    ] {
      XCTAssertEqual(blocks(text), [.markdown(AttributedString(text))], text)
    }
  }

  func testMessageLinksResolveRelativePathsAndPreserveExternalAddresses() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let path = "/chats/\(requestID)"
    let address = origin.absoluteString + path
    let external = "https://example.org\(path)"
    let markdown = "[Review](\(path)) \(address) [More](\(external))"
    let content = await MessageMarkdownCache(baseURL: origin).content(for: markdown)
    XCTAssertEqual(String(content.characters), "Review \(address) More")
    XCTAssertEqual(
      content.runs.compactMap { $0.link?.absoluteString }, [address, address, external])

    let text = "\(address) \(external)"
    let user = UserMessageInlineText.linkedText(
      for: .init(type: "text", text: text), webURL: origin)
    XCTAssertEqual(String(user.characters), text)
    XCTAssertEqual(user.runs.compactMap { $0.link?.absoluteString }, [address, external])
  }

  func testMentionSuggestionsIncludeLinkedAndroidDevices() throws {
    let phoneID = UUID().uuidString.lowercased()
    let unlinkedID = UUID().uuidString.lowercased()
    let data = Data(
      """
      [
        {"id":"\(phoneID)","displayName":"Pixel","connections":[
          {"id":"\(phoneID)","kind":"android","displayName":"Pixel"}
        ]},
        {"id":"\(unlinkedID)","displayName":"Pixel Draft","connections":[]}
      ]
      """.utf8)
    let devices = try JSONDecoder().decode([ChatRemoteDevice].self, from: data)
    let source = ComposerMentionSource(threads: [])
    let suggestions = source.suggestions(for: "Pix", devices: devices)
    XCTAssertEqual(
      suggestions,
      [ComposerMentionSuggestion(referenceID: phoneID, title: "Pixel", kind: .computer)])
  }
}
