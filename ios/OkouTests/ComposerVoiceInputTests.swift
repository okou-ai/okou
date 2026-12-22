import AVFoundation
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComposerVoiceInputTests: XCTestCase {
  private func recordPendingQuota(
    _ composer: ComposerDraftStore, capture: VoiceCaptureFixture, gate: VoiceResponseGate,
    seconds: Int
  ) async throws -> Task<Void, Never> {
    let voice = try XCTUnwrap(composer.voice)
    let starting = Task { await voice.start() }
    addTeardownBlock { @MainActor in
      gate.release()
      starting.cancel()
      await voice.discard()
      await starting.value
    }
    await fulfillment(of: [gate.started], timeout: 3)
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.phase == .recording
    }
    capture.speak(seconds: seconds)
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.duration == Double(seconds)
    }
    XCTAssertEqual(voice.phase, .recording)
    return starting
  }

  private func mountVoiceInsertionTarget(_ composer: ComposerDraftStore) async throws -> UIWindow {
    // Keep the native insertion target without rendering the live waveform during capture.
    let initial = composer.currentPresentation
    let input = ChatFeedbackComposer(
      state: composer, presentation: initial, inputID: initial.attachments.inputID,
      isFocused: .constant(false), acceptsImages: false)
    return try await mountMentionHost(UIHostingController(rootView: input))
  }

  func testFailedPolishRestoresRecordingAndReusesTranscriptsAfterRelaunch() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    composer.text = "Notes: "
    let window = try await mountVoiceEditor(composer)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: window).first)
    try await focusMentionInput(input)
    input.selectedRange = NSRange(location: input.text.utf16.count, length: 0)
    let voice = try XCTUnwrap(composer.voice)
    fixture.state.value.withLock { $0.failPolish = true }
    await voice.start()
    capture.speak(seconds: 1)
    await voice.finish()
    XCTAssertEqual(composer.text, "Notes: ")
    XCTAssertNotNil(voice.error)
    composer.close()
    unmount(window)

    fixture.state.value.withLock { $0.failPolish = false }
    let restored = fixture.composer(root: root, capture: VoiceCaptureFixture())
    defer { restored.close() }
    let restoredWindow = try await mountVoiceEditor(restored)
    defer { unmount(restoredWindow) }
    await restored.voice?.finish()
    XCTAssertEqual(restored.text, "Notes: spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.audioUploads }, 1)
    restored.close()
    let reopened = fixture.composer(root: root, capture: VoiceCaptureFixture())
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Notes: spoken words")
    XCTAssertEqual(reopened.voice?.phase, .idle)
  }

  func testClosingDraftDuringTranscriptionKeepsRecordingOutOfReplacementDraft() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    composer.text = "Original draft"
    let window = try await mountVoiceInsertionTarget(composer)
    defer { unmount(window) }
    let gate = VoiceResponseGate(started: expectation(description: "Polish requested"))
    fixture.state.value.withLock { $0.gate = gate }
    let voice = try XCTUnwrap(composer.voice)
    await voice.start()
    // A short utterance reaches the same transcription and polish endpoints without
    // initializing the one-second classifier inside the cancellation window.
    capture.speak(seconds: 1, sampleLimit: 8_000)
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.phase == .recording && voice.duration == 0.5
    }
    let finish = Task { await voice.finish() }
    addTeardownBlock { @MainActor in
      gate.release()
      finish.cancel()
      await finish.value
    }
    await fulfillment(of: [gate.started], timeout: 3)
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadedAudioBytes }, [16_000])
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 1)
    XCTAssertEqual(voice.phase, .processing)
    composer.close()
    let replacement = fixture.composer(
      root: root, capture: VoiceCaptureFixture(), target: .thread("other"))
    defer { replacement.close() }
    replacement.text = "Replacement draft"
    gate.release()
    await finish.value
    XCTAssertEqual(composer.text, "Original draft")
    XCTAssertEqual(replacement.text, "Replacement draft")
    let restored = fixture.composer(root: root, capture: VoiceCaptureFixture())
    defer { restored.close() }
    XCTAssertEqual(restored.voice?.phase, .saved)
  }

  func testDeniedQuotaStopsAndDrainsCaptureWithoutLosingTheRecording() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    capture.finalSeconds = 1
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    let window = try await mountVoiceInsertionTarget(composer)
    defer { unmount(window) }
    let gate = VoiceResponseGate(started: expectation(description: "Quota requested"))
    fixture.state.value.withLock {
      $0.quotaGate = gate
      $0.quotaAllowed = false
    }
    let voice = try XCTUnwrap(composer.voice)
    let starting = try await recordPendingQuota(
      composer, capture: capture, gate: gate, seconds: 15)
    gate.release()
    await starting.value
    XCTAssertEqual(voice.phase, .saved)
    XCTAssertEqual(voice.duration, 16)
    XCTAssertTrue(try XCTUnwrap(voice.error).contains("limit has been reached"))
    XCTAssertEqual(fixture.state.value.withLock { $0.audioUploads }, 0)
    fixture.state.value.withLock {
      $0.quotaGate = nil
      $0.quotaAllowed = true
    }
    await voice.finish()
    XCTAssertEqual(composer.text, "spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadedAudioBytes }, [480_000, 96_000])
    XCTAssertFalse(fixture.state.value.withLock { $0.uploadedBeforeQuota })
  }

  func testFinishingWhileOfflineRetainsAudioForAnExplicitRetryAfterReopening() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    composer.text = "Notes: "
    let window = try await mountVoiceInsertionTarget(composer)
    defer { unmount(window) }
    let gate = VoiceResponseGate(started: expectation(description: "Quota requested"))
    fixture.state.value.withLock {
      $0.quotaGate = gate
      $0.quotaError = URLError(.notConnectedToInternet)
    }
    let voice = try XCTUnwrap(composer.voice)
    let starting = try await recordPendingQuota(
      composer, capture: capture, gate: gate, seconds: 1)
    let finish = Task { await voice.finish() }
    addTeardownBlock { @MainActor in
      gate.release()
      finish.cancel()
      await voice.discard()
      await finish.value
    }
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.phase == .processing
    }
    gate.release()
    await starting.value
    await finish.value
    XCTAssertEqual(voice.phase, .saved)
    XCTAssertTrue(try XCTUnwrap(voice.error).contains("Your recording is saved"))
    XCTAssertEqual(composer.text, "Notes: ")
    XCTAssertEqual(fixture.state.value.withLock { $0.audioUploads }, 0)
    composer.close()
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.phase == .saved
    }
    unmount(window)

    fixture.state.value.withLock {
      $0.quotaGate = nil
      $0.quotaError = nil
    }
    let restored = fixture.composer(root: root, capture: VoiceCaptureFixture())
    defer { restored.close() }
    addTeardownBlock { @MainActor in await restored.voice?.discard() }
    let restoredWindow = try await mountVoiceInsertionTarget(restored)
    defer { unmount(restoredWindow) }
    XCTAssertEqual(restored.voice?.duration, 1)
    await restored.voice?.finish()
    XCTAssertEqual(restored.text, "Notes: spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadedAudioBytes }, [32_000])
    XCTAssertFalse(fixture.state.value.withLock { $0.uploadedBeforeQuota })
  }

  func testDiscardingBeforeQuotaReturnsCannotUploadAudioIntoTheNextRecording() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    let window = try await mountVoiceInsertionTarget(composer)
    defer { unmount(window) }
    let gate = VoiceResponseGate(started: expectation(description: "Quota requested"))
    fixture.state.value.withLock { $0.quotaGate = gate }
    let voice = try XCTUnwrap(composer.voice)
    let starting = try await recordPendingQuota(
      composer, capture: capture, gate: gate, seconds: 16)
    await voice.discard()
    await starting.value
    XCTAssertEqual(voice.phase, .idle)
    fixture.state.value.withLock { $0.quotaGate = nil }
    await voice.start()
    capture.speak(seconds: 1)
    gate.release()
    await voice.finish()
    XCTAssertEqual(composer.text, "spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadedAudioBytes }, [32_000])
    XCTAssertFalse(fixture.state.value.withLock { $0.uploadedBeforeQuota })
  }

  func testLateMicrophonePermissionCannotStartRecordingInAReplacementDraft() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let gate = VoiceResponseGate(
      started: expectation(description: "Microphone permission requested"))
    capture.startGate = gate
    let original = fixture.composer(root: root, capture: capture)
    defer { original.close() }
    original.text = "Original notes"
    let window = try await mountVoiceEditor(original)
    defer { unmount(window) }
    let starting = Task { await original.voice?.start() }
    addTeardownBlock { @MainActor in
      gate.release()
      starting.cancel()
      await starting.value
    }
    await fulfillment(of: [gate.started], timeout: 3)
    original.close()
    unmount(window)
    let replacementCapture = VoiceCaptureFixture()
    let replacement = fixture.composer(
      root: root, capture: replacementCapture, target: .thread("other"))
    defer { replacement.close() }
    let replacementWindow = try await mountVoiceEditor(replacement)
    defer { unmount(replacementWindow) }
    await replacement.voice?.start()
    replacementCapture.speak(seconds: 1)
    await replacement.voice?.finish()
    gate.release()
    await starting.value
    XCTAssertEqual(original.text, "Original notes")
    XCTAssertEqual(replacement.text, "spoken words")
    XCTAssertEqual(fixture.state.value.withLock { $0.audioUploads }, 1)
    let reopened = fixture.composer(root: root, capture: VoiceCaptureFixture())
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Original notes")
    XCTAssertEqual(reopened.voice?.phase, .idle)
  }
}

@MainActor
final class VoiceAudioCaptureTests: XCTestCase {
  func testConfirmedSilenceLeavesDraftUnchangedWithoutVoiceRequests() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    composer.text = "Keep these notes"
    let window = try await mountVoiceEditor(composer)
    defer { unmount(window) }
    let voice = try XCTUnwrap(composer.voice)
    await voice.start()
    // Nonzero microphone offset exercises the system classifier, rather than only
    // the exact-digital-silence shortcut.
    // The duration also leaves an incomplete final classifier window.
    capture.record(Data(repeating: 1, count: 35_200))
    await voice.finish()
    XCTAssertEqual(voice.duration, 1.1, accuracy: 0.0001)
    XCTAssertEqual(composer.text, "Keep these notes")
    XCTAssertEqual(voice.phase, .idle)
    XCTAssertEqual(fixture.state.value.withLock { $0.audioUploads }, 0)
    XCTAssertEqual(fixture.state.value.withLock { $0.polishRequests }, 0)
  }

  func testShortOrQuietSpeechReachesRecognitionEvenInTheFinalPartialWindow() async throws {
    for expected in [200, 32_000, 72_000] {
      let fixture = VoiceComposerFixture()
      let capture = VoiceCaptureFixture()
      let composer = fixture.composer(root: temporaryRootWithTeardown(), capture: capture)
      defer { composer.close() }
      let window = try await mountVoiceEditor(composer)
      defer { unmount(window) }
      let voice = try XCTUnwrap(composer.voice)
      await voice.start()
      switch expected {
      case 200: capture.record(Data(repeating: 1, count: 200))
      case 32_000: capture.speak(seconds: 1, attenuation: 16)
      default:
        capture.record(Data(repeating: 0, count: 64_000))
        capture.speak(seconds: 1, attenuation: 16, sampleLimit: 4_000)
      }
      await voice.finish()
      XCTAssertEqual(composer.text, "spoken words")
      XCTAssertEqual(fixture.state.value.withLock { $0.uploadedAudioBytes }, [expected])
    }
  }

  func testMicrophoneConversionPreservesDurationAndAudibleSamples() throws {
    let format = try XCTUnwrap(
      AVAudioFormat(
        commonFormat: .pcmFormatFloat32, sampleRate: 48_000, channels: 2, interleaved: false))
    let input = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48_000))
    input.frameLength = 48_000
    let channels = try XCTUnwrap(input.floatChannelData)
    for index in 0..<48_000 {
      let value = Float(sin(Double(index) * 2 * .pi * 440 / 48_000)) * 0.3
      channels[0][index] = value
      channels[1][index] = value
    }
    // Resampling can hold frames until end of stream. Check the complete
    // recording for both a single buffer and a continuation across buffers.
    for buffers in [1, 2] {
      let encoder = try VoicePCMEncoder(format: format)
      var bytes = 0
      for _ in 0..<buffers {
        let chunk = try encoder.convert(input)
        XCTAssertGreaterThan(chunk.level, 0.1)
        bytes += chunk.pcm.count
      }
      bytes += try encoder.convert(nil).pcm.count
      XCTAssertEqual(Double(bytes) / 32_000, Double(buffers), accuracy: 0.02)
    }
  }

  func testSuspensionDrainsFinalAudioBeforeTheSavedRecordingCanBeUsed() async throws {
    let fixture = VoiceComposerFixture()
    let root = temporaryRootWithTeardown()
    let capture = VoiceCaptureFixture()
    capture.finalSeconds = 1
    let composer = fixture.composer(root: root, capture: capture)
    defer { composer.close() }
    let window = try await mountVoiceEditor(composer)
    defer { unmount(window) }
    let voice = try XCTUnwrap(composer.voice)
    await voice.start()
    capture.speak(seconds: 1)
    voice.suspend()
    try await waitForBusinessResult(watching: voice.value, in: composer.store) {
      voice.phase == .saved
    }
    XCTAssertEqual(voice.duration, 2)
    await voice.finish()
    XCTAssertEqual(composer.text, "spoken words")
  }
}

@MainActor
extension XCTestCase {
  fileprivate func temporaryRootWithTeardown() -> URL {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    // XCTest runs this after the async teardown blocks registered by the caller.
    addTeardownBlock {
      if FileManager.default.fileExists(atPath: root.path) {
        try FileManager.default.removeItem(at: root)
      }
    }
    return root
  }
}

@MainActor
func mountVoiceEditor(_ composer: ComposerDraftStore) async throws -> UIWindow {
  // Voice insertion takes its destination from the mounted native editor.
  try await mountMentionHost(UIHostingController(rootView: MentionComposerHarness(state: composer)))
}
