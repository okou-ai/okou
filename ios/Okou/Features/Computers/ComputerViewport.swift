import AVFoundation
import UIKit

/// The display layer and hit testing use the same aspect-fit rectangle, including
/// letterboxing, rotation and magnification. No screen coordinate is a host pixel.
struct DesktopGeometry {
  let fitted: CGRect
  let scale: CGFloat
  let anchor: CGPoint

  /// Leave the picture in place if the keyboard covers only the bottom margin.
  /// Otherwise shift it up and shrink it only when the full height no longer fits.
  static func fit(_ size: CGSize, in bounds: CGRect, visible: CGRect) -> CGRect {
    guard size != .zero, !bounds.isEmpty else { return .zero }
    let full = AVMakeRect(aspectRatio: size, insideRect: bounds)
    guard !visible.isEmpty, full.maxY > visible.maxY else { return full }
    var fitted = AVMakeRect(aspectRatio: size, insideRect: visible)
    fitted.origin.y = visible.maxY - fitted.height
    return fitted
  }

  var video: CGRect {
    let extra = CGSize(width: fitted.width * (scale - 1), height: fitted.height * (scale - 1))
    return CGRect(
      x: fitted.minX - anchor.x * extra.width, y: fitted.minY - anchor.y * extra.height,
      width: fitted.width + extra.width, height: fitted.height + extra.height)
  }

  func point(_ location: CGPoint, clamp: Bool = false) -> CGPoint? {
    let rect = video
    guard rect.width > 0, rect.height > 0, clamp || rect.contains(location) else { return nil }
    return CGPoint(
      x: min(1, max(0, (location.x - rect.minX) / rect.width)),
      y: min(1, max(0, (location.y - rect.minY) / rect.height)))
  }
}

@MainActor
final class ComputerViewport: UIView {
  let layerForVideo = AVSampleBufferDisplayLayer()
  weak var input: ComputerDesktopInput?
  private weak var stream: ComputerStream?
  private let unobscured = UILayoutGuide()
  private var dimensions = CGSize.zero
  private var latest: ComputerVideoDecoder.Picture?
  private var waiting = false
  private var scale: CGFloat = 1
  private var anchor = CGPoint(x: 0.5, y: 0.5)
  private var dragging = false
  private var scrolling = false

  init(stream: ComputerStream) {
    self.stream = stream
    super.init(frame: .zero)
    clipsToBounds = true
    // Only constrain a guide. Constraining the PiP source itself can zero
    // its size when the original presentation is dismissed.
    addLayoutGuide(unobscured)
    keyboardLayoutGuide.usesBottomSafeArea = false
    NSLayoutConstraint.activate([
      unobscured.topAnchor.constraint(equalTo: topAnchor),
      unobscured.leadingAnchor.constraint(equalTo: leadingAnchor),
      unobscured.trailingAnchor.constraint(equalTo: trailingAnchor),
      unobscured.bottomAnchor.constraint(equalTo: keyboardLayoutGuide.topAnchor)
    ])
    layerForVideo.videoGravity = .resizeAspect
    layer.addSublayer(layerForVideo)
    addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tap)))
    let drag = UIPanGestureRecognizer(target: self, action: #selector(dragPointer))
    drag.maximumNumberOfTouches = 1
    addGestureRecognizer(drag)
    let hold = UILongPressGestureRecognizer(target: self, action: #selector(dragPointer))
    hold.numberOfTouchesRequired = 1
    addGestureRecognizer(hold)
    addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(pinch)))
    let wheel = UIPanGestureRecognizer(target: self, action: #selector(scroll))
    wheel.minimumNumberOfTouches = 2
    wheel.maximumNumberOfTouches = 2
    addGestureRecognizer(wheel)
  }

  required init?(coder: NSCoder) { nil }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { stream?.start(self) }
  }

  private var geometry: DesktopGeometry {
    let rect = DesktopGeometry.fit(dimensions, in: bounds, visible: unobscured.layoutFrame)
    return DesktopGeometry(fitted: rect, scale: scale, anchor: anchor)
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    // A disappearing mount can have zero bounds while PiP still needs the last video size.
    guard !bounds.isEmpty else { return }
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    layerForVideo.frame = geometry.video
    CATransaction.commit()
  }

  func display(_ picture: ComputerVideoDecoder.Picture, paused: Bool) throws {
    latest = picture
    let size = CGSize(
      width: CVPixelBufferGetWidth(picture.image), height: CVPixelBufferGetHeight(picture.image))
    if dimensions != size {
      dimensions = size
      setNeedsLayout()
    }
    if !paused { try presentLatest() }
  }

  func presentLatest() throws {
    guard let latest else { return }
    let renderer = layerForVideo.sampleBufferRenderer
    if renderer.requiresFlushToResumeDecoding {
      renderer.flush(removingDisplayedImage: true, completionHandler: nil)
    }
    if renderer.isReadyForMoreMediaData {
      stopWaiting()
      renderer.enqueue(try latest.sample())
      // Keep input off until the renderer accepts a picture from this display.
      stream?.didEnqueuePicture()
    } else if !waiting {
      // A static desktop may never send another picture after this one.
      waiting = true
      renderer.requestMediaDataWhenReady(on: .main) { [weak self] in
        MainActor.assumeIsolated {
          guard let self, self.waiting else { return }
          self.stopWaiting()
          guard self.stream?.pip.paused == false else { return }
          do {
            try self.presentLatest()
          } catch {
            self.stream?.update(ComputerFrame(phase: "nativeUnavailable"))
          }
        }
      }
    }
  }

  private func stopWaiting() {
    if waiting {
      waiting = false
      layerForVideo.sampleBufferRenderer.stopRequestingMediaData()
    }
  }

  func clear() {
    resetDisplay()
    stream = nil
  }

  func resetDisplay() {
    stopWaiting()
    latest = nil
    input = nil
    dimensions = .zero
    fit()
    for gesture in gestureRecognizers ?? [] {
      gesture.isEnabled = false
      gesture.isEnabled = true
    }
    layerForVideo.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
  }

  func fit() {
    dragging = false
    scrolling = false
    input?.endDrag()
    scale = 1
    stream?.zoomed = false
    setNeedsLayout()
  }

  func toggleZoom() {
    guard scale == 1 else {
      fit()
      return
    }
    guard let input else { return }
    anchor = input.position
    scale = 2
    stream?.zoomed = true
    setNeedsLayout()
  }

  func move(_ delta: CGSize) {
    let rect = geometry.fitted
    guard let input, rect.width > 0, rect.height > 0 else { return }
    input.move(
      to: CGPoint(
        x: input.position.x + delta.width / rect.width,
        y: input.position.y + delta.height / rect.height))
    if scale > 1 {
      anchor = input.position
      setNeedsLayout()
    }
  }

  @objc private func pinch(_ gesture: UIPinchGestureRecognizer) {
    guard let point = geometry.point(gesture.location(in: self)) else { return }
    if gesture.state == .began { anchor = point }
    scale = min(2, max(1, scale * gesture.scale))
    gesture.scale = 1
    stream?.zoomed = scale > 1
    setNeedsLayout()
  }

  private var activeInput: ComputerDesktopInput? {
    guard let stream, stream.isActive(self), !stream.pip.starting, !stream.pip.retainsViewer,
      let input, input.controlling
    else { return nil }
    return input
  }

  @objc private func tap(_ gesture: UITapGestureRecognizer) {
    guard let input = activeInput, let point = geometry.point(gesture.location(in: self))
    else { return }
    input.move(to: point)
    input.click(secondary: false)
  }

  @objc private func dragPointer(_ gesture: UIGestureRecognizer) {
    let location = gesture.location(in: self)
    switch gesture.state {
    case .began:
      guard let input = activeInput else { return }
      let translation = (gesture as? UIPanGestureRecognizer)?.translation(in: self) ?? .zero
      let start = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
      guard let point = geometry.point(start) else { return }
      dragging = true
      input.beginDrag(at: point)
    case .changed, .ended:
      if dragging, let point = geometry.point(location, clamp: true) {
        activeInput?.move(to: point)
      }
    default: break
    }
    if gesture.state != .began && gesture.state != .changed {
      dragging = false
      input?.endDrag()
    }
  }

  @objc private func scroll(_ gesture: UIPanGestureRecognizer) {
    guard let input = activeInput else { return }
    if gesture.state == .began {
      scrolling = false
      guard let point = geometry.point(gesture.location(in: self)) else { return }
      scrolling = true
      input.move(to: point)
    }
    guard scrolling else { return }
    let delta = gesture.translation(in: self)
    gesture.setTranslation(.zero, in: self)
    input.scroll(CGSize(width: -delta.x, height: -delta.y))
  }
}
