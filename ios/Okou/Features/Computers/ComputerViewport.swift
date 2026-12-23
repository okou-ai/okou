import AVFoundation
import SwiftUI
import UIKit

/// The display layer and hit testing use the same aspect-fit rectangle, including
/// letterboxing, rotation and magnification. No screen coordinate is a host pixel.
struct DesktopGeometry {
  let fitted: CGRect
  let scale: CGFloat
  let anchor: CGPoint

  /// Keep the touch map stable while the keyboard clears the picture.
  /// Use spare letterbox space for a gap above the shortcut bar.
  static func fit(_ size: CGSize, in bounds: CGRect, visible: CGRect) -> CGRect {
    guard size != .zero, !bounds.isEmpty else { return .zero }
    let full = AVMakeRect(aspectRatio: size, insideRect: bounds)
    let clearance = OkouSpace.xl
    guard !visible.isEmpty, full.maxY + clearance > visible.maxY else { return full }
    var fitted = AVMakeRect(aspectRatio: size, insideRect: visible)
    // Stop at the visible center so short viewports keep the largest usable picture.
    fitted.origin.y = max(fitted.minY, visible.maxY - fitted.height - clearance)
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

  func location(of point: CGPoint) -> CGPoint {
    let rect = video
    return CGPoint(x: rect.minX + point.x * rect.width, y: rect.minY + point.y * rect.height)
  }

  /// A pinch or a smaller keyboard viewport can leave the old pointer offscreen.
  /// Project it locally until the next mouse action, without sending input on zoom.
  func visiblePointer(_ position: CGPoint, in bounds: CGRect) -> CGPoint {
    let visible = video.intersection(bounds)
    guard !visible.isEmpty else { return position }
    let cursor = location(of: position)
    func project(_ value: CGFloat, _ lower: CGFloat, _ upper: CGFloat) -> CGFloat {
      let inset = min(OkouSpace.xxl, (upper - lower) / 2)
      if value < lower { return lower + inset }
      if value > upper { return upper - inset }
      return value
    }
    let projected = CGPoint(
      x: project(cursor.x, visible.minX, visible.maxX),
      y: project(cursor.y, visible.minY, visible.maxY))
    return projected == cursor ? position : point(projected, clamp: true) ?? position
  }

  /// Only spend the outward part of this movement on panning. A pinch close
  /// to an edge must not make a tiny motion recenter the entire picture.
  func following(_ position: CGPoint, delta: CGPoint, in bounds: CGRect) -> Self {
    guard scale > 1, !bounds.isEmpty else { return self }
    func pan(_ value: CGFloat, _ motion: CGFloat, _ lower: CGFloat, _ upper: CGFloat) -> CGFloat {
      let inset = min(OkouSpace.xxl, (upper - lower) / 2)
      if motion > 0 { return min(motion, max(0, value - (upper - inset))) }
      return max(motion, min(0, value - (lower + inset)))
    }
    let cursor = location(of: position)
    let dx = pan(cursor.x, delta.x, bounds.minX, bounds.maxX)
    let dy = pan(cursor.y, delta.y, bounds.minY, bounds.maxY)
    guard dx != 0 || dy != 0 else { return self }
    let target = CGPoint(x: cursor.x - dx, y: cursor.y - dy)
    return placing(position, at: target, magnification: 1)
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

/// Let the keyboard resize a real view. Changing a layout guide alone can
/// leave the video at its previous size until the next touch or rotation.
final class DesktopCanvas: UIView {
  let video = AVSampleBufferDisplayLayer()
  private let ring = CALayer()
  var pointer: CGPoint? { didSet { setNeedsLayout() } }
  var dimensions = CGSize.zero { didSet { setNeedsLayout() } }
  var scale: CGFloat = 1 { didSet { setNeedsLayout() } }
  var anchor = CGPoint(x: 0.5, y: 0.5) { didSet { setNeedsLayout() } }

  override init(frame: CGRect) {
    super.init(frame: frame)
    isUserInteractionEnabled = false
    video.videoGravity = .resizeAspect
    layer.addSublayer(video)
    clipsToBounds = true
    // The video already contains the host cursor. Outline the local click target.
    ring.bounds.size = CGSize(width: OkouSpace.xxl, height: OkouSpace.xxl)
    ring.cornerRadius = ring.bounds.width / 2
    ring.borderWidth = OkouSpace.two
    ring.borderColor = UIColor(OkouMediaColor.foreground).cgColor
    ring.shadowColor = UIColor(OkouMediaColor.scrim).cgColor
    ring.shadowOpacity = 1
    ring.shadowRadius = OkouSpace.one
    ring.shadowOffset = .zero
    layer.addSublayer(ring)
  }

  required init?(coder: NSCoder) { nil }

  var geometry: DesktopGeometry {
    let full = superview?.bounds ?? bounds
    let rect = DesktopGeometry.fit(dimensions, in: full, visible: bounds)
    return DesktopGeometry(fitted: rect, scale: scale, anchor: anchor)
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    // A disappearing mount can have zero bounds while PiP still needs the last video size.
    guard !bounds.isEmpty else { return }
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    let picture = geometry
    video.frame = picture.video
    ring.isHidden = pointer == nil || picture.video.isEmpty
    if let pointer {
      ring.position = picture.location(of: picture.visiblePointer(pointer, in: bounds))
    }
    CATransaction.commit()
  }
}

@MainActor
final class ComputerViewport: UIView {
  private let canvas = DesktopCanvas(frame: .zero)
  private lazy var restingEdge = canvas.bottomAnchor.constraint(equalTo: bottomAnchor)
  var layerForVideo: AVSampleBufferDisplayLayer { canvas.video }
  weak var input: ComputerDesktopInput? {
    didSet { canvas.pointer = trackpad ? input?.position : nil }
  }
  private weak var stream: ComputerStream?
  private var latest: ComputerVideoDecoder.Picture?
  private var waiting = false
  private var dragging = false
  private var trackpad = false
  private var lastDragLocation: CGPoint?
  private weak var scrolling: UIPanGestureRecognizer?
  private var pinchFocus: CGPoint?

  init(stream: ComputerStream) {
    self.stream = stream
    super.init(frame: .zero)
    clipsToBounds = true
    canvas.translatesAutoresizingMaskIntoConstraints = false
    addSubview(canvas)
    keyboardLayoutGuide.usesBottomSafeArea = false
    let keyboardEdge = canvas.bottomAnchor.constraint(equalTo: keyboardLayoutGuide.topAnchor)
    keyboardEdge.priority = .defaultHigh
    NSLayoutConstraint.activate([
      canvas.topAnchor.constraint(equalTo: topAnchor),
      canvas.leadingAnchor.constraint(equalTo: leadingAnchor),
      canvas.trailingAnchor.constraint(equalTo: trailingAnchor),
      keyboardEdge, restingEdge
    ])
    installGestures()
    addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(pinch)))
  }

  func avoidKeyboard(_ active: Bool) {
    // The guide can keep reserving the shortcut bar after the receiver is gone.
    // Use the full viewport whenever there is no desktop keyboard.
    restingEdge.isActive = !active
  }

  func useTrackpad(_ enabled: Bool) {
    guard enabled != trackpad else { return }
    cancelGestures()
    trackpad = enabled
    canvas.pointer = enabled ? input?.position : nil
  }

  private func installGestures() {
    isMultipleTouchEnabled = true
    addGestureRecognizer(DesktopTap(target: self, action: #selector(tap)))
    let secondary = UITapGestureRecognizer(target: self, action: #selector(tap))
    secondary.numberOfTouchesRequired = 2
    addGestureRecognizer(secondary)
    let drag = UIPanGestureRecognizer(target: self, action: #selector(dragPointer))
    drag.maximumNumberOfTouches = 1
    addGestureRecognizer(drag)
    let hold = UILongPressGestureRecognizer(target: self, action: #selector(dragPointer))
    addGestureRecognizer(hold)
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

  func display(_ picture: ComputerVideoDecoder.Picture, paused: Bool) throws {
    latest = picture
    let size = CGSize(
      width: CVPixelBufferGetWidth(picture.image), height: CVPixelBufferGetHeight(picture.image))
    if canvas.dimensions != size { canvas.dimensions = size }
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
    canvas.dimensions = .zero
    fit()
    layerForVideo.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
  }

  func cancelGestures() {
    dragging = false
    scrolling = nil
    pinchFocus = nil
    input?.endDrag()
    lastDragLocation = nil
    for gesture in gestureRecognizers ?? [] {
      gesture.isEnabled = false
      gesture.isEnabled = true
    }
  }

  func fit() {
    cancelGestures()
    canvas.scale = 1
    stream?.zoomed = false
  }

  func toggleZoom() {
    guard canvas.scale == 1 else {
      fit()
      return
    }
    guard let input else { return }
    canvas.anchor = input.position
    canvas.scale = 2
    stream?.zoomed = true
  }

  private func alignPointer(_ input: ComputerDesktopInput) {
    let position = canvas.geometry.visiblePointer(input.position, in: canvas.bounds)
    if position != input.position {
      input.move(to: position)
      canvas.pointer = position
    }
  }

  private func move(_ delta: CGPoint) {
    let picture = canvas.geometry
    let rect = picture.video
    guard let input = activeInput, !rect.isEmpty, delta != .zero else { return }
    let start = picture.visiblePointer(input.position, in: canvas.bounds)
    input.move(
      to: CGPoint(
        x: start.x + delta.x / rect.width,
        y: start.y + delta.y / rect.height))
    canvas.pointer = input.position
    canvas.anchor = picture.following(input.position, delta: delta, in: canvas.bounds).anchor
  }

  @objc private func pinch(_ gesture: UIPinchGestureRecognizer) {
    guard gesture.state == .began || gesture.state == .changed,
      gesture.numberOfTouches == 2, stream?.acceptsInput == true
    else {
      pinchFocus = nil
      return
    }
    let location = gesture.location(in: self)
    if gesture.state == .began { pinchFocus = canvas.geometry.point(location) }
    guard let pinchFocus else { return }
    apply(canvas.geometry.placing(pinchFocus, at: location, magnification: gesture.scale))
    gesture.scale = 1
  }

  private func apply(_ next: DesktopGeometry) {
    canvas.scale = next.scale
    canvas.anchor = next.anchor
    stream?.zoomed = next.scale > 1
  }

  private var activeInput: ComputerDesktopInput? {
    guard stream?.acceptsInput == true, let input, input.controlling
    else { return nil }
    return input
  }

  @objc private func tap(_ gesture: UITapGestureRecognizer) {
    guard let input = activeInput else { return }
    let secondary = gesture.numberOfTouchesRequired == 2
    if trackpad {
      alignPointer(input)
      input.click(secondary: secondary)
    } else {
      guard let point = canvas.geometry.point(gesture.location(in: self)) else { return }
      input.tap(
        at: point, secondary: secondary, repeated: (gesture as? DesktopTap)?.repeated == true)
    }
  }

  @objc private func dragPointer(_ gesture: UIGestureRecognizer) {
    if trackpad, let pan = gesture as? UIPanGestureRecognizer {
      guard pan.state != .cancelled else { return }
      move(pan.translation(in: self))
      pan.setTranslation(.zero, in: self)
      return
    }
    let location = gesture.location(in: self)
    switch gesture.state {
    case .began:
      guard let input = activeInput else { return }
      if trackpad {
        // A stationary long press grabs at the cursor. Subsequent motion is relative.
        lastDragLocation = location
        input.beginDrag(at: canvas.geometry.visiblePointer(input.position, in: canvas.bounds))
      } else {
        let translation = (gesture as? UIPanGestureRecognizer)?.translation(in: self) ?? .zero
        let start = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
        guard let point = canvas.geometry.point(start) else { return }
        input.beginDrag(at: point)
      }
      dragging = true
    case .changed, .ended:
      guard dragging else { return }
      if let previous = lastDragLocation {
        move(CGPoint(x: location.x - previous.x, y: location.y - previous.y))
        lastDragLocation = location
      } else if let point = canvas.geometry.point(location, clamp: true) {
        activeInput?.move(to: point)
      }
    default: break
    }
    if gesture.state != .began && gesture.state != .changed {
      dragging = false
      lastDragLocation = nil
      input?.endDrag()
    }
  }

  @objc private func scroll(_ gesture: UIPanGestureRecognizer) {
    guard gesture.state == .began || gesture.state == .changed,
      stream?.acceptsInput == true, let input
    else {
      if gesture === scrolling { scrolling = nil }
      return
    }
    let delta = gesture.translation(in: self)
    if gesture.state == .began {
      scrolling = nil
      if trackpad {
        alignPointer(input)
      } else {
        let location = gesture.location(in: self)
        let start = CGPoint(x: location.x - delta.x, y: location.y - delta.y)
        guard let point = canvas.geometry.point(start) else { return }
        if input.controlling { input.move(to: point) }
      }
      scrolling = gesture
    }
    guard gesture === scrolling else { return }
    gesture.setTranslation(.zero, in: self)
    if input.controlling {
      input.scroll(CGSize(width: -delta.x, height: -delta.y))
    } else if canvas.scale > 1 {
      let picture = canvas.geometry
      let center = CGPoint(x: picture.fitted.midX, y: picture.fitted.midY)
      guard let point = picture.point(center) else { return }
      let moved = CGPoint(x: center.x + delta.x, y: center.y + delta.y)
      apply(picture.placing(point, at: moved, magnification: 1))
    }
  }
}
