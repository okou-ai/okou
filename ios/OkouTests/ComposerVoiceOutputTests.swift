import ChatData
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ComposerVoiceOutputTests: XCTestCase {
  func testSendRecordingSubmitsVoiceClipWithExistingDraft() async throws {
    let clipRead = expectation(description: "The uploaded clip file URL was delivered")
    let fixture = VoiceComposerFixture(clipRead: clipRead)
    let root = CacheTestDirectory(owner: self).url
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture, allowsVoiceMessages: true)
    defer { composer.close() }
    composer.text = "Existing draft"
    // Only the full composer loads the uploaded clip for the draft player.
    let host = UIHostingController(rootView: MentionComposerHarness(draft: composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }

    let voice = try XCTUnwrap(composer.voice)
    await voice.start()
    capture.speak(seconds: 16)
    var submitted: ChatDraftDocument?
    await voice.finish(asAudio: true) { submitted = composer.document }

    let document = try XCTUnwrap(submitted)
    XCTAssertEqual(document.text, "Existing draft")
    XCTAssertEqual(document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 0)
    await fulfillment(of: [clipRead], timeout: 3)
  }
}
