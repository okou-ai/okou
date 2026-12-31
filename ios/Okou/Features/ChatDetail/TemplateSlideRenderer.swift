import UIKit
import WebKit

/// The slides of a web deck as pictures. The catalogue pictures most decks by their cover alone,
/// so the deck draws the rest itself: it loads once off screen at a slide's size, is turned to
/// each slide in the chosen colour theme, and is photographed there. A deck is a megabyte or
/// more, so slides are drawn as they arrive and once again when all of it is in.
@MainActor
final class TemplateSlideRenderer: NSObject, WKNavigationDelegate {
  struct Picture {
    let image: UIImage
    /// Whether the deck was all in; it may still fit a slide's text to its room after that.
    let isFinal: Bool
  }

  private enum Turn: String {
    case waiting, early, final, end, noSlides, unknownTheme
  }

  private static let slide = CGSize(width: 1_280, height: 720)
  private static let poll: Duration = .milliseconds(80)
  /// Without a byte for this long the deck counts as failed.
  private static let stalled: TimeInterval = 20
  private static let timeout: Duration = .seconds(90)

  /// Compressed, so a template opened again shows its slides at once.
  private static let drawn: NSCache<NSString, NSData> = {
    let cache = NSCache<NSString, NSData>()
    cache.totalCostLimit = 24 * 1024 * 1024
    return cache
  }()

  private let url: URL
  /// The colours the deck comes in, which need nothing done to it.
  private let ownTheme: String?
  private var webView: WKWebView?
  private var failure: Error?
  private var isRecolored = false

  init(url: URL, ownTheme: String?) {
    self.url = url
    self.ownTheme = ownTheme
  }

  /// The slide as it looks in a theme, or nil past the last one.
  func picture(of index: Int, theme: String?) async throws -> Picture? {
    let key = "\(url.absoluteString) \(theme ?? "") \(index)" as NSString
    if let data = Self.drawn.object(forKey: key), let image = await Self.decode(data as Data) {
      return Picture(image: image, isFinal: true)
    }
    let view = try webView ?? load()
    if theme != ownTheme { isRecolored = true }
    let arguments: [String: Any] = ["index": index, "theme": isRecolored ? theme ?? "" : ""]
    let start = ContinuousClock.now
    while true {
      // A page that is just being replaced has no script to answer; it is asked again.
      let answer = try? await view.callAsyncJavaScript(
        Self.turn, arguments: arguments, contentWorld: .defaultClient)
      try Task.checkCancellation()
      if let failure { throw failure }
      switch (answer as? String).flatMap(Turn.init) ?? .waiting {
      case .waiting:
        guard ContinuousClock.now - start < Self.timeout else { throw URLError(.timedOut) }
        try await Task.sleep(for: Self.poll)
      case .end: return nil
      // An error page has no slides at all.
      case .noSlides, .unknownTheme: throw URLError(.cannotParseResponse)
      case .early: return Picture(image: try await photograph(view), isFinal: false)
      case .final:
        let image = try await photograph(view)
        if let data = await Self.encode(image) {
          Self.drawn.setObject(data as NSData, forKey: key, cost: data.count)
        }
        return Picture(image: image, isFinal: true)
      }
    }
  }

  /// The deck is let go once its preview closes, or when it has nothing left to draw.
  func stop() {
    webView?.stopLoading()
    webView?.navigationDelegate = nil
    webView?.removeFromSuperview()
    webView = nil
    failure = nil
    isRecolored = false
  }

  private func photograph(_ view: WKWebView) async throws -> UIImage {
    let widest = OkouControl.templatePageWidth
    let configuration = WKSnapshotConfiguration()
    configuration.rect = CGRect(origin: .zero, size: Self.slide)
    configuration.snapshotWidth = NSNumber(
      value: Double(min(view.window?.bounds.width ?? widest, widest)))
    let image = try await view.takeSnapshot(configuration: configuration)
    try Task.checkCancellation()
    // A height that is not whole pixels leaves half a row of nothing under the slide.
    guard let pixels = image.cgImage,
      let whole = pixels.cropping(
        to: CGRect(x: 0, y: 0, width: pixels.width, height: pixels.width * 9 / 16))
    else { return image }
    return UIImage(cgImage: whole, scale: image.scale, orientation: .up)
  }

  /// A web view only paints inside a window, so it sits beyond the window's left edge, never
  /// taking touches or accessibility focus. It keeps nothing and is handed nothing.
  private func load() throws -> WKWebView {
    guard
      let window = UIApplication.shared.connectedScenes
        .compactMap({ $0 as? UIWindowScene }).flatMap(\.windows).first(where: \.isKeyWindow)
    else { throw URLError(.cancelled) }
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    configuration.mediaTypesRequiringUserActionForPlayback = .all
    let view = WKWebView(
      frame: CGRect(origin: CGPoint(x: -Self.slide.width * 2, y: 0), size: Self.slide),
      configuration: configuration)
    // The status bar is not over a slide, wherever the view sits.
    view.scrollView.contentInsetAdjustmentBehavior = .never
    view.navigationDelegate = self
    view.isUserInteractionEnabled = false
    view.accessibilityElementsHidden = true
    window.addSubview(view)
    var request = URLRequest(url: url, timeoutInterval: Self.stalled)
    request.httpShouldHandleCookies = false
    view.load(request)
    webView = view
    return view
  }

  nonisolated func webView(
    _ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error
  ) {
    MainActor.assumeIsolated { failure = error }
  }

  nonisolated func webView(
    _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
    withError error: Error
  ) {
    MainActor.assumeIsolated { failure = error }
  }

  nonisolated func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    MainActor.assumeIsolated { failure = URLError(.networkConnectionLost) }
  }

  nonisolated private static func encode(_ image: UIImage) async -> Data? {
    image.jpegData(compressionQuality: 0.85)
  }

  nonisolated private static func decode(_ data: Data) async -> UIImage? {
    await UIImage(data: data)?.byPreparingForDisplay()
  }

  /// Turns the deck to one slide and says how far it is. A deck either scrolls through its
  /// slides or, when it shows one at a time, turns them with the arrow keys. Its own colour menu
  /// holds the catalogue's themes by name. Entrances are skipped: a picture shows a slide as it
  /// ends up, once its fonts and images are in.
  private static let turn = """
    if (location.protocol === 'about:') return 'waiting';
    const wait = time => new Promise(done => setTimeout(done, time));
    const painted = () => Promise.race([
      wait(250),
      new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))
    ]);
    const loading = document.readyState === 'loading';
    // A deck reads well before its last web font arrives, so that is not waited for long.
    if (!loading) window.okouParsed ??= performance.now();
    const isIn = document.readyState === 'complete'
      || !loading && performance.now() - window.okouParsed > 4000;
    const slides = [...document.querySelectorAll('.slide')];
    const slide = slides[index];
    if (!slide) return !isIn ? 'waiting' : slides.length ? 'end' : 'noSlides';
    // Decks that show one slide at a time keep the others hidden.
    const scrolls = !slides.some(item => item.hidden);
    if (!isIn) {
      const isStyled = [...document.querySelectorAll('link[rel=stylesheet]')].every(
        item => item.sheet);
      if (theme || !scrolls || !isStyled || loading && !slides[index + 1]) return 'waiting';
    }
    if (!document.getElementById('okou-still')) {
      const still = document.createElement('style');
      still.id = 'okou-still';
      still.textContent = `#sw { display: none !important }
        *, *::before, *::after {
          animation-delay: 0s !important; animation-duration: .001s !important;
          animation-iteration-count: 1 !important; transition: none !important;
          scroll-behavior: auto !important
        }`;
      document.head.append(still);
    }
    const colors = document.getElementById('swPal');
    if (theme) {
      const name = text => text.toLowerCase().replace(/[^a-z0-9]+/g, '-');
      const color = [...colors?.options ?? []].find(option => name(option.textContent) === theme);
      if (!color) return 'unknownTheme';
      if (colors.value !== color.value) {
        colors.value = color.value;
        colors.dispatchEvent(new Event('change'));
      }
    }
    if (scrolls) {
      slide.scrollIntoView({ block: 'start', behavior: 'instant' });
    } else {
      const press = key => document.body.dispatchEvent(
        new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }));
      press('Home');
      for (let step = 0; step < index; step += 1) press('ArrowDown');
    }
    // WebKit breaks lines that fit when they ask for pretty wrapping, so text ran into text.
    for (const item of [slide, ...slide.querySelectorAll('*')]) {
      if (getComputedStyle(item).textWrapStyle === 'pretty') item.style.textWrapStyle = 'auto';
    }
    const pictures = [...slide.querySelectorAll('img')].map(item => item.decode().catch(() => {}));
    // All slides share one allowance, so a font that never comes costs the deck its wait once.
    window.okouPatience ??= 8000;
    const asked = performance.now();
    await Promise.race([
      wait(window.okouPatience), Promise.all([document.fonts.ready, ...pictures])
    ]);
    window.okouPatience = Math.max(window.okouPatience - (performance.now() - asked), 100);
    await painted();
    for (const item of document.getAnimations()) {
      try { item.finish() } catch { item.pause() }
    }
    await painted();
    return isIn ? 'final' : 'early';
    """
}
