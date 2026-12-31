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
  private let device = UUID().uuidString.lowercased()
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
    XCTAssertEqual(blocks(absolute, streaming: true), [.markdown(AttributedString(absolute))])
    for text in [
      "https://app.okou.ai.evil.test" + path, "https://user@app.okou.ai" + path,
      "." + path, absolute + "?duration=24h", absolute + "#allow", path + "/", "/actions/invalid",
      "/actions/00000000-0000-0000-0000-000000000000",
      "/chats/\(storeThreadID)?remoteConnectionApproval=\(device)&actionId=\(requestID)",
      "/mail/drafts/" + requestID, "/connectors/github/connect?threadId=" + storeThreadID,
      "/chats/\(storeThreadID)#gmail-attachment",
      "/elicitation/\(requestID)?payload=eyJ2IjoxLCJjb25maXJtYXRpb24iOiJtZW1iZXIifQ&threadId=\(storeThreadID)",
      "/settings/slack?threadId=\(storeThreadID)",
      "/banking/access/\(requestID)", "/subscriptions/reset/\(requestID)",
      "/remote/authorize/\(requestID)", "/browser/authorize/\(requestID)",
      "/wallet/spend/\(requestID)", "/connectors/accounts/\(device)/member-approval"
    ] {
      XCTAssertEqual(blocks(text), [.markdown(AttributedString(text))], text)
    }
  }

  func testRetiredRequestsRemainOrdinaryLinks() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let path = "/computer-use/shell/authorize/\(requestID)"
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
