import AVFoundation
import ChatData
import Foundation
import Synchronization

struct VoiceAudioChunk: Sendable {
  let pcm: Data
  let level: Float
}

@MainActor
protocol VoiceAudioCapture: AnyObject {
  func requestPermission() async throws
  func start() async throws -> AsyncThrowingStream<VoiceAudioChunk, Error>
  func stop()
}

/// The microphone boundary. A route change invalidates the installed tap.
@MainActor
protocol VoiceInputEngine: AnyObject {
  func startInput(_ receive: @escaping @Sendable (AVAudioPCMBuffer) -> Void) throws
  func stopInput()
}

extension AVAudioEngine: VoiceInputEngine {
  func startInput(_ receive: @escaping @Sendable (AVAudioPCMBuffer) -> Void) throws {
    let input = inputNode
    prepare()
    let hardware = input.inputFormat(forBus: 0)
    guard hardware.sampleRate > 0, hardware.channelCount > 0 else {
      throw NativeVoiceAudioCapture.CaptureError.unsupportedFormat
    }
    input.installTap(onBus: 0, bufferSize: 4_096, format: nil) { @Sendable buffer, _ in
      receive(buffer)
    }
    do {
      try start()
    } catch {
      stopInput()
      throw error
    }
  }

  func stopInput() {
    inputNode.removeTap(onBus: 0)
    stop()
  }
}

@MainActor
final class NativeVoiceAudioCapture: VoiceAudioCapture {
  private let session: AppAudioSession
  private let makeEngine: @MainActor () -> any VoiceInputEngine
  private var sessionOwner: UUID?
  private var engine: (any VoiceInputEngine)?
  private var encoder: VoicePCMEncoder?
  private var continuation: AsyncThrowingStream<VoiceAudioChunk, Error>.Continuation?
  private var observers: [NSObjectProtocol] = []
  private var recovery: Task<Void, Never>?

  init(
    session: AppAudioSession = .shared,
    makeEngine: @escaping @MainActor () -> any VoiceInputEngine = { AVAudioEngine() }
  ) {
    self.session = session
    self.makeEngine = makeEngine
  }

  func requestPermission() async throws {
    guard await AVAudioApplication.requestRecordPermission() else {
      throw CaptureError.permissionDenied
    }
  }

  func start() async throws -> AsyncThrowingStream<VoiceAudioChunk, Error> {
    try Task.checkCancellation()
    let owner = UUID()
    try await session.acquire(.recording, owner: owner)
    guard !Task.isCancelled else {
      await session.release(owner: owner)
      throw CancellationError()
    }
    let engine = makeEngine()
    let (stream, continuation) = AsyncThrowingStream<VoiceAudioChunk, Error>.makeStream()
    self.engine = engine
    sessionOwner = owner
    self.continuation = continuation
    observers = [
      NotificationCenter.default.addObserver(
        forName: AVAudioSession.interruptionNotification, object: AVAudioSession.sharedInstance(),
        queue: nil
      ) { [weak self] notification in
        guard let raw = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
          AVAudioSession.InterruptionType(rawValue: raw) == .began
        else { return }
        Task { @MainActor [weak self] in
          guard self?.sessionOwner == owner else { return }
          self?.stop()
        }
      },
      NotificationCenter.default.addObserver(
        forName: .AVAudioEngineConfigurationChange, object: engine, queue: nil
      ) { [weak self] _ in
        Task { @MainActor [weak self] in
          guard let self, sessionOwner == owner else { return }
          recoverInput(owner: owner)
        }
      }
    ]
    do {
      try startInput()
    } catch CaptureError.unsupportedFormat {
      // HFP may temporarily report no input while the route settles.
      recoverInput(owner: owner)
    } catch {
      finish(throwing: error)
      throw error
    }
    return stream
  }

  private func startInput() throws {
    guard let engine, let continuation else { return }
    let encoder = VoicePCMEncoder(continuation: continuation)
    do {
      try engine.startInput { buffer in encoder.receive(buffer) }
      self.encoder = encoder
    } catch {
      try encoder.drain()
      throw error
    }
  }

  private func detachInput() throws {
    guard let encoder else { return }
    engine?.stopInput()
    self.encoder = nil
    try encoder.drain()
  }

  private func recoverInput(owner: UUID) {
    guard recovery == nil else { return }
    recovery = Task { [weak self] in
      guard let self, sessionOwner == owner else { return }
      defer { if sessionOwner == owner { recovery = nil } }
      do {
        try detachInput()
        // The hardware can still be unavailable immediately after a route change.
        for delay in [100, 250, 500] {
          do {
            try startInput()
            return
          } catch {
            try await Task.sleep(for: .milliseconds(delay))
            guard sessionOwner == owner, !Task.isCancelled else { return }
          }
        }
        try startInput()
      } catch {
        guard sessionOwner == owner, !Task.isCancelled else { return }
        finish(throwing: error)
      }
    }
  }

  func stop() {
    finish(throwing: nil)
  }

  private func finish(throwing failure: Error?) {
    guard let owner = sessionOwner else { return }
    sessionOwner = nil
    recovery?.cancel()
    recovery = nil
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
    observers.removeAll()
    do {
      try detachInput()
      continuation?.finish(throwing: failure.map(CaptureError.inputFailed))
    } catch { continuation?.finish(throwing: CaptureError.inputFailed(error)) }
    engine = nil
    continuation = nil
    Task { [session] in await session.release(owner: owner) }
  }

  enum CaptureError: LocalizedError {
    case permissionDenied, unsupportedFormat
    case inputFailed(Error)
    var errorDescription: String? {
      switch self {
      case .permissionDenied:
        String(localized: "Allow microphone access in Settings to use voice input.")
      case .unsupportedFormat, .inputFailed:
        String(localized: "Couldn't start recording. Try again.")
      }
    }
  }
}

/// A tap can deliver its last buffer concurrently with removal. Serialize conversion,
/// delivery and draining so retired taps cannot write into the next route.
private final class VoicePCMEncoder: Sendable {
  private struct State {
    var converter: AVAudioConverter?
    var closed = false
  }

  private let state = Mutex(State())
  private let continuation: AsyncThrowingStream<VoiceAudioChunk, Error>.Continuation

  init(continuation: AsyncThrowingStream<VoiceAudioChunk, Error>.Continuation) {
    self.continuation = continuation
  }

  func receive(_ buffer: AVAudioPCMBuffer) {
    state.withLock { state in
      guard !state.closed, buffer.frameLength > 0 else { return }
      do {
        // The first buffer reports the negotiated format. It can also change
        // before the configuration notification reaches the main actor.
        if state.converter?.inputFormat != buffer.format {
          if let previous = state.converter { try convert(nil, using: previous) }
          state.converter = try makeConverter(format: buffer.format)
        }
        if let converter = state.converter { try convert(buffer, using: converter) }
      } catch {
        state.closed = true
        continuation.finish(throwing: NativeVoiceAudioCapture.CaptureError.inputFailed(error))
      }
    }
  }

  func drain() throws {
    try state.withLock { state in
      guard !state.closed else { return }
      state.closed = true
      if let converter = state.converter { try convert(nil, using: converter) }
    }
  }

  private func makeConverter(format: AVAudioFormat) throws -> AVAudioConverter {
    guard format.sampleRate > 0, format.channelCount > 0,
      let output = AVAudioFormat(
        commonFormat: .pcmFormatInt16, sampleRate: Double(VoiceDraftSession.sampleRate),
        channels: 1, interleaved: true),
      let converter = AVAudioConverter(from: format, to: output)
    else { throw NativeVoiceAudioCapture.CaptureError.unsupportedFormat }
    return converter
  }

  private func convert(_ input: AVAudioPCMBuffer?, using converter: AVAudioConverter) throws {
    var result = Data()
    var supplied = false
    var status = AVAudioConverterOutputStatus.haveData
    while status == .haveData {
      guard let output = AVAudioPCMBuffer(pcmFormat: converter.outputFormat, frameCapacity: 4_096)
      else { throw NativeVoiceAudioCapture.CaptureError.unsupportedFormat }
      var error: NSError?
      status = converter.convert(to: output, error: &error) { _, state in
        if let input, !supplied {
          supplied = true
          state.pointee = .haveData
          return input
        }
        state.pointee = input == nil ? .endOfStream : .noDataNow
        return nil
      }
      if let error { throw error }
      if status == .error { throw NativeVoiceAudioCapture.CaptureError.unsupportedFormat }
      if let samples = output.int16ChannelData?.pointee {
        result.append(Data(bytes: samples, count: Int(output.frameLength) * 2))
      }
    }
    let energy = result.withUnsafeBytes { bytes -> Float in
      let samples = bytes.bindMemory(to: Int16.self)
      guard !samples.isEmpty else { return 0 }
      let sum = samples.reduce(Float(0)) { sum, value in
        let normalized = Float(value) / 32_768
        return sum + normalized * normalized
      }
      return min(1, sqrt(sum / Float(samples.count)) * 5)
    }
    if !result.isEmpty { continuation.yield(VoiceAudioChunk(pcm: result, level: energy)) }
  }
}
