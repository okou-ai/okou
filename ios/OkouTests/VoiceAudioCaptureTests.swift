import AVFoundation
import XCTest

@testable import Okou

/// Only the hardware is simulated. Notifications, resampling and stream delivery
/// run through the microphone adapter used by the composer.
@MainActor
final class VoiceAudioCaptureTests: XCTestCase {
  private struct AudioSystem: AudioSessionSystem {
    func configure(_ use: AppAudioSession.Use) {}
    func setActive(_ active: Bool) {}
  }

  private final class Microphone: NSObject, VoiceInputEngine {
    var tap: (@Sendable (AVAudioPCMBuffer) -> Void)?
    var unavailable = false
    var ready: XCTestExpectation?

    func startInput(_ receive: @escaping @Sendable (AVAudioPCMBuffer) -> Void) throws {
      if unavailable {
        unavailable = false
        throw NativeVoiceAudioCapture.CaptureError.unsupportedFormat
      }
      tap = receive
      ready?.fulfill()
      ready = nil
    }

    func stopInput() { tap = nil }
  }

  private func buffer(rate: Double, sample: Float) throws -> AVAudioPCMBuffer {
    let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: rate, channels: 1))
    let frames = AVAudioFrameCount(rate / 10)
    let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
    buffer.frameLength = frames
    let samples = try XCTUnwrap(buffer.floatChannelData?.pointee)
    samples.update(repeating: sample, count: Int(frames))
    return buffer
  }

  func testRouteChangeKeepsAudioOnBothSidesInTheSameRecording() async throws {
    let mic = Microphone()
    let capture = NativeVoiceAudioCapture(
      session: AppAudioSession(system: AudioSystem()), makeEngine: { mic })
    let stream = try await capture.start()
    defer { capture.stop() }
    let first = try XCTUnwrap(mic.tap)
    first(try buffer(rate: 48_000, sample: 0.5))
    let ready = expectation(description: "The new input route is ready")
    mic.ready = ready
    mic.unavailable = true
    NotificationCenter.default.post(name: .AVAudioEngineConfigurationChange, object: mic)
    await fulfillment(of: [ready], timeout: 3)
    // The retired tap can be in flight when the new microphone begins delivery.
    first(try buffer(rate: 48_000, sample: 0.5))
    let next = try XCTUnwrap(mic.tap)
    next(try buffer(rate: 16_000, sample: -0.5))
    capture.stop()
    var pcm = Data()
    for try await chunk in stream { pcm.append(chunk.pcm) }
    let samples = pcm.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) }
    XCTAssertEqual(Double(samples.count), 3_200, accuracy: 64)
    XCTAssertGreaterThan(try XCTUnwrap(samples.dropFirst(800).first), 0)
    XCTAssertLessThan(try XCTUnwrap(samples.dropFirst(2_400).first), 0)
  }
}
