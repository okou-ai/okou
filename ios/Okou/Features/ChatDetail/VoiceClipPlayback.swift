import AVFoundation
import ChatData
import ChatDomain
import Foundation

/// The composer and its transcript share one queue and the same scoped attachment resolver.
@MainActor
final class VoiceClipPlayback {
  private let artifacts: ChatArtifacts
  private let audioSession: AppAudioSession
  private let makeOutput: VoiceClipOutputFactory
  private weak var clip: VoiceClipControl?
  private var output: (any VoiceClipOutput)?
  private var operation: Task<Void, Never>?
  private var owner: UUID?
  private var offsets: [TimeInterval] = []
  private var elapsed: TimeInterval = 0

  init(
    artifacts: ChatArtifacts, audioSession: AppAudioSession = .shared,
    output: @escaping VoiceClipOutputFactory = { NativeVoiceClipOutput(assets: $0, report: $1) }
  ) {
    self.artifacts = artifacts
    self.audioSession = audioSession
    makeOutput = output
  }

  func owns(_ control: VoiceClipControl) -> Bool { clip === control }

  func duration(_ ids: [String]) async -> TimeInterval? {
    var total: TimeInterval = 0
    for id in ids {
      guard !Task.isCancelled, let source = try? await asset(for: id),
        let seconds = await Self.duration(of: source)
      else { return nil }
      total += seconds
    }
    return total
  }

  func detach(_ control: VoiceClipControl) {
    if owns(control) { stop() }
  }

  func toggle(_ control: VoiceClipControl) {
    if owns(control), let output, owner != nil {
      output.pause()
      releaseAudio()
      control.render(.paused, elapsed: elapsed)
      return
    }
    if !owns(control) {
      stop()
      clip = control
    }
    guard operation == nil else {
      stop()
      return
    }
    control.render(.loading)
    operation = Task { [weak self, weak control] in
      guard let self, let control else { return }
      await self.start(control)
    }
  }

  private func start(_ control: VoiceClipControl) async {
    let claim = UUID()
    do {
      let output: any VoiceClipOutput
      if let prepared = self.output {
        output = prepared
      } else {
        output = try await prepare(control)
      }
      try Task.checkCancellation()
      try await audioSession.acquire(.playback, owner: claim)
      guard !Task.isCancelled, owns(control) else {
        await audioSession.release(owner: claim)
        return
      }
      owner = claim
      operation = nil
      output.play()
      control.render(.playing, elapsed: elapsed)
    } catch {
      guard !Task.isCancelled, owns(control) else { return }
      fail()
    }
  }

  private func prepare(_ control: VoiceClipControl) async throws -> any VoiceClipOutput {
    var assets: [AVURLAsset] = []
    var offsets: [TimeInterval] = []
    var total: TimeInterval = 0
    var completeDuration = true
    for id in control.fileIDs {
      try Task.checkCancellation()
      let asset = try await asset(for: id)
      offsets.append(total)
      if let seconds = await Self.duration(of: asset) {
        total += seconds
      } else {
        completeDuration = false
      }
      assets.append(asset)
    }
    try Task.checkCancellation()
    guard !assets.isEmpty else { throw URLError(.resourceUnavailable) }
    if completeDuration { control.duration = total }
    let output = makeOutput(assets) { [weak self] event in self?.handle(event) }
    self.output = output
    self.offsets = offsets
    return output
  }

  /// The output reports nothing after it closes, so every event belongs to the current queue.
  private func handle(_ event: VoiceClipOutputEvent) {
    switch event {
    case .progress(let index, let seconds):
      guard owner != nil, offsets.indices.contains(index), seconds.isFinite, seconds >= 0 else {
        return
      }
      elapsed = offsets[index] + seconds
      clip?.render(.playing, elapsed: elapsed)
    case .finished:
      stop()
    case .failed:
      fail()
    }
  }

  private func asset(for id: String) async throws -> AVURLAsset {
    let attachment = ChatArtifact(
      source: .file(id), filename: "Voice recording", contentType: "audio/*", size: nil)
    let resolved = try await artifacts.resolve(attachment)
    return AVURLAsset(url: resolved.contentURL, options: [AVURLAssetHTTPCookiesKey: [HTTPCookie]()])
  }

  private static func duration(of asset: AVURLAsset) async -> TimeInterval? {
    guard let seconds = try? await asset.load(.duration).seconds,
      seconds.isFinite, seconds > 0, seconds < Double(Int32.max)
    else { return nil }
    return seconds
  }

  private func releaseAudio() {
    guard let owner else { return }
    self.owner = nil
    Task { [audioSession] in await audioSession.release(owner: owner) }
  }

  private func fail() {
    let failed = clip
    stop()
    failed?.render(.failed)
  }

  func stop() {
    operation?.cancel()
    operation = nil
    output?.close()
    output = nil
    offsets = []
    elapsed = 0
    clip?.render()
    clip = nil
    releaseAudio()
  }
}
