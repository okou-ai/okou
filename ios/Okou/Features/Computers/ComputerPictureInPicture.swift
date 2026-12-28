import AVKit
import ChatData
import SwiftUI

/// The authenticated workspace keeps the native viewer alive while the Settings
/// presentation is gone. No conversation, agent permission or ticket lives here.
@MainActor @Observable
final class ComputerViewer {
  var current: ComputerStream?
  // Session identifiers are scoped to this workspace and connection, never persisted.
  @ObservationIgnored var privacyScreens: [UUID: ComputerPrivacy.Style] = [:]
  @ObservationIgnored var recentTerminals: [UUID: String] = [:]
  #if DEBUG || STAGING
    @ObservationIgnored private var previewTerminals: [UUID: ComputerTerminalPreview] = [:]

    func terminalPreview(for connection: UUID) -> ComputerChannel {
      let host = previewTerminals[connection] ?? ComputerTerminalPreview()
      previewTerminals[connection] = host
      return host.channel
    }
  #endif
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
      let window, var presenter = window.rootViewController
    else { return false }
    while let next = presenter.presentedViewController { presenter = next }
    guard !presenter.isBeingDismissed, !(presenter is UIAlertController) else { return false }
    let session = ComputerSessionView(
      resources: resources, selection: stream.selection, restored: stream
    )
    .environment(\.computerOrientation, stream.input.orientation)
    let host = UIHostingController(rootView: session)
    // Removing the presenting view cancels the root SwiftUI task that owns this workspace.
    host.modalPresentationStyle = .overFullScreen
    host.overrideUserInterfaceStyle = .dark
    // AVKit animates the transition from the system window.
    restored = host
    presenter.present(host, animated: false) { [weak self, weak host, weak stream] in
      guard let stream, self?.current === stream, let host, self?.restored === host else { return }
      host.view.layoutIfNeeded()
      guard let viewport = stream.viewport, viewport.window === window,
        viewport.isDescendant(of: host.view), !viewport.bounds.isEmpty
      else {
        self?.close()
        return
      }
      stream.pip.didPresentViewer()
    }
    return host.presentingViewController != nil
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

  var available: Bool {
    phase == .inline && AVPictureInPictureController.isPictureInPictureSupported()
  }
  var starting: Bool { phase == .starting }
  var isFloating: Bool { phase == .floating }
  var retainsViewer: Bool { phase == .floating || phase == .restoring }

  // Full-screen playback can enter system PiP automatically even with
  // automatic *inline* playback disabled. Only attach AVKit on an explicit tap
  // and retire it on restoration, leaving no eligible source in normal use.
  private func makeController(_ layer: AVSampleBufferDisplayLayer)
    -> AVPictureInPictureController
  {
    let source = AVPictureInPictureController.ContentSource(
      sampleBufferDisplayLayer: layer, playbackDelegate: self)
    let controller = AVPictureInPictureController(contentSource: source)
    controller.canStartPictureInPictureAutomaticallyFromInline = false
    controller.requiresLinearPlayback = true
    controller.delegate = self
    self.controller = controller
    return controller
  }

  private func waitForAvailability(_ controller: AVPictureInPictureController) async {
    guard !controller.isPictureInPicturePossible else { return }
    let (changes, signal) = AsyncStream<Bool>.makeStream()
    let observation = controller.observe(
      \.isPictureInPicturePossible, options: [.initial, .new]
    ) { @Sendable _, change in
      if change.newValue == true { signal.yield(true) }
    }
    let timeout = Task {
      try? await Task.sleep(for: .seconds(3))
      signal.finish()
    }
    defer {
      observation.invalidate()
      timeout.cancel()
      signal.finish()
    }
    for await ready in changes where ready { break }
  }

  func start(_ stream: ComputerStream) {
    guard available, stream.hasVideo, let view = stream.input.view,
      stream.frame.failure == nil, stream.resources?.viewer.current === stream
    else { return }
    self.stream = stream
    phase = .starting
    activation?.cancel()
    activation = Task { [weak self, weak stream, weak view] in
      guard let self, let stream, let view else { return }
      do {
        await stream.watch()
        guard !Task.isCancelled, phase == .starting else { return }
        guard stream.frame.phase == "watching", view === stream.input.view,
          let layer = stream.viewport?.layerForVideo,
          view.window?.windowScene?.activationState == .foregroundActive
        else {
          startFailed()
          return
        }
        let controller = makeController(layer)
        let claim = UUID()
        try await AppAudioSession.shared.acquire(.pictureInPicture, owner: claim)
        guard !Task.isCancelled, phase == .starting else {
          await AppAudioSession.shared.release(owner: claim)
          return
        }
        audioID = claim
        await waitForAvailability(controller)
        guard !Task.isCancelled, phase == .starting else { return }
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
    retireController()
    failed = true
  }

  func appeared() {
    // Reopening the same desktop from Settings initiates a stop without a system callback.
    guard phase == .floating else { return }
    phase = .restoring
    controller?.stopPictureInPicture()
  }

  func didPresentViewer() {
    guard phase == .restoring else { return }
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
    retireController()
  }

  private func retireController() {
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
    guard pictureInPictureController === controller, phase == .starting,
      let stream, let view = stream.input.view,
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
    if pictureInPictureController === controller { startFailed() }
  }

  func pictureInPictureController(
    _ pictureInPictureController: AVPictureInPictureController,
    restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler:
      @escaping @Sendable (Bool) -> Void
  ) {
    guard pictureInPictureController === controller, phase == .floating,
      let stream, let viewer = stream.resources?.viewer,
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
    guard pictureInPictureController === controller else { return }
    retireController()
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
