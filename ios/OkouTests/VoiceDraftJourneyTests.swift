import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class VoiceDraftJourneyTests: XCTestCase {
  private struct Recording {
    let capture: VoiceCaptureFixture
    let draft: ComposerDraftStore
    let input: ComposerTextView
    let voice: ComposerVoiceInputStore
  }

  private func mount(
    _ service: VoiceComposerFixture, directory: URL? = nil, audio: Bool = false,
    voiceOnly: Bool = false
  )
    async throws -> Recording
  {
    let capture = VoiceCaptureFixture()
    let editor = service.composer(
      root: directory ?? CacheTestDirectory(owner: self).url, capture: capture,
      allowsVoiceMessages: audio, voiceOnly: voiceOnly)
    addTeardownBlock { @MainActor in editor.close() }
    let host = UIHostingController(rootView: MentionComposerHarness(draft: editor))
    let (window, input) = try await mountFocusedComposer(host)
    addTeardownBlock { @MainActor in unmount(window) }
    return try Recording(
      capture: capture, draft: editor, input: input, voice: XCTUnwrap(editor.voice))
  }

  func testDeniedMicrophoneKeepsTypedWordsAndProvidesASettingsRecovery() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.capture.startFailure = NativeVoiceAudioCapture.CaptureError.permissionDenied
    session.input.insertText("keep this")
    await session.voice.start()
    XCTAssertTrue(session.voice.microphoneDenied)
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertEqual(session.draft.text, "keep this")
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
  }

  func testVoiceInputWaitsUntilTheUserHasFinishedComposingCharacters() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.input.setMarkedText("拼", selectedRange: NSRange(location: 1, length: 0))
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertNotNil(session.voice.error)
    session.input.unmarkText()
    try await eventually { session.draft.editor.voiceInsertion() != nil }
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .recording)
    await session.voice.discard()
  }

  func testDictationReplacesOnlyTheSelectionAndNeverAutoSendsAChat() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.input.insertText("before OLD after")
    session.input.selectedRange = NSRange(location: 7, length: 3)
    await session.voice.start()
    session.capture.speak(seconds: 2)
    await session.voice.finish()
    XCTAssertEqual(session.draft.text, "before spoken words after")
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertEqual(service.state.value.withLock { $0.sentMessages }, 0)
  }

  func testQuotaDenialDuringCaptureSavesLocallyAndNeverUploadsSpeech() async throws {
    let service = VoiceComposerFixture()
    let gate = VoiceResponseGate(started: expectation(description: "Checking quota"))
    service.state.value.withLock {
      $0.quotaGate = gate
      $0.quotaAllowed = false
    }
    let session = try await mount(service)
    defer { gate.release() }
    let start = Task { await session.voice.start() }
    await fulfillment(of: [gate.started], timeout: 3)
    try await waitForBusinessResult(watching: session.draft) { session.voice.phase == .recording }
    session.capture.speak(seconds: 2)
    gate.release()
    await start.value
    XCTAssertEqual(session.voice.phase, .saved)
    XCTAssertNotNil(session.voice.error)
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
    await session.voice.discard()
  }

  func testResumingAnInterruptedRecordingRestoresDurationAndOffersDiscard() async throws {
    let service = VoiceComposerFixture()
    let root = CacheTestDirectory(owner: self).url
    let session = try await mount(service, directory: root)
    await session.voice.start()
    session.capture.speak(seconds: 2)
    await session.voice.suspend().value
    let duration = session.voice.duration
    XCTAssertGreaterThan(duration, 0)
    session.draft.close()
    let reopened = service.composer(root: root, capture: VoiceCaptureFixture())
    defer { reopened.close() }
    let saved = try XCTUnwrap(reopened.voice)
    XCTAssertEqual(saved.phase, .saved)
    XCTAssertEqual(saved.duration, duration, accuracy: 0.001)
    await saved.discard()
    XCTAssertEqual(saved.phase, .idle)
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
  }

  func testRetryAfterPolishFailureUsesTheSavedTranscriptWithoutUploadingAgain() async throws {
    let service = VoiceComposerFixture()
    service.state.value.withLock { $0.failPolish = true }
    let session = try await mount(service)
    await session.voice.start()
    session.capture.speak(seconds: 2)
    await session.voice.finish()
    XCTAssertEqual(session.voice.phase, .saved)
    XCTAssertTrue(session.draft.text.isEmpty)
    service.state.value.withLock { $0.failPolish = false }
    await session.voice.finish()
    XCTAssertEqual(session.draft.text, "spoken words")
    XCTAssertEqual(service.state.value.withLock { $0.polishRequests }, 2)
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 1)
  }

  func testSilentDictationLeavesTheSelectedWordsIntact() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.input.insertText("original")
    session.input.selectedRange = NSRange(location: 0, length: 8)
    await session.voice.start()
    session.capture.record(Data(count: 64000))
    await session.voice.finish()
    XCTAssertEqual(session.draft.text, "original")
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertNotNil(session.voice.error)
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
  }

  func testVoiceTimingUsesRecordedSamplesInsteadOfThePreviewAssetsDuration() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service, audio: true)
    let id = VoiceComposerFixture.voiceClipID
    let playback = session.draft.voicePlayback
    let original = await playback.duration([id])
    XCTAssertGreaterThan(try XCTUnwrap(original), 0)
    service.state.value.withLock { $0.samples = 4_936_704 }
    let duration = await playback.duration([id])
    XCTAssertEqual(try XCTUnwrap(duration), 308.544, accuracy: 0.0001)
    let combined = await playback.duration([id, id])
    XCTAssertEqual(try XCTUnwrap(combined), 617.088, accuracy: 0.0001)
  }

  func testDiscardAllowsAnotherRecordingWhileTheServerClearsStagedAudio() async throws {
    let service = VoiceComposerFixture()
    let staged = expectation(description: "The first audio batch reached the server")
    let gate = VoiceResponseGate(started: expectation(description: "Discard reached the server"))
    service.state.value.withLock {
      $0.staged = staged
      $0.discardGate = gate
    }
    let session = try await mount(service, audio: true)
    await session.voice.start()
    session.capture.speak(seconds: 6)
    await fulfillment(of: [staged], timeout: 4)
    let discard = Task { await session.voice.discard() }
    addTeardownBlock {
      gate.release()
      discard.cancel()
      await discard.value
    }
    await fulfillment(of: [gate.started], timeout: 3)
    try await waitForBusinessResult(watching: session.draft) { session.voice.phase == .idle }
    await discard.value
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .recording)
    gate.release()
    await session.voice.discard()
  }

  func testPrivateVoiceMessageAppearsAsAPlayableClipWithoutTranscription() async throws {
    let ready = expectation(description: "Player resolves the uploaded file")
    let service = VoiceComposerFixture(clipRead: ready)
    let staged = expectation(description: "The first five seconds upload during capture")
    service.state.value.withLock { $0.staged = staged }
    let session = try await mount(service, audio: true)
    await session.voice.start()
    session.capture.speak(seconds: 6)
    await fulfillment(of: [staged], timeout: 4)
    XCTAssertTrue(session.draft.document.voiceClipIDs.isEmpty)
    await session.voice.finish(asAudio: true)
    XCTAssertEqual(service.state.value.withLock { $0.packetOffsets }, [0, 250])
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
    await fulfillment(of: [ready], timeout: 4)
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
    session.draft.removeVoiceClips()
    XCTAssertFalse(session.draft.hasContent)
  }

  func testVoiceOnlyDoesNotStartDictationInTextOnlyComposer() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service, voiceOnly: true)
    session.input.insertText("keep this")
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertEqual(session.draft.text, "keep this")
    XCTAssertFalse(service.state.value.withLock { $0.quotaApproved })
  }

  func testVoiceOnlyKeepsRecoveredAudioForExplicitSendWithoutDictation() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service, audio: true, voiceOnly: true)
    await session.voice.start()
    session.capture.speak(seconds: 1)
    await session.voice.suspend().value
    await session.voice.finish(asAudio: false)
    XCTAssertEqual(session.voice.phase, .saved)
    XCTAssertTrue(session.draft.document.voiceClipIDs.isEmpty)
    await session.voice.finish(asAudio: true)
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
    XCTAssertFalse(service.state.value.withLock { $0.quotaApproved })
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 0)
  }

  func testVoiceOnlyRestoresPriorDictationWithoutAutomaticallyUploadingIt() async throws {
    let service = VoiceComposerFixture()
    let root = CacheTestDirectory(owner: self).url
    let original = try await mount(service, directory: root)
    await original.voice.start()
    original.capture.speak(seconds: 1)
    await original.voice.suspend().value
    original.draft.close()

    let reopened = service.composer(
      root: root, capture: VoiceCaptureFixture(), allowsVoiceMessages: true, voiceOnly: true)
    defer { reopened.close() }
    let saved = try XCTUnwrap(reopened.voice)
    XCTAssertTrue(saved.snapshot.canSendAudio)
    await saved.finish()
    XCTAssertEqual(saved.phase, .saved)
    XCTAssertTrue(reopened.document.voiceClipIDs.isEmpty)
    await saved.finish(asAudio: true)
    XCTAssertEqual(reopened.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
  }

  func testSwitchingFromAudioMessageToTextChecksQuotaBeforeTranscription() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service, audio: true)
    await session.voice.start()
    session.capture.speak(seconds: 2)
    await session.voice.finish(asAudio: false)
    XCTAssertTrue(session.draft.document.voiceClipIDs.isEmpty)
    XCTAssertEqual(session.draft.text, "spoken words")
    XCTAssertFalse(service.state.value.withLock { $0.uploadedBeforeQuota })
    XCTAssertEqual(service.state.value.withLock { $0.audioUploads }, 1)
  }
}
