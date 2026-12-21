import AVFoundation
import ChatData
import SwiftUI
import WebKit

extension EnvironmentValues {
  @Entry var computerOrientation: ComputerOrientation?
}

/// SwiftUI can install a forwarding scene delegate. Share the actual app
/// delegate's orientation policy with the presented viewer through SwiftUI.
@MainActor
final class ComputerOrientation {
  private weak var landscapeView: UIView?
  private weak var activeWindow: UIWindow?

  func supportedOrientations(for window: UIWindow?) -> UIInterfaceOrientationMask {
    guard landscapeView != nil, let activeWindow,
      window == nil || window === activeWindow
    else { return .portrait }
    return .landscape
  }

  func rotate(_ view: UIView, landscape: Bool, failed: @escaping @MainActor () -> Void) {
    let window = view.window ?? (landscapeView === view ? activeWindow : nil)
    guard let window, let scene = window.windowScene else {
      failed()
      return
    }
    landscapeView = landscape ? view : nil
    activeWindow = landscape ? window : nil
    var controller = window.rootViewController
    while let current = controller {
      current.setNeedsUpdateOfSupportedInterfaceOrientations()
      controller = current.presentedViewController
    }
    let mask: UIInterfaceOrientationMask = landscape ? .landscape : .portrait
    let geometry = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: mask)
    scene.requestGeometryUpdate(geometry) { [weak self, weak window] _ in
      self?.landscapeView = nil
      self?.activeWindow = nil
      window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
      failed()
    }
  }

  func release(_ view: UIView) {
    if landscapeView === view { rotate(view, landscape: false) {} }
  }
}

/// An imperative input adapter for one mounted WebKit viewport. Commands are
/// argument values, never interpolated into JavaScript source.
@MainActor
final class ComputerInput {
  weak var view: WKWebView?
  weak var orientation: ComputerOrientation?

  func rotate(landscape: Bool, failed: @escaping @MainActor () -> Void) {
    guard let view, let orientation else {
      failed()
      return
    }
    orientation.rotate(view, landscape: landscape, failed: failed)
  }

  func send(_ action: String, _ value: String = "", delta: CGSize = .zero) {
    let command: [String: Any] = [
      "action": action, "value": value, "x": delta.width, "y": delta.height
    ]
    view?.callAsyncJavaScript(
      "window.computerInput?.(command)", arguments: ["command": command],
      in: nil, in: .defaultClient, completionHandler: nil)
  }
}

struct ComputerFrame: Equatable {
  var phase = "connecting"
  var ids: [String] = []
  var titles: [String: String] = [:]
  var current = ""
  var control = false

  var canType: Bool { phase == "controlling" || (phase == "ready" && control && !current.isEmpty) }

  var failure: String? {
    switch phase {
    case "connecting", "watching", "controlling", "ready": nil
    case "offline": computerText("This computer is offline.")
    case "denied": computerText("Access was denied. Verify your account and try again.")
    case "unsupported": computerText("Update Okou on this computer to connect.")
    case "nativeUnavailable":
      computerText(
        "Couldn’t display the desktop. Check screen recording permissions on the computer.")
    case "expired": computerText("The session expired.")
    case "unavailable": computerText("This terminal is unavailable.")
    case "disconnected": computerText("The connection closed.")
    default: computerText("Couldn’t connect to this computer.")
    }
  }

  func title(_ id: String) -> String {
    if let name = titles[id], !name.isEmpty { return name }
    guard let index = ids.firstIndex(of: id) else { return computerText("Terminal") }
    return computerText("Terminal") + " \(index + 1)"
  }
}

/// SwiftUI owns the mounting container. The desktop owns the real renderer
/// across removal of the Settings cover and restoration from system PiP.
struct ComputerSurface: UIViewRepresentable {
  @Environment(\.computerOrientation) private var orientation
  let stream: ComputerStream

  func makeCoordinator() -> ComputerStream { stream }

  func makeUIView(context: Context) -> UIView {
    stream.attach(orientation: orientation)
  }

  func updateUIView(_ view: UIView, context: Context) {}

  static func dismantleUIView(_ view: UIView, coordinator: ComputerStream) {
    coordinator.detach(view)
  }
}

@MainActor
final class ComputerViewport: UIView {
  let layerForVideo = AVSampleBufferDisplayLayer()
  var zoom: CGPoint? { didSet { setNeedsLayout() } }
  private var dimensions = CGSize.zero
  private var latest: ComputerVideoDecoder.Picture?

  init(webView: WKWebView, desktop: Bool) {
    super.init(frame: .zero)
    clipsToBounds = true
    if desktop {
      layerForVideo.videoGravity = .resizeAspect
      layer.addSublayer(layerForVideo)
    }
    addSubview(webView)
    webView.frame = bounds
    webView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
  }

  required init?(coder: NSCoder) { nil }

  override func layoutSubviews() {
    super.layoutSubviews()
    guard dimensions.width > 0, dimensions.height > 0 else { return }
    var rect = AVMakeRect(aspectRatio: dimensions, insideRect: bounds)
    if let zoom {
      rect.origin.x -= zoom.x * rect.width
      rect.origin.y -= zoom.y * rect.height
      rect.size.width *= 2
      rect.size.height *= 2
    }
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    layerForVideo.frame = rect
    CATransaction.commit()
  }

  func display(_ picture: ComputerVideoDecoder.Picture, paused: Bool) throws {
    latest = picture
    if dimensions == .zero {
      dimensions = CGSize(
        width: CVPixelBufferGetWidth(picture.image), height: CVPixelBufferGetHeight(picture.image))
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
    if renderer.isReadyForMoreMediaData { renderer.enqueue(try latest.sample()) }
  }

  func clear() {
    latest = nil
    layerForVideo.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
  }
}

/// Only bundled scripts run in this document. No sign-in cookie, account token,
/// external web content or general API proxy is available to the renderer.
@MainActor @Observable
final class ComputerStream: NSObject, WKNavigationDelegate, WKScriptMessageHandlerWithReply,
  Identifiable
{
  let id = UUID()
  let selection: ComputerSelection
  let input = ComputerInput()
  let pip = ComputerPictureInPicture()
  private(set) weak var resources: RemoteDeviceResources?
  private(set) var frame = ComputerFrame()
  private(set) var viewport: ComputerViewport?
  private let decoder = ComputerVideoDecoder()
  private let resume: String
  private let watching: Bool
  private var hasVideo = false
  private var started = false
  private var requestedStream = false
  private var closed = false
  private var opening: Task<Void, Never>?
  private var streamAuthorization: Task<Data, Error>?

  var mode: ChatComputer.Mode { selection.mode }
  var session: ChatComputer.Session? { selection.computer.session(mode) }

  init(
    resources: RemoteDeviceResources, selection: ComputerSelection,
    watching: Bool = false, resume: String = ""
  ) {
    self.resources = resources
    self.selection = selection
    self.watching = watching
    self.resume = resume
  }

  func attach(orientation: ComputerOrientation?) -> UIView {
    let container = UIView()
    guard !closed, let resources else { return container }
    resources.viewer.mount(self)
    let viewport = viewport ?? createViewport(orientation: orientation)
    self.viewport = viewport
    viewport.frame = container.bounds
    viewport.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    container.addSubview(viewport)
    return container
  }

  func detach(_ container: UIView) {
    guard viewport?.superview === container else { return }
    if let view = input.view { input.orientation?.release(view) }
    viewport?.removeFromSuperview()
    if !pip.retainsViewer { close() }
  }

  func suspend() {
    if !pip.retainsViewer { update(ComputerFrame(phase: "disconnected")) }
  }

  func update(_ value: ComputerFrame) {
    guard !closed else { return }
    frame = value
    if value.failure != nil { disconnect() }
  }

  private static let document = """
    <!doctype html><html><head>
    <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'wasm-unsafe-eval'; worker-src blob:; connect-src wss: data:; style-src 'unsafe-inline'; img-src data:">
    <style>
      * { box-sizing:border-box }
      body { margin:0; background:transparent; color:white; overflow:hidden }
      #screen { width:100vw; height:100dvh; overflow:hidden; container-type:size; }
      #screen.desktop { display:grid; place-items:center; touch-action:none; }
      #screen.terminal { background:#101113; overflow:auto; padding:4px; }
    </style></head><body><div id="screen"></div></body></html>
    """

  private func createViewport(orientation: ComputerOrientation?) -> ComputerViewport {
    let config = WKWebViewConfiguration()
    config.websiteDataStore = .nonPersistent()
    // The document still owns the authorized QUIC transport when its layer
    // moves into PiP. All other background paths explicitly close it.
    if mode == .desktop { config.preferences.inactiveSchedulingPolicy = .none }
    config.preferences.javaScriptCanOpenWindowsAutomatically = false
    let scripts = config.userContentController
    scripts.addScriptMessageHandler(
      self, contentWorld: .defaultClient, name: "computer")
    let view = WKWebView(frame: .zero, configuration: config)
    input.view = view
    input.orientation = orientation
    view.isOpaque = false
    view.backgroundColor = .clear
    view.scrollView.backgroundColor = .clear
    view.navigationDelegate = self
    view.scrollView.isScrollEnabled = false
    view.scrollView.contentInsetAdjustmentBehavior = .never
    mount(view, document: Self.document)
    return ComputerViewport(webView: view, desktop: mode == .desktop)
  }

  private func mount(_ view: WKWebView, document: String) {
    guard let url = Bundle.main.url(forResource: "ComputerClient", withExtension: "js"),
      let source = try? String(contentsOf: url, encoding: .utf8)
    else {
      Task { @MainActor [weak self] in self?.fail() }
      return
    }
    #if DEBUG || STAGING
      let script = ComputerPicturePreview.enabled ? ComputerPicturePreview.source : source
    #else
      let script = source
    #endif
    view.configuration.userContentController.addUserScript(
      WKUserScript(
        source: script, injectionTime: .atDocumentEnd, forMainFrameOnly: true,
        in: .defaultClient))
    // A secure, non-routable origin enables WebCrypto without loading a URL.
    view.loadHTMLString(document, baseURL: URL(string: "https://computer.invalid/"))
  }

  func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async
    -> WKNavigationActionPolicy
  {
    guard !started, !closed, action.targetFrame?.isMainFrame == true,
      let url = action.request.url,
      url.absoluteString == "about:blank"
        || url.absoluteString == "https://computer.invalid/"
    else { return .cancel }
    return .allow
  }

  private func isActive(_ view: WKWebView) -> Bool {
    !closed && view === input.view
      && view.window?.windowScene?.activationState == .foregroundActive
  }

  // SwiftUI can mount a new document as the scene leaves the foreground.
  // Only the active viewer may request or receive a ticket.
  private func authorize(
    in view: WKWebView, request: RemoteDeviceResources.Authorization
  ) async throws -> Data {
    try Task.checkCancellation()
    guard isActive(view), let resources, let session else { throw CancellationError() }
    let data = try await resources.authorize(session, request: request)
    try Task.checkCancellation()
    guard isActive(view) else { throw CancellationError() }
    return data
  }

  func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) {
    guard !started, !closed else { return }
    started = true
    opening?.cancel()
    opening = Task { [weak self, weak view] in
      guard let self, let view, let session else { return }
      do {
        let data = try await authorize(in: view, request: .connect)
        guard let authorization = String(data: data, encoding: .utf8) else {
          throw APIClientError.incompatibleData
        }
        var config =
          [
            "mode": session.mode.rawValue, "authorization": authorization,
            "resume": resume,
            "version": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
              as? String ?? "ios"
          ] as [String: Any]
        config["watching"] = watching
        guard let url = Bundle.main.url(forResource: "ComputerTunnel", withExtension: "wasm")
        else { throw APIClientError.invalidResponse }
        config["tunnel"] = try Data(contentsOf: url).base64EncodedString()
        _ = try await view.callAsyncJavaScript(
          "document.getElementById('screen').className = config.mode; window.startComputer(config);",
          arguments: ["config": config], in: nil, contentWorld: .defaultClient)
      } catch {
        guard !Task.isCancelled else { return }
        fail(error)
      }
    }
  }

  func userContentController(
    _ userContentController: WKUserContentController, didReceive message: WKScriptMessage
  ) async -> (Any?, String?) {
    guard !closed, started, message.frameInfo.isMainFrame, let view = message.webView,
      view === input.view,
      let body = message.body as? [String: Any]
    else { return (nil, "Unavailable") }
    if let id = body["sessionId"] as? String, let sessionID = UUID(uuidString: id),
      !requestedStream
    {
      requestedStream = true
      let task = Task { [weak self] in
        guard let self else { throw CancellationError() }
        return try await self.authorize(in: view, request: .stream(sessionID: sessionID))
      }
      streamAuthorization?.cancel()
      streamAuthorization = task
      defer { streamAuthorization = nil }
      do {
        let data = try await task.value
        guard isActive(view) else { return (nil, "Closed") }
        guard let value = String(data: data, encoding: .utf8) else {
          throw APIClientError.incompatibleData
        }
        return (value, nil)
      } catch {
        fail(error)
        return (nil, "Stream authorization failed")
      }
    }
    if let video = body["video"] as? String, let codec = body["codec"] as? Int,
      let key = body["key"] as? Bool, mode == .desktop, requestedStream
    {
      do {
        let picture = try await decoder.decode(video, codec: codec, key: key)
        guard !closed, !Task.isCancelled, view === input.view, let viewport else {
          return (nil, "Closed")
        }
        try viewport.display(picture, paused: pip.paused)
        if !hasVideo {
          hasVideo = true
          pip.prepare(viewport.layerForVideo, stream: self)
        }
        return ("", nil)
      } catch {
        if !closed { update(ComputerFrame(phase: "nativeUnavailable")) }
        return (nil, "Video unavailable")
      }
    }
    if body["magnification"] != nil, mode == .desktop {
      let origin = body["magnification"] as? [String: Double]
      viewport?.zoom = origin.map { CGPoint(x: $0["x"] ?? 0.5, y: $0["y"] ?? 0.5) }
      return ("", nil)
    }
    guard let phase = body["phase"] as? String else { return (nil, "Invalid message") }
    update(
      ComputerFrame(
        phase: phase, ids: body["ids"] as? [String] ?? [],
        titles: body["titles"] as? [String: String] ?? [:],
        current: body["current"] as? String ?? "", control: body["control"] as? Bool == true))
    return ("", nil)
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { fail() }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    fail(error)
  }

  func webView(
    _ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
    withError error: Error
  ) {
    fail(error)
  }

  private func fail(_ error: Error? = nil) {
    guard !closed else { return }
    let api = error as? APIClientError
    let phase: String
    switch api?.serverCode {
    case "HOST_OFFLINE": phase = "offline"
    case "HOST_UNSUPPORTED": phase = "unsupported"
    default: phase = api?.statusCode == 403 ? "denied" : "connectionFailed"
    }
    update(ComputerFrame(phase: phase))
  }

  func close() {
    pip.close()
    disconnect()
    viewport = nil
    if frame.failure == nil { frame = ComputerFrame(phase: "disconnected") }
    if resources?.viewer.current === self { resources?.viewer.current = nil }
  }

  private func disconnect() {
    guard !closed else { return }
    closed = true
    viewport?.clear()
    guard let view = input.view else { return }
    opening?.cancel()
    streamAuthorization?.cancel()
    input.orientation?.release(view)
    input.orientation = nil
    input.view = nil
    view.navigationDelegate = nil
    let scripts = view.configuration.userContentController
    scripts.removeScriptMessageHandler(forName: "computer", contentWorld: .defaultClient)
    scripts.removeAllUserScripts()
    view.callAsyncJavaScript(
      "window.stopComputer?.()", arguments: [:], in: nil, in: .defaultClient,
      completionHandler: nil)
    view.stopLoading()
    view.removeFromSuperview()
  }
}
