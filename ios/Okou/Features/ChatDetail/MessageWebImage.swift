import Foundation
import ImageIO
import SwiftUI
import UniformTypeIdentifiers
import WebKit

/// An image document lets WebKit tile large originals and play animated images without allocating
/// a full bitmap in the app. The document can read only its own directory and has no network access.
final class LocalImageDocument: Sendable {
  let directory: URL
  let page: URL

  nonisolated init?(image: URL) throws {
    // A downloaded attachment keeps its display name, which may have no extension.
    let source = CGImageSourceCreateWithURL(image as CFURL, nil)
    let detectedType = source.flatMap { CGImageSourceGetType($0) }.flatMap { UTType($0 as String) }
    let ext = detectedType?.preferredFilenameExtension ?? image.pathExtension.lowercased()
    let types = [
      "png", "apng", "jpg", "jpeg", "gif", "webp", "avif", "heic", "heif", "svg", "bmp", "tiff",
      "tif", "ico"
    ]
    guard types.contains(ext) else { return nil }
    let files = FileManager.default
    directory = files.temporaryDirectory.appendingPathComponent(
      UUID().uuidString, isDirectory: true)
    page = directory.appendingPathComponent("index.html")
    try files.createDirectory(at: directory, withIntermediateDirectories: true)
    do {
      let name = "image.\(ext)"
      let asset = directory.appendingPathComponent(name)
      // Both the import and the download cache are app-owned local files. A hard link retains the
      // original without copying a large attachment or widening WebKit's file access.
      try files.linkItem(at: image, to: asset)
      let label = String(localized: "Image. Pinch to zoom, or double tap.")
      let html = """
        <!doctype html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=8">
        <meta http-equiv="Content-Security-Policy"
          content="default-src 'none'; img-src file: data:; style-src 'unsafe-inline'">
        <style>html,body,img{width:100%;height:100%;margin:0}img{display:block;object-fit:contain}</style>
        </head><body><img src="\(name)" alt="\(label)"></body></html>
        """
      try html.write(to: page, atomically: true, encoding: .utf8)
    } catch {
      try? files.removeItem(at: directory)
      throw error
    }
  }

  deinit { try? FileManager.default.removeItem(at: directory) }
}

struct MessageWebImage: UIViewRepresentable {
  let document: LocalImageDocument
  let loaded: @MainActor (Result<Void, Error>) -> Void

  func makeCoordinator() -> Coordinator { Coordinator() }

  func makeUIView(context: Context) -> MessageImageWebView {
    let view = MessageImageWebView()
    context.coordinator.loaded = loaded
    view.navigationDelegate = context.coordinator
    view.scrollView.delegate = context.coordinator
    view.load(document)
    return view
  }

  func updateUIView(_ view: MessageImageWebView, context: Context) {
    view.handlePan = context.environment.imagePreviewPan
    context.coordinator.zoomChanged = context.environment.imagePreviewZoomChanged
    context.coordinator.updatePan(view.scrollView)
  }

  static func dismantleUIView(_ view: MessageImageWebView, coordinator: Coordinator) {
    coordinator.loaded = nil
    view.navigationDelegate = nil
    view.scrollView.delegate = nil
    view.stopLoading()
  }

  final class Coordinator: NSObject, WKNavigationDelegate, UIScrollViewDelegate {
    var loaded: (@MainActor (Result<Void, Error>) -> Void)?
    var zoomChanged: (@MainActor (Bool) -> Void)?
    private var ownsPan = false

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
      // Navigation can finish before WebKit has decoded and painted the original.
      let painted = """
        await document.images[0].decode();
        await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
        """
      webView.callAsyncJavaScript(
        painted, arguments: [:], in: nil, contentWorld: .defaultClient,
        completionHandler: { [weak self] result in
          self?.loaded?(result.map { _ in () })
        })
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
      loaded?(.failure(error))
    }

    func webView(
      _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
      withError error: Error
    ) {
      loaded?(.failure(error))
    }

    func scrollViewWillBeginZooming(_ scrollView: UIScrollView, with view: UIView?) {
      updatePan(scrollView, zooming: true)
    }

    func scrollViewDidZoom(_ scrollView: UIScrollView) { updatePan(scrollView) }

    func scrollViewDidEndZooming(
      _ scrollView: UIScrollView, with view: UIView?, atScale scale: CGFloat
    ) {
      updatePan(scrollView)
    }

    func updatePan(_ scrollView: UIScrollView, zooming: Bool = false) {
      let zoomed =
        zooming || scrollView.isZooming || scrollView.zoomScale > scrollView.minimumZoomScale * 1.01
      scrollView.panGestureRecognizer.isEnabled = zoomChanged == nil || zoomed
      if zoomed != ownsPan {
        ownsPan = zoomed
        zoomChanged?(zoomed)
      }
    }
  }
}

/// WebKit owns pinch and pan inside the image. Observe the same native scroll view for dismissal.
final class MessageImageWebView: WKWebView {
  var handlePan: (@MainActor (UIPanGestureRecognizer) -> Void)?
  private let panDelegate = ImagePreviewPan.Coordinator()

  init() {
    let configuration = WKWebViewConfiguration()
    configuration.defaultWebpagePreferences.allowsContentJavaScript = false
    configuration.websiteDataStore = .nonPersistent()
    super.init(frame: .zero, configuration: configuration)
    isOpaque = false
    backgroundColor = .clear
    scrollView.backgroundColor = .clear
    scrollView.contentInsetAdjustmentBehavior = .never
    let pan = UIPanGestureRecognizer(target: self, action: #selector(didPan(_:)))
    panDelegate.configure(pan)
    scrollView.addGestureRecognizer(pan)
    scrollView.panGestureRecognizer.require(toFail: pan)
    let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggleZoom(_:)))
    doubleTap.numberOfTapsRequired = 2
    scrollView.addGestureRecognizer(doubleTap)
  }

  @discardableResult
  func load(_ document: LocalImageDocument) -> WKNavigation? {
    loadFileURL(document.page, allowingReadAccessTo: document.directory)
  }

  required init?(coder: NSCoder) { nil }

  @objc private func didPan(_ pan: UIPanGestureRecognizer) { handlePan?(pan) }

  @objc private func toggleZoom(_ tap: UITapGestureRecognizer) {
    let fit = scrollView.minimumZoomScale
    if scrollView.zoomScale > fit * 1.01 {
      scrollView.setZoomScale(fit, animated: true)
    } else {
      let scale = min(scrollView.maximumZoomScale, fit * 3)
      let point = tap.location(in: scrollView)
      let width = bounds.width / scale
      let height = bounds.height / scale
      scrollView.zoom(
        to: CGRect(x: point.x - width / 2, y: point.y - height / 2, width: width, height: height),
        animated: true)
    }
  }
}
