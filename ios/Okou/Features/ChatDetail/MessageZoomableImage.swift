import SwiftUI

/// Zoom is relative to aspect fit. The focal point is in the image, excluding letterboxing.
@MainActor
final class MessageImageViewport {
  private(set) var magnification: CGFloat = 1
  private(set) var center = CGPoint(x: 0.5, y: 0.5)
  private var pendingHandoff: (() -> Void)?
  var interacting = false {
    didSet {
      guard !interacting, let handoff = pendingHandoff else { return }
      pendingHandoff = nil
      handoff()
    }
  }

  func record(zoom: CGFloat, bounds: CGRect, image: CGSize) {
    guard image.width > 0, image.height > 0 else { return }
    magnification = max(1, zoom)
    center = CGPoint(
      x: image.width > bounds.width ? bounds.midX / image.width : 0.5,
      y: image.height > bounds.height ? bounds.midY / image.height : 0.5)
  }

  func offset(in size: CGSize, image: CGRect) -> CGPoint {
    func axis(_ fraction: CGFloat, _ length: CGFloat, _ visible: CGFloat) -> CGFloat {
      guard length > visible else { return (length - visible) / 2 }
      return min(length - visible, max(0, fraction * length - visible / 2))
    }
    return CGPoint(
      x: image.minX + axis(center.x, image.width, size.width),
      y: image.minY + axis(center.y, image.height, size.height))
  }

  func whenSettled(_ handoff: @escaping () -> Void) {
    if interacting { pendingHandoff = handoff } else { handoff() }
  }
}

struct MessageZoomableImage: UIViewRepresentable {
  let image: UIImage
  var viewport: MessageImageViewport?
  var zoomStep = 0
  var accessibilityLabel = String(localized: "Image. Pinch to zoom, or double tap.")

  func makeUIView(context: Context) -> MessageImageScrollView {
    MessageImageScrollView(image: image, viewport: viewport, accessibilityLabel: accessibilityLabel)
  }
  func updateUIView(_ view: MessageImageScrollView, context: Context) {
    view.zoomChanged = context.environment.imagePreviewZoomChanged
    view.replaceImage(image)
    view.adjustZoom(to: zoomStep)
  }
}

final class MessageImageScrollView: UIScrollView, UIScrollViewDelegate {
  private let imageView: UIImageView
  private let viewport: MessageImageViewport
  private let scalesToFit: Bool
  private var laidOutSize: CGSize = .zero
  private var restoring = false
  private var zoomStep = 0
  var zoomChanged: (@MainActor (Bool) -> Void)?

  init(image: UIImage, viewport: MessageImageViewport?, accessibilityLabel: String) {
    imageView = UIImageView(image: image)
    self.viewport = viewport ?? MessageImageViewport()
    scalesToFit = viewport != nil
    super.init(frame: .zero)
    delegate = self
    contentInsetAdjustmentBehavior = .never
    imageView.frame = CGRect(origin: .zero, size: image.size)
    imageView.isAccessibilityElement = true
    imageView.accessibilityLabel = accessibilityLabel
    imageView.accessibilityCustomActions = [
      UIAccessibilityCustomAction(
        name: String(localized: "Zoom in"), target: self, selector: #selector(zoomIn)),
      UIAccessibilityCustomAction(
        name: String(localized: "Zoom out"), target: self, selector: #selector(zoomOut))
    ]
    addSubview(imageView)
    let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggleZoom(_:)))
    doubleTap.numberOfTapsRequired = 2
    addGestureRecognizer(doubleTap)
  }

  required init?(coder: NSCoder) { nil }

  func replaceImage(_ image: UIImage) {
    guard imageView.image !== image else { return }
    imageView.image = image
    layoutImage()
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    guard bounds.size != laidOutSize else { return }
    layoutImage()
  }

  private func layoutImage() {
    guard let size = imageView.image?.size, size.width > 0, size.height > 0,
      bounds.width > 0, bounds.height > 0, !restoring
    else { return }
    restoring = true
    defer { restoring = false }
    let fit = min(bounds.width / size.width, bounds.height / size.height)
    // Size the zoom target in points so replacing its pixels leaves an active pinch intact.
    let scale = scalesToFit ? fit : min(1, fit)
    let fitted = CGSize(width: size.width * scale, height: size.height * scale)
    maximumZoomScale = max(4, fit * 8) / scale
    guard laidOutSize != bounds.size || imageView.bounds.size != fitted else { return }
    let initialLayout = laidOutSize == .zero
    laidOutSize = bounds.size
    imageView.bounds.size = fitted
    let scaled = CGSize(width: fitted.width * zoomScale, height: fitted.height * zoomScale)
    imageView.center = CGPoint(x: scaled.width / 2, y: scaled.height / 2)
    contentSize = scaled
    if initialLayout {
      // A new pager can inherit the previous view's position, but never its gestures.
      viewport.interacting = false
      setZoomScale(min(maximumZoomScale, viewport.magnification), animated: false)
    }
    centerImage()
    contentOffset = viewport.offset(
      in: bounds.size, image: CGRect(origin: .zero, size: contentSize))
    updatePagingInteraction(zooming: isZooming)
  }

  private func recordViewport() {
    guard !restoring, laidOutSize != .zero, bounds.size == laidOutSize else { return }
    viewport.record(zoom: zoomScale, bounds: bounds, image: contentSize)
  }

  func scrollViewDidScroll(_ scrollView: UIScrollView) { recordViewport() }

  func scrollViewWillBeginDragging(_ scrollView: UIScrollView) {
    viewport.interacting = true
  }

  func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
    if !decelerate && !isZooming { viewport.interacting = false }
  }

  func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
    if !isZooming { viewport.interacting = false }
  }

  func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }
  func scrollViewWillBeginZooming(_ scrollView: UIScrollView, with view: UIView?) {
    viewport.interacting = true
    updatePagingInteraction(zooming: true)
  }
  func scrollViewDidZoom(_ scrollView: UIScrollView) {
    centerImage()
    recordViewport()
    updatePagingInteraction(zooming: isZooming)
  }
  func scrollViewDidEndZooming(
    _ scrollView: UIScrollView, with view: UIView?, atScale scale: CGFloat
  ) {
    recordViewport()
    updatePagingInteraction()
    if !isDragging && !isDecelerating { viewport.interacting = false }
  }

  private func updatePagingInteraction(zooming: Bool = false) {
    guard let zoomChanged else { return }
    let ownsPan = zooming || zoomScale > minimumZoomScale * 1.01
    panGestureRecognizer.isEnabled = ownsPan
    zoomChanged(ownsPan)
  }

  func adjustZoom(to step: Int) {
    guard step != zoomStep else { return }
    let factor = pow(1.6, Double(step - zoomStep))
    zoomStep = step
    setZoomScale(min(maximumZoomScale, max(minimumZoomScale, zoomScale * factor)), animated: true)
  }

  private func centerImage() {
    contentInset = UIEdgeInsets(
      top: max(0, (bounds.height - contentSize.height) / 2),
      left: max(0, (bounds.width - contentSize.width) / 2),
      bottom: 0, right: 0)
  }

  @objc private func zoomIn() -> Bool {
    setZoomScale(min(maximumZoomScale, zoomScale * 1.6), animated: true)
    return true
  }

  @objc private func zoomOut() -> Bool {
    setZoomScale(max(minimumZoomScale, zoomScale / 1.6), animated: true)
    return true
  }

  @objc private func toggleZoom(_ gesture: UITapGestureRecognizer) {
    if zoomScale > minimumZoomScale * 1.1 {
      setZoomScale(minimumZoomScale, animated: true)
    } else {
      let scale = min(maximumZoomScale, minimumZoomScale * 3)
      let point = gesture.location(in: imageView)
      let size = CGSize(width: bounds.width / scale, height: bounds.height / scale)
      zoom(
        to: CGRect(
          x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width,
          height: size.height), animated: true)
    }
  }
}
