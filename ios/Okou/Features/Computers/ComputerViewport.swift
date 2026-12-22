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

  /// Keep a picture point under the fingers, even when a second pinch starts
  /// somewhere else on an already magnified picture. Never pan past an edge.
  func placing(_ point: CGPoint, at location: CGPoint, magnification: CGFloat) -> Self {
    let next = min(4, max(1, scale * magnification))
    guard next > 1, !fitted.isEmpty else {
      return Self(fitted: fitted, scale: 1, anchor: .zero)
    }
    let x = (location.x - fitted.minX) / fitted.width
    let y = (location.y - fitted.minY) / fitted.height
    let offset = CGPoint(
      x: min(1, max(0, (next * point.x - x) / (next - 1))),
      y: min(1, max(0, (next * point.y - y) / (next - 1))))
    return Self(fitted: fitted, scale: next, anchor: offset)
  }
}

/// Send the first click immediately. UIKit already decides whether the next
/// contact is a double tap, even when the finger lands a few points away.
private final class DesktopTap: UITapGestureRecognizer {
  private(set) var repeated = false

  override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
    repeated = touches.first?.tapCount == 2
    super.touchesBegan(touches, with: event)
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
  private weak var trackpad: UIView?
  private weak var scrolling: UIPanGestureRecognizer?
  private var pinchFocus: CGPoint?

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
    installGestures(on: self)
    addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(pinch)))
  }

  func makeTrackpad() -> UIView {
    let pad = UIView()
    trackpad = pad
    installGestures(on: pad)
    return pad
  }

  private func installGestures(on surface: UIView) {
    surface.isMultipleTouchEnabled = true
    surface.addGestureRecognizer(DesktopTap(target: self, action: #selector(tap)))
    let secondary = UITapGestureRecognizer(target: self, action: #selector(tap))
    secondary.numberOfTouchesRequired = 2
    surface.addGestureRecognizer(secondary)
    let drag = UIPanGestureRecognizer(target: self, action: #selector(dragPointer))
    drag.maximumNumberOfTouches = 1
    surface.addGestureRecognizer(drag)
    let hold = UILongPressGestureRecognizer(target: self, action: #selector(dragPointer))
    surface.addGestureRecognizer(hold)
    let wheel = UIPanGestureRecognizer(target: self, action: #selector(scroll))
    wheel.minimumNumberOfTouches = 2
    wheel.maximumNumberOfTouches = 2
    surface.addGestureRecognizer(wheel)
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
    layerForVideo.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
  }

  func cancelGestures() {
    dragging = false
    scrolling = nil
    pinchFocus = nil
    input?.endDrag()
    for gesture in (gestureRecognizers ?? []) + (trackpad?.gestureRecognizers ?? []) {
      gesture.isEnabled = false
      gesture.isEnabled = true
    }
  }

  func fit() {
    cancelGestures()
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

  private func move(_ delta: CGPoint) {
    let rect = geometry.fitted
    guard let input = activeInput, !rect.isEmpty else { return }
    input.move(
      to: CGPoint(
        x: input.position.x + delta.x / rect.width,
        y: input.position.y + delta.y / rect.height))
    if scale > 1 {
      anchor = input.position
      setNeedsLayout()
    }
  }

  @objc private func pinch(_ gesture: UIPinchGestureRecognizer) {
    guard gesture.state == .began || gesture.state == .changed,
      gesture.numberOfTouches == 2, stream?.acceptsInput == true
    else {
      pinchFocus = nil
      return
    }
    let location = gesture.location(in: self)
    if gesture.state == .began { pinchFocus = geometry.point(location) }
    guard let pinchFocus else { return }
    apply(geometry.placing(pinchFocus, at: location, magnification: gesture.scale))
    gesture.scale = 1
  }

  private func apply(_ next: DesktopGeometry) {
    scale = next.scale
    anchor = next.anchor
    stream?.zoomed = scale > 1
    setNeedsLayout()
  }

  private var activeInput: ComputerDesktopInput? {
    guard stream?.acceptsInput == true, let input, input.controlling
    else { return nil }
    return input
  }

  @objc private func tap(_ gesture: UITapGestureRecognizer) {
    guard let input = activeInput else { return }
    let secondary = gesture.numberOfTouchesRequired == 2
    if gesture.view === self {
      guard let point = geometry.point(gesture.location(in: self)) else { return }
      input.tap(
        at: point, secondary: secondary, repeated: (gesture as? DesktopTap)?.repeated == true)
    } else if gesture.view === trackpad {
      input.click(secondary: secondary)
    }
  }

  @objc private func dragPointer(_ gesture: UIGestureRecognizer) {
    if let pad = trackpad, gesture.view === pad {
      if let pan = gesture as? UIPanGestureRecognizer {
        guard pan.state != .cancelled else { return }
        move(pan.translation(in: pad))
        pan.setTranslation(.zero, in: pad)
      } else if gesture.state == .began {
        activeInput?.click(secondary: true)
      }
      return
    }
    guard gesture.view === self else { return }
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
    guard gesture.state == .began || gesture.state == .changed,
      stream?.acceptsInput == true, let input, let surface = gesture.view,
      surface === self || surface === trackpad
    else {
      if gesture === scrolling { scrolling = nil }
      return
    }
    let delta = gesture.translation(in: surface)
    if gesture.state == .began {
      scrolling = nil
      if surface === self {
        let location = gesture.location(in: surface)
        let start = CGPoint(x: location.x - delta.x, y: location.y - delta.y)
        guard let point = geometry.point(start) else { return }
        if input.controlling { input.move(to: point) }
      }
      scrolling = gesture
    }
    guard gesture === scrolling else { return }
    gesture.setTranslation(.zero, in: surface)
    if input.controlling {
      input.scroll(CGSize(width: -delta.x, height: -delta.y))
    } else if scale > 1 {
      let picture = geometry
      let center = CGPoint(x: picture.fitted.midX, y: picture.fitted.midY)
      guard let point = picture.point(center) else { return }
      let moved = CGPoint(x: center.x + delta.x, y: center.y + delta.y)
      apply(picture.placing(point, at: moved, magnification: 1))
    }
  }
}
