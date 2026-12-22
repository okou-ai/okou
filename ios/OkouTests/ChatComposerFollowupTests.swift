import CCStateSwiftUI
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatComposerFollowupTests: XCTestCase {
  func testTappingTheRecommendedFollowupMakesItAnEditableUnsentDraft() async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let prompt = "Turn this into slides"
    let host = UIHostingController(
      rootView: FollowupComposerHarness(conversation: conversation, followup: prompt))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    let hint = try XCTUnwrap(input.followupHint)
    try await eventually(message: mentionInputStatus(input)) { !hint.isHidden }

    hint.sendActions(for: .touchUpInside)
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.composer.text == prompt
    }
    XCTAssertTrue(input.isFirstResponder, mentionInputStatus(input))
    XCTAssertEqual(input.selectedRange, NSRange(location: prompt.utf16.count, length: 0))

    // Accepting only fills the editor: the reader keeps editing the same draft and sends it.
    input.insertText(" for the board")
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.composer.text == prompt + " for the board"
    }
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
  }
}

private struct FollowupComposerHarness: View {
  let conversation: ConversationStore
  let followup: String

  var body: some View {
    Color.clear.safeAreaBar(edge: .bottom, spacing: 0) {
      // Production provides the session Store at the workspace root.
      StoreProvider(conversation.composer.store) {
        ChatComposerView(
          isBusy: false, showsProgress: false, canStop: false, needsUpgrade: false, error: nil,
          attachmentURL: URL(string: "https://example.invalid")!,
          draftState: conversation.composer,
          submit: { await conversation.send() }, refresh: nil, recommendedFollowup: followup
        )
        .transaction {
          $0.animation = nil
          $0.disablesAnimations = true
        }
      }
    }
  }
}
