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

/// Only bundled scripts run in this document. In particular no sign-in cookie,
/// account token, external web content or API proxy is available to the renderer.
struct ComputerSurface: UIViewRepresentable {
  @Environment(\.computerOrientation) private var orientation
  let resources: RemoteDeviceResources
  let session: ChatComputer.Session
  let input: ComputerInput
  let watching: Bool
  let resume: String
  let changed: (ComputerFrame) -> Void

  private static let document = """
    <!doctype html><html><head>
    <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'wasm-unsafe-eval'; worker-src blob:; connect-src wss: data:; style-src 'unsafe-inline'; img-src data:">
    <style>
      * { box-sizing:border-box }
      body { margin:0; background:#101113; color:white; overflow:hidden }
      #screen { width:100vw; height:100dvh; overflow:hidden; container-type:size; }
      #screen.desktop { display:grid; place-items:center; touch-action:none; }
      #screen.terminal { overflow:auto; padding:4px; }
    </style></head><body><div id="screen"></div></body></html>
    """

  func makeCoordinator() -> Coordinator { Coordinator(self) }

  func makeUIView(context: Context) -> WKWebView {
    let config = WKWebViewConfiguration()
    config.websiteDataStore = .nonPersistent()
    config.preferences.javaScriptCanOpenWindowsAutomatically = false
    let scripts = config.userContentController
    scripts.addScriptMessageHandler(
      context.coordinator, contentWorld: .defaultClient, name: "computer")
    let view = WKWebView(frame: .zero, configuration: config)
    input.view = view
    input.orientation = orientation
    view.isOpaque = false
    view.navigationDelegate = context.coordinator
    view.scrollView.isScrollEnabled = false
    view.scrollView.contentInsetAdjustmentBehavior = .never
    context.coordinator.mount(view, document: Self.document)
    return view
  }

  func updateUIView(_ view: WKWebView, context: Context) {}

  static func dismantleUIView(_ view: WKWebView, coordinator: Coordinator) {
    coordinator.close(view)
  }

  @MainActor
  final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandlerWithReply {
    private let surface: ComputerSurface
    private var started = false
    private var requestedStream = false
    private var closed = false
    private var opening: Task<Void, Never>?
    private var streamAuthorization: Task<Data, Error>?

    init(_ surface: ComputerSurface) { self.surface = surface }

    func mount(_ view: WKWebView, document: String) {
      guard let url = Bundle.main.url(forResource: "ComputerClient", withExtension: "js"),
        let source = try? String(contentsOf: url, encoding: .utf8)
      else {
        Task { @MainActor [weak self] in self?.fail() }
        return
      }
      view.configuration.userContentController.addUserScript(
        WKUserScript(
          source: source, injectionTime: .atDocumentEnd, forMainFrameOnly: true,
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
      !closed && view === surface.input.view
        && view.window?.windowScene?.activationState == .foregroundActive
    }

    // SwiftUI can mount a new document as the scene leaves the foreground.
    // Only the active viewer may request or receive a ticket or pairing key.
    private func authorize(
      in view: WKWebView, request: RemoteDeviceResources.Authorization
    ) async throws -> Data {
      try Task.checkCancellation()
      guard isActive(view) else { throw CancellationError() }
      let data = try await surface.resources.authorize(surface.session, request: request)
      try Task.checkCancellation()
      guard isActive(view) else { throw CancellationError() }
      return data
    }

    func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) {
      guard !started, !closed else { return }
      started = true
      opening?.cancel()
      opening = Task { [weak self, weak view] in
        guard let self, let view else { return }
        do {
          let session = surface.session
          let data = try await authorize(in: view, request: .connect)
          guard let authorization = String(data: data, encoding: .utf8) else {
            throw APIClientError.incompatibleData
          }
          var config =
            [
              "mode": session.mode.rawValue, "authorization": authorization,
              "resume": surface.resume,
              "version": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
                as? String ?? "ios"
            ] as [String: Any]
          config["watching"] = surface.watching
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
        view === surface.input.view,
        let body = message.body as? [String: Any]
      else { return (nil, "Unavailable") }
      if let id = body["sessionId"] as? String, let sessionID = UUID(uuidString: id),
        let streamGrants = body["streamGrants"] as? Bool, !requestedStream
      {
        requestedStream = true
        let task = Task { [weak self] in
          guard let self else { throw CancellationError() }
          return try await self.authorize(
            in: view, request: .stream(sessionID: sessionID, streamGrants: streamGrants))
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
      guard let phase = body["phase"] as? String else { return (nil, "Invalid message") }
      surface.changed(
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
      surface.changed(ComputerFrame(phase: phase))
    }

    func close(_ view: WKWebView) {
      closed = true
      opening?.cancel()
      streamAuthorization?.cancel()
      if surface.input.view === view {
        surface.input.orientation?.release(view)
        surface.input.orientation = nil
        surface.input.view = nil
      }
      view.navigationDelegate = nil
      let scripts = view.configuration.userContentController
      scripts.removeScriptMessageHandler(forName: "computer", contentWorld: .defaultClient)
      scripts.removeAllUserScripts()
      view.callAsyncJavaScript(
        "window.stopComputer?.()", arguments: [:], in: nil, in: .defaultClient,
        completionHandler: nil)
      view.stopLoading()
    }
  }
}
