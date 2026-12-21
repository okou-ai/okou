import AVKit
import ChatData
import SwiftUI
import WebKit

/// The authenticated workspace keeps the native viewer alive while the Settings
/// presentation is gone. No conversation, agent permission or ticket lives here.
@MainActor @Observable
final class ComputerViewer {
  var current: ComputerStream?
  private weak var restored: UIViewController?

  var floating: ComputerStream? {
    guard let current, current.pip.isFloating else { return nil }
    return current
  }

  func mount(_ stream: ComputerStream) {
    guard current !== stream else { return }
    current?.close()
    current = stream
  }

  // A root SwiftUI cover cannot present while Settings or a chat sheet
  // is open. Restore over the visible presenter in the original window.
  func restore(_ stream: ComputerStream, in window: UIWindow?) -> Bool {
    guard current === stream, let resources = stream.resources,
      var presenter = window?.rootViewController
    else { return false }
    while let next = presenter.presentedViewController { presenter = next }
    guard !presenter.isBeingDismissed, !(presenter is UIAlertController) else { return false }
    let session = ComputerSessionView(
      resources: resources, selection: stream.selection, restored: stream
    )
    .environment(\.computerOrientation, stream.input.orientation)
    let host = UIHostingController(rootView: session)
    host.modalPresentationStyle = .fullScreen
    // AVKit animates the transition from the system window.
    presenter.present(host, animated: false)
    guard host.presentingViewController != nil else { return false }
    restored = host
    return true
  }

  func close() {
    restored?.dismiss(animated: false)
    restored = nil
    current?.close()
  }
}

struct ComputerViewerPrivacy: ViewModifier {
  let resources: RemoteDeviceResources

  func body(content: Content) -> some View {
    content.onReceive(
      NotificationCenter.default.publisher(
        for: UIApplication.protectedDataWillBecomeUnavailableNotification)
    ) { _ in
      resources.viewer.close()
    }
  }
}

/// System PiP is opt-in. Only didStart may dismiss the original viewer.
/// AVKit distinguishes closing the window from requesting UI restoration.
@MainActor @Observable
final class ComputerPictureInPicture: NSObject {
  private enum Phase { case inline, starting, floating, restoring, closed }

  private weak var stream: ComputerStream?
  private weak var window: UIWindow?
  private var controller: AVPictureInPictureController?
  private var phase = Phase.inline
  private var activation: Task<Void, Never>?
  private var restoration: (@Sendable (Bool) -> Void)?
  private var audioID: UUID?
  private(set) var paused = false
  var failed = false

  var available: Bool { controller != nil && phase == .inline }
  var starting: Bool { phase == .starting }
  var isFloating: Bool { phase == .floating }
  var retainsViewer: Bool { phase == .floating || phase == .restoring }

  func prepare(_ layer: AVSampleBufferDisplayLayer, stream: ComputerStream) {
    guard phase == .inline, AVPictureInPictureController.isPictureInPictureSupported() else {
      return
    }
    self.stream = stream
    let source = AVPictureInPictureController.ContentSource(
      sampleBufferDisplayLayer: layer, playbackDelegate: self)
    let controller = AVPictureInPictureController(contentSource: source)
    controller.canStartPictureInPictureAutomaticallyFromInline = false
    controller.requiresLinearPlayback = true
    controller.delegate = self
    self.controller = controller
  }

  func start() {
    guard phase == .inline, let controller, let stream, let view = stream.input.view,
      stream.frame.failure == nil, stream.resources?.viewer.current === stream
    else { return }
    phase = .starting
    activation?.cancel()
    activation = Task { [weak self, weak stream, weak view] in
      guard let self, let stream, let view else { return }
      do {
        // An explicit read-only command also releases held keys and buttons.
        // A toggle here could accidentally give a spectator control.
        let result = try await view.callAsyncJavaScript(
          """
          if (!window.computerInput) return false;
          await window.computerInput({action: 'watch'});
          return true;
          """,
          arguments: [:], in: nil, contentWorld: .defaultClient)
        guard !Task.isCancelled, phase == .starting else { return }
        guard result as? Bool == true, view === stream.input.view else {
          startFailed()
          return
        }
        let claim = UUID()
        try await AppAudioSession.shared.acquire(.pictureInPicture, owner: claim)
        guard !Task.isCancelled, phase == .starting else {
          await AppAudioSession.shared.release(owner: claim)
          return
        }
        audioID = claim
        guard view === stream.input.view,
          view.window?.windowScene?.activationState == .foregroundActive,
          stream.frame.phase == "watching", controller.isPictureInPicturePossible
        else {
          startFailed()
          return
        }
        window = view.window
        controller.startPictureInPicture()
      } catch {
        if !Task.isCancelled { startFailed() }
      }
    }
  }

  private func startFailed() {
    guard phase == .starting else { return }
    phase = .inline
    releaseAudio()
    failed = true
  }

  func appeared() {
    // Also handle opening the same desktop again from Settings.
    if phase == .floating {
      phase = .restoring
      controller?.stopPictureInPicture()
    }
    completeRestoration(true)
  }

  private func completeRestoration(_ restored: Bool) {
    let completion = restoration
    restoration = nil
    completion?(restored)
  }

  private func releaseAudio() {
    guard let audioID else { return }
    self.audioID = nil
    Task { await AppAudioSession.shared.release(owner: audioID) }
  }

  func close() {
    activation?.cancel()
    activation = nil
    guard phase != .closed else { return }
    phase = .closed
    completeRestoration(false)
    controller?.delegate = nil
    controller?.stopPictureInPicture()
    controller?.contentSource = nil
    controller = nil
    releaseAudio()
  }

  private func play(_ playing: Bool) {
    paused = !playing
    if playing {
      do {
        try stream?.viewport?.presentLatest()
      } catch {
        stream?.update(ComputerFrame(phase: "nativeUnavailable"))
      }
    }
    controller?.invalidatePlaybackState()
  }
}

extension ComputerPictureInPicture: @MainActor AVPictureInPictureControllerDelegate {
  func pictureInPictureControllerDidStartPictureInPicture(
    _ pictureInPictureController: AVPictureInPictureController
  ) {
    guard phase == .starting, let stream, let view = stream.input.view,
      stream.resources?.viewer.current === stream
    else {
      pictureInPictureController.stopPictureInPicture()
      return
    }
    stream.input.orientation?.release(view)
    phase = .floating
  }

  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController,
    failedToStartPictureInPictureWithError error: Error
  ) {
    startFailed()
  }

  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController,
    restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler:
      @escaping @Sendable (Bool) -> Void
  ) {
    guard phase == .floating, let stream, let viewer = stream.resources?.viewer,
      viewer.current === stream
    else {
      completionHandler(false)
      return
    }
    phase = .restoring
    restoration = completionHandler
    if !viewer.restore(stream, in: window) {
      stream.close()
    }
  }

  func pictureInPictureControllerDidStopPictureInPicture(
    _ pictureInPictureController: AVPictureInPictureController
  ) {
    releaseAudio()
    if phase == .restoring, restoration == nil {
      phase = .inline
      play(true)
    } else if phase == .floating || phase == .restoring {
      stream?.close()
    } else {
      startFailed()
    }
  }
}

extension ComputerPictureInPicture: @MainActor AVPictureInPictureSampleBufferPlaybackDelegate {
  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController, setPlaying playing: Bool
  ) {
    play(playing)
  }

  func pictureInPictureControllerIsPlaybackPaused(
    _ pictureInPictureController: AVPictureInPictureController
  ) -> Bool { paused }

  func pictureInPictureControllerTimeRangeForPlayback(
    _ pictureInPictureController: AVPictureInPictureController
  ) -> CMTimeRange {
    CMTimeRange(start: .zero, duration: .positiveInfinity)
  }

  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController,
    didTransitionToRenderSize newRenderSize: CMVideoDimensions
  ) {}

  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController,
    skipByInterval skipInterval: CMTime,
    completion completionHandler: @escaping @Sendable () -> Void
  ) {
    completionHandler()
  }
}
