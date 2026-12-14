import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatComposerReturnKeyTests: XCTestCase {
  func testReturnEditsTheMultilineDraftUntilItIsExplicitlySent() async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let source = ComposerMentionSource(threads: [])
    let host = UIHostingController(
      rootView: MentionComposerHarness(conversation: conversation, source: source))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    input.insertText("First")
    input.insertText("\n")
    input.insertText("Second")
    XCTAssertEqual(conversation.draft, "First\nSecond")
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })

    await conversation.send()
    let sent = try fixture.sentMessages()
    XCTAssertEqual(sent.map { $0.userMessage.parts.compactMap(\.text).joined() }, ["First\nSecond"])
  }
}
