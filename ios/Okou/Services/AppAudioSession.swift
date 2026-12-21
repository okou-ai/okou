import AVFoundation
import OSLog

/// The system boundary for the process-wide audio session; tests substitute a recorder.
protocol AudioSessionSystem: Sendable {
  func configure(_ use: AppAudioSession.Use) throws
  func setActive(_ active: Bool) throws
}

struct AppleAudioSessionSystem: AudioSessionSystem {
  func configure(_ use: AppAudioSession.Use) throws {
    let audio = AVAudioSession.sharedInstance()
    switch use {
    case .recording:
      try audio.setCategory(
        .playAndRecord, mode: .measurement, options: [.defaultToSpeaker, .allowBluetoothHFP])
    case .pictureInPicture:
      try audio.setCategory(.playback, mode: .moviePlayback, options: .mixWithOthers)
    case .playback:
      // Requested media stays audible in Silent Mode, unlike the default solo-ambient category.
      try audio.setCategory(.playback, mode: .default)
    }
  }

  func setActive(_ active: Bool) throws {
    let audio = AVAudioSession.sharedInstance()
    if active {
      try audio.setActive(true)
    } else {
      // Lets interrupted audio in other apps resume.
      try audio.setActive(false, options: .notifyOthersOnDeactivation)
    }
  }
}

/// Serialize process-wide activation off the UI actor. Each use has a distinct
/// owner. Recording takes priority, then audible media, then silent desktop PiP.
/// A retiring owner cannot release a newer claim.
actor AppAudioSession {
  enum Use: Sendable { case recording, playback, pictureInPicture }

  static let shared = AppAudioSession(system: AppleAudioSessionSystem())

  private let system: any AudioSessionSystem
  private let log = Logger(subsystem: "ai.okou.ios", category: "Audio")
  private var recording: UUID?
  private var playback: UUID?
  private var pictureInPicture: UUID?

  private var use: Use {
    if recording != nil { return .recording }
    if playback != nil { return .playback }
    return .pictureInPicture
  }

  init(system: any AudioSessionSystem) {
    self.system = system
  }

  /// Selects playback for a player that has not started, without interrupting other audio.
  func preparePlayback() throws {
    guard recording == nil, pictureInPicture == nil else { return }
    try system.configure(.playback)
  }

  func acquire(_ use: Use, owner: UUID) throws {
    let previous = (recording, playback, pictureInPicture)
    switch use {
    case .recording: recording = owner
    case .playback: playback = owner
    case .pictureInPicture: pictureInPicture = owner
    }
    do {
      try system.configure(self.use)
      try system.setActive(true)
    } catch {
      (recording, playback, pictureInPicture) = previous
      let failure = error as NSError
      log.error(
        "event=audio.session.acquire.failed use=\(String(describing: use), privacy: .public) error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code)"
      )
      throw error
    }
  }

  func release(owner: UUID) {
    if recording == owner {
      recording = nil
    } else if playback == owner {
      playback = nil
    } else if pictureInPicture == owner {
      pictureInPicture = nil
    } else {
      return
    }
    do {
      if recording == nil, playback == nil, pictureInPicture == nil {
        try system.setActive(false)
      } else {
        try system.configure(self.use)
      }
    } catch {
      let failure = error as NSError
      log.error(
        "event=audio.session.release.failed error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code)"
      )
    }
  }
}
