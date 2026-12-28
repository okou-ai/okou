import AVKit
import OSLog
import SwiftUI

/// The native player decides when there is enough data to start or resume playback.
/// Started media claims the shared playback session, so Silent Mode cannot mute it.
struct MessageMediaPlayer: View {
  let url: URL?
  let autoplays: Bool
  let retry: () -> Void
  @State private var player: AVPlayer?
  @State private var failure: String?
  @State private var audioFailure: String?
  @State private var openedAt = ContinuousClock.now
  @State private var waitingSince: ContinuousClock.Instant?
  @State private var slow = false

  private static let log = Logger(subsystem: "ai.okou.ios", category: "MediaPlayer")

  private static let audioUnavailable =
    "Audio is unavailable right now. End any call or recording in another app, then try again."

  private enum PlaybackEvent: Sendable {
    case failed(Error?)
    case timeControl(AVPlayer.TimeControlStatus)
  }

  var body: some View {
    ZStack {
      if let failure {
        OkouEmptyState("Unable to open result", icon: "file-warning", description: Text(failure)) {
          Button("Retry", action: retry)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
      } else {
        VStack(spacing: 0) {
          if let audioFailure {
            OkouLoadErrorRow(message: audioFailure) {
              self.audioFailure = nil
              player?.play()
            }
            .padding(.horizontal, OkouSpace.lg)
          } else if slow {
            OkouLoadErrorRow(
              message: String(
                localized: "This video is loading slowly. Please wait.", table: "VideoPreview"),
              actionTitle: "Retry"
            ) { retry() }
            .padding(.horizontal, OkouSpace.lg)
          }
          VideoPlayer(player: player)
            // Once AVKit is active, the center belongs to its play/pause button.
            .overlay(alignment: waitingSince == nil ? .center : .top) {
              if url == nil || (autoplays && player == nil) || waitingSince != nil {
                ProgressView()
                  .tint(OkouMediaColor.foreground)
                  .padding(OkouSpace.md)
                  .background(OkouMediaColor.scrim.opacity(0.55), in: Circle())
                  .padding(.top, waitingSince == nil ? 0 : OkouSpace.md)
                  .accessibilityLabel("Loading result…")
                  .allowsHitTesting(false)
              }
            }
        }
      }
    }
    .task(id: url) { await play() }
    .task(id: waitingSince) {
      guard let start = waitingSince else { return }
      let deadline = start.advanced(by: .seconds(10))
      do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
      guard !Task.isCancelled, waitingSince == start,
        let player, player.timeControlStatus == .waitingToPlayAtSpecifiedRate
      else { return }
      slow = true
      let reason = player.reasonForWaitingToPlay?.rawValue ?? "unspecified"
      Self.log.notice("event=video.buffer.slow reason=\(reason, privacy: .public)")
    }
    .onDisappear { player?.pause() }
  }

  private func updateBuffering(_ status: AVPlayer.TimeControlStatus, player: AVPlayer) {
    if status == .waitingToPlayAtSpecifiedRate {
      guard waitingSince == nil else { return }
      waitingSince = .now
      let reason = player.reasonForWaitingToPlay?.rawValue ?? "unspecified"
      Self.log.info("event=video.buffer.started reason=\(reason, privacy: .public)")
    } else if let start = waitingSince {
      waitingSince = nil
      slow = false
      Self.log.info(
        "event=video.buffer.ended elapsed=\(start.duration(to: .now).description, privacy: .public) status=\(status.rawValue)"
      )
    }
  }

  private func play() async {
    failure = nil
    audioFailure = nil
    waitingSince = nil
    slow = false
    guard let url else { return }
    let owner = UUID()
    do {
      // Selected before the player exists, so its first output is not muted.
      try await AppAudioSession.shared.preparePlayback()
    } catch {
      audioFailure = Self.audioUnavailable
    }
    guard !Task.isCancelled else { return }
    // Signed storage receives no app credentials or shared cookies.
    let asset = AVURLAsset(url: url, options: [AVURLAssetHTTPCookiesKey: [HTTPCookie]()])
    let item = AVPlayerItem(asset: asset)
    let player = AVPlayer(playerItem: item)
    self.player = player
    let (events, continuation) = AsyncStream<PlaybackEvent>.makeStream()
    let itemStatus = item.observe(\.status, options: [.initial, .new]) { @Sendable item, _ in
      if item.status == .failed { continuation.yield(.failed(item.error)) }
    }
    let playing = player.observe(\.timeControlStatus, options: [.new]) { @Sendable player, _ in
      continuation.yield(.timeControl(player.timeControlStatus))
    }
    let failedToFinish = NotificationCenter.default.addObserver(
      forName: AVPlayerItem.failedToPlayToEndTimeNotification, object: item, queue: nil
    ) { notification in
      continuation.yield(
        .failed(notification.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error))
    }
    defer {
      itemStatus.invalidate()
      playing.invalidate()
      NotificationCenter.default.removeObserver(failedToFinish)
      continuation.finish()
      player.pause()
      player.replaceCurrentItem(with: nil)
      if self.player === player {
        self.player = nil
        waitingSince = nil
        slow = false
      }
      Task { await AppAudioSession.shared.release(owner: owner) }
    }
    if autoplays { player.play() }
    var claimed = false
    var started = false
    for await event in events {
      guard !Task.isCancelled else { return }
      switch event {
      case .failed(let error):
        let cause = error ?? item.error ?? URLError(.cannotLoadFromNetwork)
        let native = cause as NSError
        Self.log.error(
          "event=media.playback.failed error_domain=\(native.domain, privacy: .public) error_code=\(native.code)"
        )
        failure = MessageArtifactStore.message(for: cause)
        return
      case .timeControl(let status):
        if autoplays {
          updateBuffering(status, player: player)
          if status == .playing, !started {
            started = true
            let elapsed = openedAt.duration(to: .now) / Duration.milliseconds(1)
            Self.log.notice("event=video.playback.started elapsed_ms=\(Int(elapsed))")
          }
        }
        if status == .paused {
          claimed = false
          continue
        }
        // Native controls start playback, so claim on each start rather than only on autoplay.
        guard !claimed else { break }
        do {
          try await AppAudioSession.shared.acquire(.playback, owner: owner)
          guard !Task.isCancelled else { return }
          claimed = true
          audioFailure = nil
        } catch {
          guard !Task.isCancelled else { return }
          player.pause()
          audioFailure = Self.audioUnavailable
        }
      }
    }
  }
}
