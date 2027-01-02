import SwiftUI

/// Zoom is relative to aspect fit. The focal point is in the image, excluding letterboxing.
@MainActor
final class MessageImageViewport {
  private(set) var magnification: CGFloat = 1
  private(set) var center = CGPoint(x: 0.5, y: 0.5)

  func record(zoom: CGFloat, bounds: CGRect, image: CGSize) {
    guard image.width > 0, image.height > 0 else { return }
    magnification = max(1, zoom)
    center = CGPoint(
      x: image.width > bounds.width ? bounds.midX / image.width : 0.5,
      y: image.height > bounds.height ? bounds.midY / image.height : 0.5)
  }

  func offset(in size: CGSize, image: CGSize) -> CGPoint {
    func axis(_ fraction: CGFloat, _ length: CGFloat, _ visible: CGFloat) -> CGFloat {
      guard length > visible else { return (length - visible) / 2 }
      return min(length - visible, max(0, fraction * length - visible / 2))
    }
    return CGPoint(
      x: axis(center.x, image.width, size.width),
      y: axis(center.y, image.height, size.height))
  }
}

struct MessageZoomableImage: UIViewRepresentable {
  let image: UIImage?
  var viewport: MessageImageViewport?
  var document: LocalImageDocument?
  var documentFailed: ((LocalImageDocument) -> Void)?
  var scalesToFit = true
  var zoomStep = 0
  var accessibilityLabel = String(localized: "Image. Pinch to zoom, or double tap.")

  func makeUIView(context: Context) -> MessageImageScrollView {
    MessageImageScrollView(
      viewport: viewport ?? MessageImageViewport(), scalesToFit: scalesToFit,
      accessibilityLabel: accessibilityLabel)
  }
  func updateUIView(_ view: MessageImageScrollView, context: Context) {
    view.zoomChanged = context.environment.imagePreviewZoomChanged
    view.display(image, document: document, failed: documentFailed)
    view.adjustZoom(to: zoomStep)
  }

  static func dismantleUIView(_ view: MessageImageScrollView, coordinator: ()) {
    view.removeDocument()
  }
}

final class MessageImageScrollView: UIScrollView, UIScrollViewDelegate {
  private let target = UIView()
  private let imageView = UIImageView()
  private var webImage: MessageWebImage?
  private let viewport: MessageImageViewport
  private let scalesToFit: Bool
  private var laidOutSize: CGSize = .zero
  private var restoring = false
  private var zoomStep = 0
  var zoomChanged: (@MainActor (Bool) -> Void)?

  init(viewport: MessageImageViewport, scalesToFit: Bool, accessibilityLabel: String) {
    self.viewport = viewport
    self.scalesToFit = scalesToFit
    super.init(frame: .zero)
    delegate = self
    contentInsetAdjustmentBehavior = .never
    target.isAccessibilityElement = true
    target.accessibilityTraits = .image
    target.accessibilityLabel = accessibilityLabel
    target.accessibilityCustomActions = [
      UIAccessibilityCustomAction(
        name: String(localized: "Zoom in"), target: self, selector: #selector(zoomIn)),
      UIAccessibilityCustomAction(
        name: String(localized: "Zoom out"), target: self, selector: #selector(zoomOut))
    ]
    addSubview(target)
    target.addSubview(imageView)
    let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggleZoom(_:)))
    doubleTap.numberOfTapsRequired = 2
    addGestureRecognizer(doubleTap)
  }

  required init?(coder: NSCoder) { nil }

  func display(
    _ image: UIImage?, document: LocalImageDocument?, failed: ((LocalImageDocument) -> Void)?
  ) {
    if webImage?.document !== document { removeDocument() }
    if imageView.image !== image {
      imageView.image = image
      layoutImage()
    }
    guard let document, webImage == nil else { return }
    let web = MessageWebImage(document: document)
    webImage = web
    target.insertSubview(web, belowSubview: imageView)
    imageView.backgroundColor = UIColor(OkouColor.background)
    web.render(in: target, zoom: zoomScale)
    web.didFinish = { [weak self, weak web] success in
      guard let self, let web, webImage === web else { return }
      guard success else {
        failed?(document)
        return
      }
      layoutImage()
      imageView.isHidden = true
    }
    web.loadImage()
  }

  func removeDocument() {
    webImage?.didFinish = nil
    webImage?.stopLoading()
    webImage?.removeFromSuperview()
    webImage = nil
    imageView.isHidden = false
    imageView.backgroundColor = .clear
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    guard bounds.size != laidOutSize else { return }
    layoutImage()
  }

  private func layoutImage() {
    let size = webImage?.imageSize ?? imageView.image?.size ?? bounds.size
    guard size.width > 0, size.height > 0, bounds.width > 0, bounds.height > 0, !restoring
    else { return }
    restoring = true
    defer { restoring = false }
    let fit = min(bounds.width / size.width, bounds.height / size.height)
    // Size the zoom target in points so replacing its pixels leaves an active pinch intact.
    let scale = scalesToFit ? fit : min(1, fit)
    let fitted = CGSize(width: size.width * scale, height: size.height * scale)
    maximumZoomScale = webImage == nil ? max(4, fit * 8) / scale : 8
    guard laidOutSize != bounds.size || target.bounds.size != fitted else { return }
    let initialLayout = laidOutSize == .zero
    laidOutSize = bounds.size
    target.bounds.size = fitted
    imageView.frame = target.bounds
    let scaled = CGSize(width: fitted.width * zoomScale, height: fitted.height * zoomScale)
    target.center = CGPoint(x: scaled.width / 2, y: scaled.height / 2)
    contentSize = scaled
    if initialLayout {
      setZoomScale(min(maximumZoomScale, viewport.magnification), animated: false)
    }
    centerImage()
    contentOffset = viewport.offset(in: bounds.size, image: contentSize)
    webImage?.render(in: target, zoom: zoomScale)
    updatePagingInteraction(zooming: isZooming)
  }

  private func recordViewport() {
    guard !restoring, laidOutSize != .zero, bounds.size == laidOutSize else { return }
    viewport.record(zoom: zoomScale, bounds: bounds, image: contentSize)
  }

  func scrollViewDidScroll(_ scrollView: UIScrollView) { recordViewport() }

  func viewForZooming(in scrollView: UIScrollView) -> UIView? { target }
  func scrollViewWillBeginZooming(_ scrollView: UIScrollView, with view: UIView?) {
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
    webImage?.render(in: target, zoom: scale)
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
      let point = gesture.location(in: target)
      let size = CGSize(width: bounds.width / scale, height: bounds.height / scale)
      zoom(
        to: CGRect(
          x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width,
          height: size.height), animated: true)
    }
  }
}
