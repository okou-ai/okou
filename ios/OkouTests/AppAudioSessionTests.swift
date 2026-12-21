import Foundation
import Synchronization
import XCTest

@testable import Okou

final class AppAudioSessionTests: XCTestCase {
  func testPictureInPictureKeepsItsOwnClaimAcrossRecordingAndPlayback() async throws {
    let system = AudioSessionRecorder()
    let session = AppAudioSession(system: system)
    let picture = UUID()
    let media = UUID()
    let microphone = UUID()
    try await session.acquire(.pictureInPicture, owner: picture)
    XCTAssertEqual(system.state, .init(use: .pictureInPicture, active: true))
    try await session.acquire(.playback, owner: media)
    XCTAssertEqual(system.state, .init(use: .playback, active: true))
    try await session.acquire(.recording, owner: microphone)
    await session.release(owner: media)
    XCTAssertEqual(system.state, .init(use: .recording, active: true))
    await session.release(owner: microphone)
    XCTAssertEqual(system.state, .init(use: .pictureInPicture, active: true))
    await session.release(owner: picture)
    XCTAssertFalse(system.state.active)
  }

  func testAudioOwnershipSurvivesPlaybackFailureAndRetiringRecorders() async throws {
    let system = AudioSessionRecorder()
    let session = AppAudioSession(system: system)
    let play = UUID()
    try await session.preparePlayback()
    XCTAssertEqual(system.state, .init(use: .playback, active: false))
    try await session.acquire(.playback, owner: play)
    XCTAssertEqual(system.state, .init(use: .playback, active: true))
    await session.release(owner: play)
    XCTAssertEqual(system.state, .init(use: .playback, active: false))

    let first = UUID()
    try await session.acquire(.recording, owner: first)
    system.failsActivation = true
    do {
      try await session.acquire(.playback, owner: play)
      XCTFail("Expected playback activation to fail")
    } catch {
      XCTAssertEqual((error as NSError).code, AudioSessionRecorder.activationFailure)
    }
    system.failsActivation = false
    await session.release(owner: play)
    XCTAssertEqual(system.state, .init(use: .recording, active: true))
    await session.release(owner: first)
    XCTAssertEqual(system.state, .init(use: .recording, active: false))

    let next = UUID()
    try await session.acquire(.recording, owner: first)
    try await session.acquire(.recording, owner: next)
    try await session.preparePlayback()
    try await session.acquire(.playback, owner: play)
    await session.release(owner: first)
    XCTAssertEqual(system.state, .init(use: .recording, active: true))
    await session.release(owner: next)
    XCTAssertEqual(system.state, .init(use: .playback, active: true))
    await session.release(owner: play)
    XCTAssertEqual(system.state, .init(use: .playback, active: false))
  }
}

/// Records the session the system would apply; activation can fail like a higher-priority call.
private final class AudioSessionRecorder: AudioSessionSystem {
  struct State: Equatable {
    var use: AppAudioSession.Use?
    var active = false
  }

  static let activationFailure = 560_557_684
  private let current = Mutex(State())
  private let failure = Mutex(false)

  var state: State { current.withLock { $0 } }
  var failsActivation: Bool {
    get { failure.withLock { $0 } }
    set { failure.withLock { $0 = newValue } }
  }

  func configure(_ use: AppAudioSession.Use) throws {
    current.withLock { $0.use = use }
  }

  func setActive(_ active: Bool) throws {
    if active, failsActivation {
      throw NSError(domain: NSOSStatusErrorDomain, code: Self.activationFailure)
    }
    current.withLock { $0.active = active }
  }
}
