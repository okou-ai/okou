import AVFoundation
import SwiftUI
import UIKit

extension DesktopGeometry {
  /// The overview represents the source picture, excluding letterboxing.
  func visibleRegion(in bounds: CGRect) -> CGRect {
    let visible = video.intersection(bounds)
    guard !visible.isEmpty, !visible.isNull,
      let origin = point(visible.origin, clamp: true)
    else { return .zero }
    return CGRect(
      origin: origin,
      size: CGSize(
        width: visible.width / video.width, height: visible.height / video.height))
  }

  func centered(on target: CGPoint, in bounds: CGRect) -> Self {
    guard !bounds.isEmpty, !video.isEmpty else { return self }
    func clamp(_ fraction: CGFloat, _ extent: CGFloat) -> CGFloat {
      let margin = min(0.5, extent / 2)
      return min(1 - margin, max(margin, fraction))
    }
    let center = CGPoint(
      x: clamp(target.x, bounds.width / video.width),
      y: clamp(target.y, bounds.height / video.height))
    return placing(center, at: CGPoint(x: bounds.midX, y: bounds.midY), magnification: 1)
  }
}

/// A second display layer shares decoded samples. Moving the viewport has
/// no dependency on the input writer or the remote cursor position.
final class ComputerNavigator: UIView {
  private let video = AVSampleBufferDisplayLayer()
  private let shade = CAShapeLayer()
  private let outline = CALayer()
  private var offset = CGPoint.zero
  var centerOn: ((CGPoint) -> Void)?

  override init(frame: CGRect) {
    super.init(frame: frame)
    isHidden = true
    clipsToBounds = true
    layer.cornerRadius = OkouRadius.small
    layer.borderColor = UIColor(OkouMediaColor.foreground).withAlphaComponent(0.5).cgColor
    layer.borderWidth = OkouSpace.one
    backgroundColor = UIColor(OkouMediaColor.scrim)
    video.videoGravity = .resizeAspect
    layer.addSublayer(video)
    shade.fillRule = .evenOdd
    shade.fillColor = UIColor(OkouMediaColor.scrim).withAlphaComponent(0.52).cgColor
    layer.addSublayer(shade)
    outline.borderWidth = OkouSpace.two
    outline.borderColor = UIColor(OkouColor.primary).cgColor
    layer.addSublayer(outline)
    let drag = UILongPressGestureRecognizer(target: self, action: #selector(navigate))
    drag.minimumPressDuration = 0
    addGestureRecognizer(drag)
    isAccessibilityElement = true
    accessibilityLabel = computerText("Move viewport")
    accessibilityIdentifier = "computer-overview-map"
    accessibilityTraits = .allowsDirectInteraction
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { nil }

  func show(_ sample: CMSampleBuffer) {
    let renderer = video.sampleBufferRenderer
    if renderer.requiresFlushToResumeDecoding {
      renderer.flush(removingDisplayedImage: true, completionHandler: nil)
    }
    if renderer.isReadyForMoreMediaData { renderer.enqueue(sample) }
  }

  func clear() {
    isHidden = true
    video.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
  }

  func update(_ geometry: DesktopGeometry, in canvas: CGRect) {
    let region = geometry.visibleRegion(in: canvas)
    guard geometry.scale > 1, !region.isEmpty, region.width < 1 || region.height < 1 else {
      if !isHidden { clear() }
      return
    }
    let limit = CGRect(
      x: 0, y: 0, width: min(128, canvas.width / 3),
      height: min(88, canvas.height / 3))
    let size = AVMakeRect(aspectRatio: geometry.video.size, insideRect: limit).size
    frame = CGRect(
      x: canvas.maxX - size.width - OkouSpace.md,
      y: canvas.maxY - size.height - OkouSpace.md, width: size.width, height: size.height)
    video.frame = bounds
    let window = region.applying(CGAffineTransform(scaleX: bounds.width, y: bounds.height))
    outline.frame = window
    let mask = UIBezierPath(rect: bounds)
    mask.append(UIBezierPath(rect: window))
    shade.path = mask.cgPath
    isHidden = false
  }

  @objc private func navigate(_ gesture: UILongPressGestureRecognizer) {
    guard !bounds.isEmpty, gesture.state == .began || gesture.state == .changed else { return }
    let point = gesture.location(in: self)
    if gesture.state == .began {
      let window = outline.frame
      offset =
        window.contains(point)
        ? CGPoint(x: point.x - window.midX, y: point.y - window.midY) : .zero
    }
    centerOn?(
      CGPoint(x: (point.x - offset.x) / bounds.width, y: (point.y - offset.y) / bounds.height))
  }
}
