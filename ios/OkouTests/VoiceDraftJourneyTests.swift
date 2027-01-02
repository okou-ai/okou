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
    _ service: VoiceComposerFixture, directory: URL? = nil
  )
    async throws -> Recording
  {
    let capture = VoiceCaptureFixture()
    let editor = service.composer(
      root: directory ?? CacheTestDirectory(owner: self).url, capture: capture)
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
    session.capture.permissionFailure = NativeVoiceAudioCapture.CaptureError.permissionDenied
    session.input.insertText("keep this")
    await session.voice.start()
    XCTAssertTrue(session.voice.microphoneDenied)
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertEqual(session.draft.text, "keep this")
  }

  func testMicrophoneStartFailureAllowsRetryWithLocalizedCopy() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.capture.startFailure = NSError(domain: NSOSStatusErrorDomain, code: -50)
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertEqual(session.voice.error, String(localized: "Couldn't start recording. Try again."))
    XCTAssertFalse(session.voice.microphoneDenied)
    session.capture.startFailure = nil
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .recording)
    XCTAssertNil(session.voice.error)
    await session.voice.discard()
  }

  func testEmptyInterruptionCannotSendOrLeaveARecordingBehind() async throws {
    let service = VoiceComposerFixture()
    let root = CacheTestDirectory(owner: self).url
    let session = try await mount(service, directory: root)
    await session.voice.start()
    XCTAssertFalse(session.voice.snapshot.canUseRecording)
    await session.voice.finish { XCTFail("An empty recording must not submit the draft") }
    XCTAssertEqual(session.voice.phase, .recording)
    session.capture.stop()
    try await waitForBusinessResult(watching: session.draft) { session.voice.phase == .idle }
    XCTAssertNil(session.voice.error)
    await session.voice.start()
    await session.voice.suspend().value
    XCTAssertEqual(session.voice.phase, .idle)
    session.draft.close()
    let reopened = service.composer(root: root, capture: VoiceCaptureFixture())
    defer { reopened.close() }
    XCTAssertEqual(try XCTUnwrap(reopened.voice).phase, .idle)
  }

  func testInterruptionWithAudioPreservesASendableRecording() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    await session.voice.start()
    session.capture.speak(seconds: 1)
    session.capture.stop()
    try await waitForBusinessResult(watching: session.draft) { session.voice.phase == .saved }
    XCTAssertEqual(
      session.voice.error,
      String(localized: "Recording paused. Use the saved recording when you're ready."))
    XCTAssertTrue(session.voice.snapshot.canUseRecording)
    await session.voice.finish()
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
  }

  func testReopeningAnOlderEmptyRecordingAllowsANewRecording() async throws {
    let service = VoiceComposerFixture()
    let root = CacheTestDirectory(owner: self).url
    let storage = service.storage(root: root).voiceDraft(for: .workspace)
    let old = try VoiceDraftSession(
      client: VoiceInputClient(client: service.http.client), storage: storage)
    _ = try await old.begin()
    let session = try await mount(service, directory: root)
    XCTAssertEqual(session.voice.phase, .idle)
    await session.voice.start()
    session.capture.speak(seconds: 1)
    await session.voice.suspend().value
    XCTAssertTrue(session.voice.snapshot.canUseRecording)
    await session.voice.discard()
  }

  func testVoiceInputWaitsUntilTheUserHasFinishedComposingCharacters() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    session.input.setMarkedText("拼", selectedRange: NSRange(location: 1, length: 0))
    XCTAssertNotNil(session.input.markedTextRange)
    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .idle)
    XCTAssertNotNil(session.voice.error)

    session.input.unmarkText()
    // unmarkText enqueues settlement on the main queue. Resume behind it even when
    // UIKit keeps the main run loop busy past the native waiter's deadline.
    await withCheckedContinuation { continuation in
      DispatchQueue.main.async { continuation.resume() }
    }
    XCTAssertTrue(session.draft.editor.readyForVoiceInput, mentionInputStatus(session.input))

    await session.voice.start()
    XCTAssertEqual(session.voice.phase, .recording)
    await session.voice.discard()
    XCTAssertEqual(session.voice.phase, .idle)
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
  }

  func testFinishingARecordingLeavesEarlierClipsInTheDraftPlayer() {
    let earlier = UUID().uuidString.lowercased()
    let outgoing = VoiceComposerFixture.voiceClipID
    var draft = ComposerDraftSignals.Content()
    draft.document.appendVoiceClip(earlier)
    draft.document.appendVoiceClip(outgoing)
    let current = ComposerDraftPresentation(
      draft: draft, editorBlocks: [], status: ComposerDraftStatus(),
      attachments: AttachmentDraftStore.Content(), voicePhase: .processing,
      audioUpload: .uploaded(outgoing), voiceHasError: false, showsMicrophone: true,
      hasContent: true, canSend: false, canEditVoice: true)
    XCTAssertEqual(current.voiceClipIDs, [earlier])
    XCTAssertEqual(current.draft.document.voiceClipIDs, [earlier, outgoing])
  }

  func testVoiceTimingUsesRecordedSamplesInsteadOfThePreviewAssetsDuration() async throws {
    let service = VoiceComposerFixture()
    defer { service.commands.closeFileCache() }
    let id = VoiceComposerFixture.voiceClipID
    let legacy = VoiceComposerFixture.legacyClipID
    let playback = VoiceClipPlayback(artifacts: service.commands.artifacts)
    let original = await playback.duration([legacy])
    XCTAssertEqual(try XCTUnwrap(original), 1, accuracy: 0.0001)
    service.state.value.withLock { $0.samples = 4_936_704 }
    let mixed = await playback.duration([legacy, id])
    XCTAssertEqual(try XCTUnwrap(mixed), 309.544, accuracy: 0.0001)

    let transcript = VoiceClipPlayback(artifacts: service.commands.artifacts)
    let duration = await transcript.duration([id])
    XCTAssertEqual(try XCTUnwrap(duration), 308.544, accuracy: 0.0001)
    let combined = await transcript.duration([id, id])
    XCTAssertEqual(try XCTUnwrap(combined), 617.088, accuracy: 0.0001)
    let player = VoiceClipControl(fileIDs: [legacy, id], style: .full, playback: nil, fontSize: 17)
    player.playback = transcript
    XCTAssertEqual(
      player.accessibilityValue,
      Duration.seconds(309).formatted(.units(allowed: [.minutes, .seconds], width: .wide)))
    XCTAssertEqual(service.state.value.withLock { $0.fileReads }, [legacy, id])

    let other = VoiceComposerFixture()
    let otherPlayback = VoiceClipPlayback(artifacts: other.commands.artifacts)
    player.playback = otherPlayback
    XCTAssertNil(player.accessibilityValue)
  }

  func testDiscardAllowsAnotherRecordingWhileTheServerClearsStagedAudio() async throws {
    let service = VoiceComposerFixture()
    let staged = expectation(description: "The first audio batch reached the server")
    let gate = VoiceResponseGate(started: expectation(description: "Discard reached the server"))
    service.state.value.withLock {
      $0.staged = staged
      $0.discardGate = gate
    }
    let session = try await mount(service)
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

  func testPrivateVoiceMessageAppearsAsAPlayableClip() async throws {
    let service = VoiceComposerFixture()
    let staged = expectation(description: "The first five seconds upload during capture")
    service.state.value.withLock { $0.staged = staged }
    let session = try await mount(service)
    await session.voice.start()
    session.capture.speak(seconds: 6)
    await fulfillment(of: [staged], timeout: 4)
    XCTAssertTrue(session.draft.document.voiceClipIDs.isEmpty)
    await session.voice.finish()
    XCTAssertEqual(service.state.value.withLock { $0.packetOffsets }, [0, 250])
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
    let ids = session.draft.document.voiceClipIDs
    let transcript = VoiceClipPlayback(artifacts: service.commands.artifacts)
    let player = VoiceClipControl(fileIDs: ids, style: .full, playback: transcript, fontSize: 17)
    XCTAssertEqual(
      player.accessibilityValue,
      Duration.seconds(6).formatted(.units(allowed: [.minutes, .seconds], width: .wide)))
    let duration = await transcript.duration(ids)
    XCTAssertEqual(try XCTUnwrap(duration), 6, accuracy: 0.0001)
    XCTAssertEqual(service.state.value.withLock { $0.fileReads }, [])
    session.draft.removeVoiceClips()
    XCTAssertFalse(session.draft.hasContent)
  }

  func testDismissingAnOfflineUploadKeepsTheRecordingForExplicitRetry() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    service.state.value.withLock { $0.offline = true }
    await session.voice.start()
    session.capture.speak(seconds: 1)
    try await waitForBusinessResult(watching: session.voice.value, in: session.draft.store) {
      session.voice.snapshot.canUseRecording
    }
    await session.voice.finish()
    XCTAssertEqual(session.voice.phase, .saved)
    XCTAssertEqual(session.voice.error, String(localized: "Couldn’t send recording. Try again."))
    XCTAssertEqual(session.draft.currentPresentation.notice(deliveryError: nil), .voice)
    session.draft.dismissWriteNotice()
    XCTAssertNil(session.draft.currentPresentation.notice(deliveryError: nil))
    XCTAssertEqual(session.voice.phase, .saved)
    service.state.value.withLock { $0.offline = false }
    await session.voice.finish()
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
  }

  func testSuspendedRecordingCanBeSent() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    await session.voice.start()
    session.capture.speak(seconds: 1)
    await session.voice.suspend().value
    XCTAssertEqual(session.voice.phase, .saved)
    XCTAssertTrue(session.draft.document.voiceClipIDs.isEmpty)
    await session.voice.finish()
    XCTAssertEqual(session.draft.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
  }

  func testRestoredRecordingUploadsOnExplicitSend() async throws {
    let service = VoiceComposerFixture()
    let root = CacheTestDirectory(owner: self).url
    let original = try await mount(service, directory: root)
    await original.voice.start()
    original.capture.speak(seconds: 1)
    await original.voice.suspend().value
    original.draft.close()

    let reopened = service.composer(
      root: root, capture: VoiceCaptureFixture())
    defer { reopened.close() }
    let saved = try XCTUnwrap(reopened.voice)
    XCTAssertEqual(saved.phase, .saved)
    XCTAssertTrue(reopened.document.voiceClipIDs.isEmpty)
    await saved.finish()
    XCTAssertEqual(reopened.document.voiceClipIDs, [VoiceComposerFixture.voiceClipID])
  }

  func testLiveWaveformRetainsSamplesAcrossWideRecordingTrays() async throws {
    let service = VoiceComposerFixture()
    let session = try await mount(service)
    let samples = (1...250).map { Float($0) / 250 }
    await session.voice.start()
    session.capture.emit(levels: samples)
    await session.voice.suspend().value
    XCTAssertEqual(session.voice.levels, Array(samples.suffix(240)))
    await session.voice.discard()
  }

}
