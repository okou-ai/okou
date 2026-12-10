import AVFoundation
import Foundation

/// What an output reports while it plays a voice clip queue.
enum VoiceClipOutputEvent {
  /// The position inside the clip at `index` of the queue.
  case progress(index: Int, seconds: TimeInterval)
  /// The last clip played to its end.
  case finished
  case failed
}

/// Plays prepared voice clips in queue order and reports where playback is. It reports nothing
/// after `close()`.
@MainActor
protocol VoiceClipOutput: AnyObject {
  func play()
  func pause()
  func close()
}

typealias VoiceClipOutputFactory =
  @MainActor (
    _ assets: [AVURLAsset], _ report: @escaping @MainActor (VoiceClipOutputEvent) -> Void
  ) -> any VoiceClipOutput

/// Plays the queue through AVFoundation.
@MainActor
final class NativeVoiceClipOutput: VoiceClipOutput {
  private let player: AVQueuePlayer
  private let indices: [ObjectIdentifier: Int]
  private let report: @MainActor (VoiceClipOutputEvent) -> Void
  private var timeObserver: Any?
  private var endObservers: [NSObjectProtocol] = []
  private var itemObservers: [NSKeyValueObservation] = []
  private var closed = false

  init(assets: [AVURLAsset], report: @escaping @MainActor (VoiceClipOutputEvent) -> Void) {
    let items = assets.map { AVPlayerItem(asset: $0) }
    player = AVQueuePlayer(items: items)
    indices = Dictionary(
      uniqueKeysWithValues: items.enumerated().map { (ObjectIdentifier($0.element), $0.offset) })
    self.report = report
    timeObserver = player.addPeriodicTimeObserver(
      forInterval: CMTime(value: 1, timescale: 8), queue: .main
    ) { [weak self] time in
      MainActor.assumeIsolated { self?.progressed(time.seconds) }
    }
    endObservers = [
      NotificationCenter.default.addObserver(
        forName: AVPlayerItem.didPlayToEndTimeNotification, object: items.last, queue: .main
      ) { [weak self] _ in
        MainActor.assumeIsolated { self?.send(.finished) }
      }
    ]
    itemObservers = items.map { item in
      item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
        guard item.status == .failed else { return }
        Task { @MainActor [weak self] in self?.send(.failed) }
      }
    }
  }

  func play() { player.play() }

  func pause() { player.pause() }

  func close() {
    closed = true
    player.pause()
    if let timeObserver { player.removeTimeObserver(timeObserver) }
    timeObserver = nil
    for observer in endObservers { NotificationCenter.default.removeObserver(observer) }
    endObservers = []
    for observer in itemObservers { observer.invalidate() }
    itemObservers = []
    player.removeAllItems()
  }

  private func progressed(_ seconds: TimeInterval) {
    guard let item = player.currentItem, let index = indices[ObjectIdentifier(item)] else {
      return
    }
    send(.progress(index: index, seconds: seconds))
  }

  private func send(_ event: VoiceClipOutputEvent) {
    guard !closed else { return }
    report(event)
  }
}
