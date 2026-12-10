import ChatData
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ComposerVoiceOutputTests: XCTestCase {
  func testExplicitTranscriptionOverridesVoiceMessageDefault() async throws {
    let fixture = VoiceComposerFixture()
    fixture.state.value.withLock { $0.recordAsMessage = true }
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    let host = UIHostingController(rootView: MentionComposerHarness(state: composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }

    let voice = try XCTUnwrap(composer.voice)
    await voice.start()
    capture.speak(seconds: 1)
    await voice.finish(asAudio: false)

    XCTAssertEqual(composer.text, "spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 1)
  }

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

  func testDictationOnlyEphemeralComposerTranscribesEvenWhenVoiceMessagesEnabled() async throws {
    let fixture = VoiceComposerFixture()
    fixture.state.value.withLock { $0.recordAsMessage = true }
    let storage = VoiceDraftStorage.ephemeral()
    defer { try? storage.remove() }
    let capture = VoiceCaptureFixture()
    let client = fixture.http.client
    let composer = ComposerDraftStore(
      target: .unassigned,
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      graph: makeTestWorkspaceGraph(),
      voiceStorage: storage,
      allowsVoiceMessages: false,
      didFail: { XCTFail($0.localizedDescription) },
      voiceCapture: capture)
    defer { composer.close(discardingDraft: true) }
    let host = UIHostingController(rootView: MentionComposerHarness(state: composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }

    let voice = try XCTUnwrap(composer.voice)
    await voice.start(choosesOutput: true)
    XCTAssertFalse(voice.asVoiceMessage)
    capture.speak(seconds: 1)
    await voice.finish()

    XCTAssertEqual(composer.text, "spoken words")
    XCTAssertFalse(composer.document.parts.contains { $0["type"]?.string == "voice" })
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 1)
    XCTAssertFalse(storage.hasRecording)
  }

  func testVoiceClipInsideFeedbackQuoteAppendsAtTopLevelInsteadOfCorruptingNote() async throws {
    let clipRead = expectation(description: "The uploaded clip file URL was delivered")
    let fixture = VoiceComposerFixture(clipRead: clipRead)
    fixture.state.value.withLock { $0.recordAsMessage = true }
    let storage = VoiceDraftStorage.ephemeral()
    defer { try? storage.remove() }
    let capture = VoiceCaptureFixture()
    let client = fixture.http.client
    let composer = ComposerDraftStore(
      target: .unassigned,
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      graph: makeTestWorkspaceGraph(),
      voiceStorage: storage,
      didFail: { XCTFail($0.localizedDescription) },
      voiceCapture: capture,
      preservesFeedbackNotes: true)
    defer { composer.close(discardingDraft: true) }
    let message = ChatMessage(
      id: "73000000-0000-4000-8000-000000000099", role: .assistant,
      text: "Selected quote passage", createdAt: .now, isQueued: false, isError: false)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: (message.text as NSString).range(of: "Selected quote")))
    composer.addFeedback(selection)
    let note = try XCTUnwrap(composer.editorBlocks.first(where: \.isFeedback))
    let host = UIHostingController(rootView: MentionComposerHarness(state: composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let noteInput = try XCTUnwrap(
      mentionInputs(in: host.view).first {
        $0.accessibilityIdentifier == "feedback-note-\(note.id)"
      })
    try await focusMentionInput(noteInput)

    let voice = try XCTUnwrap(composer.voice)
    await voice.start(choosesOutput: true)
    capture.speak(seconds: 16)
    await voice.finish(asAudio: true)

    XCTAssertTrue(composer.document.isSupported)
    XCTAssertEqual(composer.document.parts.map { $0["type"]?.string }, ["voice", "feedback"])
    let feedback = try XCTUnwrap(composer.document.parts.last)
    XCTAssertEqual(feedback["note"], .array([]))
    await fulfillment(of: [clipRead], timeout: 3)
  }
}
