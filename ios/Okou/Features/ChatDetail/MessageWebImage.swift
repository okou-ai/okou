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

/// WebKit paints the original inside the same zoom target as the thumbnail.
/// Only the outer scroll view handles gestures, paging and accessibility.
final class MessageWebImage: WKWebView, WKNavigationDelegate {
  let document: LocalImageDocument
  private(set) var imageSize: CGSize?
  var didFinish: ((Bool) -> Void)?

  init(document: LocalImageDocument) {
    self.document = document
    let configuration = WKWebViewConfiguration()
    configuration.defaultWebpagePreferences.allowsContentJavaScript = false
    configuration.websiteDataStore = .nonPersistent()
    super.init(frame: .zero, configuration: configuration)
    isOpaque = false
    backgroundColor = .clear
    isUserInteractionEnabled = false
    accessibilityElementsHidden = true
    scrollView.backgroundColor = .clear
    scrollView.contentInsetAdjustmentBehavior = .never
    scrollView.isScrollEnabled = false
    navigationDelegate = self
  }

  required init?(coder: NSCoder) { nil }

  func loadImage() {
    loadFileURL(document.page, allowingReadAccessTo: document.directory)
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    // Navigation can finish before WebKit has decoded and painted the original.
    let painted = """
      const image = document.images[0];
      await image.decode();
      await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
      return [image.naturalWidth, image.naturalHeight];
      """
    callAsyncJavaScript(
      painted, arguments: [:], in: nil, in: .defaultClient,
      completionHandler: { [weak self] result in
        guard let self else { return }
        switch result {
        case .success(let value):
          if let dimensions = value as? [NSNumber], dimensions.count == 2,
            dimensions[0].doubleValue > 0, dimensions[1].doubleValue > 0
          {
            imageSize = CGSize(width: dimensions[0].doubleValue, height: dimensions[1].doubleValue)
          }
          didFinish?(true)
        case .failure:
          didFinish?(false)
        }
      })
  }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    didFinish?(false)
  }

  func webView(
    _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
    withError error: Error
  ) {
    didFinish?(false)
  }

  /// Keep the page sharp at the settled zoom without resizing WebKit on every pinch frame.
  func render(in target: UIView, zoom: CGFloat) {
    let size = target.bounds.size
    bounds.size = CGSize(width: size.width * zoom, height: size.height * zoom)
    center = CGPoint(x: size.width / 2, y: size.height / 2)
    transform = CGAffineTransform(scaleX: 1 / zoom, y: 1 / zoom)
  }
}
