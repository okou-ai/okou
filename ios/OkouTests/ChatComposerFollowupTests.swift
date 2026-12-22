import CCStateSwiftUI
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatComposerFollowupTests: XCTestCase {
  func testTappingLongSuggestionTextFocusesAnEmptyDraftForTyping() async throws {
    let prompt = "Turn this into a slide deck with speaker notes and a summary for the board"
    try await withFollowup(prompt) { input, composer in
      let hint = try XCTUnwrap(input.followupHint)
      let target = hint.superview?.hitTest(hint.center, with: nil)
      try XCTUnwrap(target as? UIControl).sendActions(for: .touchUpInside)
      XCTAssertTrue(input.isFirstResponder, mentionInputStatus(input))
      XCTAssertEqual(input.text, "")
      XCTAssertEqual(composer.text, "")

      input.insertText("My own question")
      try await waitForBusinessResult(watching: composer) {
        composer.text == "My own question"
      }
    }
  }

  func testTappingUseMakesTheRecommendedFollowupAnEditableUnsentDraft() async throws {
    let prompt = "Turn this into slides"
    try await withFollowup(prompt) { input, composer in
      let hint = try XCTUnwrap(input.followupHint)
      let target = hint.hitTest(hint.useButton.center, with: nil)
      try XCTUnwrap(target as? UIControl).sendActions(for: .touchUpInside)
      try await waitForBusinessResult(watching: composer) {
        composer.text == prompt
      }
      XCTAssertTrue(input.isFirstResponder, mentionInputStatus(input))
      XCTAssertEqual(input.selectedRange, NSRange(location: prompt.utf16.count, length: 0))

      input.insertText(" for the board")
      try await waitForBusinessResult(watching: composer) {
        composer.text == prompt + " for the board"
      }
    }
  }

  private func withFollowup(
    _ prompt: String,
    check: @MainActor (ComposerTextView, ComposerDraftStore) async throws -> Void
  ) async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let host = UIHostingController(
      rootView: FollowupComposerHarness(conversation: conversation, followup: prompt))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await eventually(message: mentionInputStatus(input)) {
      input.followupHint?.isHidden == false
    }
    host.view.layoutIfNeeded()
    try await check(input, conversation.composer)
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
