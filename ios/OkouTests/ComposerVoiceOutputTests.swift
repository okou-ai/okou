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
    fixture.state.value.withLock { $0.recordAsMessage = true }
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    composer.text = "Existing draft"
    let host = UIHostingController(rootView: MentionComposerHarness(state: composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }

    let voice = try XCTUnwrap(composer.voice)
    await voice.start(choosesOutput: true)
    capture.speak(seconds: 16)
    var submitted: ChatDraftDocument?
    await voice.finish(asAudio: true) { submitted = composer.document }

    let document = try XCTUnwrap(submitted)
    XCTAssertEqual(document.text, "Existing draft")
    XCTAssertTrue(document.parts.contains { $0["type"]?.string == "voice" })
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 0)
    await fulfillment(of: [clipRead], timeout: 3)
  }
}
