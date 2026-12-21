import ChatData
import WebKit

/// The terminal is the only Computer surface with a WebKit document. It has
/// no sign-in cookies, general API proxy or navigation to remote content.
@MainActor
final class ComputerTerminal: NSObject, WKNavigationDelegate, WKScriptMessageHandlerWithReply {
  private weak var stream: ComputerStream?
  private let resume: String
  let view: WKWebView
  private var started = false
  private var requestedStream = false
  private var closed = false
  private var opening: Task<Void, Never>?
  private var streamAuthorization: Task<Data, Error>?

  private static let document = """
    <!doctype html><html><head>
    <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'wasm-unsafe-eval'; worker-src blob:; connect-src wss: data:; style-src 'unsafe-inline'; img-src data:">
    <style>
      * { box-sizing:border-box }
      body { margin:0; background:transparent; color:white; overflow:hidden }
      #screen { width:100vw; height:100dvh; background:#101113; overflow:auto; padding:4px; }
    </style></head><body><div id="screen"></div></body></html>
    """

  init(stream: ComputerStream, resume: String) {
    self.stream = stream
    self.resume = resume
    let config = WKWebViewConfiguration()
    config.websiteDataStore = .nonPersistent()
    config.preferences.javaScriptCanOpenWindowsAutomatically = false
    view = WKWebView(frame: .zero, configuration: config)
    super.init()
    view.configuration.userContentController.addScriptMessageHandler(
      self, contentWorld: .defaultClient, name: "computer")
    view.isOpaque = false
    view.backgroundColor = .clear
    view.scrollView.backgroundColor = .clear
    view.navigationDelegate = self
    view.scrollView.isScrollEnabled = false
    view.scrollView.contentInsetAdjustmentBehavior = .never
    mount(view, document: Self.document)
  }

  func send(_ action: String, _ value: String) {
    guard !closed else { return }
    let command = ["action": action, "value": value]
    view.callAsyncJavaScript(
      "window.computerInput?.(command)", arguments: ["command": command],
      in: nil, in: .defaultClient, completionHandler: nil)
  }

  private func mount(_ view: WKWebView, document: String) {
    guard let url = Bundle.main.url(forResource: "ComputerClient", withExtension: "js"),
      let script = try? String(contentsOf: url, encoding: .utf8)
    else {
      Task { @MainActor [weak self] in self?.fail() }
      return
    }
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

  func webView(_ view: WKWebView, didFinish navigation: WKNavigation!) {
    guard !started, !closed else { return }
    started = true
    opening?.cancel()
    opening = Task { [weak self, weak view] in
      guard let self, let view, let stream else { return }
      do {
        let data = try await stream.authorize(in: view, request: .connect)
        guard let authorization = String(data: data, encoding: .utf8) else {
          throw APIClientError.incompatibleData
        }
        var config =
          [
            "authorization": authorization,
            "resume": resume,
            "version": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
              as? String ?? "ios"
          ] as [String: Any]
        guard let url = Bundle.main.url(forResource: "ComputerTunnel", withExtension: "wasm")
        else { throw APIClientError.invalidResponse }
        config["tunnel"] = try Data(contentsOf: url).base64EncodedString()
        _ = try await view.callAsyncJavaScript(
          "window.startComputer(config);",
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
      view === self.view,
      let body = message.body as? [String: Any]
    else { return (nil, "Unavailable") }
    if let id = body["sessionId"] as? String, let sessionID = UUID(uuidString: id),
      !requestedStream
    {
      requestedStream = true
      let task = Task { [weak self] in
        guard let stream = self?.stream else { throw CancellationError() }
        return try await stream.authorize(in: view, request: .stream(sessionID: sessionID))
      }
      streamAuthorization?.cancel()
      streamAuthorization = task
      defer { streamAuthorization = nil }
      do {
        let data = try await task.value
        guard stream?.isActive(view) == true else { return (nil, "Closed") }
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
    stream?.update(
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
    if !closed { stream?.fail(error) }
  }

  func close() {
    closed = true
    opening?.cancel()
    streamAuthorization?.cancel()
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
