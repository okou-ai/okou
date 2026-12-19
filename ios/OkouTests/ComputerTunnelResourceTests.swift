import WebKit
import XCTest

@MainActor
final class ComputerTunnelResourceTests: XCTestCase, WKNavigationDelegate {
  private let loaded = XCTestExpectation(description: "Local viewer document loaded")

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    loaded.fulfill()
  }

  func testBundledTunnelCompilesInTheIsolatedWebKitWorld() async throws {
    let url = try XCTUnwrap(Bundle.main.url(forResource: "ComputerTunnel", withExtension: "wasm"))
    let tunnel = try Data(contentsOf: url).base64EncodedString()
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    let view = WKWebView(frame: .zero, configuration: configuration)
    view.navigationDelegate = self
    defer { view.navigationDelegate = nil }
    // Match the viewer's local origin and start only after the document is ready.
    view.loadHTMLString(
      "<!doctype html><body></body>", baseURL: URL(string: "https://computer.invalid/"))
    await fulfillment(of: [loaded], timeout: 20)
    let compiled = expectation(description: "Bundled WebAssembly compiled")
    view.callAsyncJavaScript(
      """
      const response = await fetch("data:application/wasm;base64," + tunnel);
      const module = await WebAssembly.compile(await response.arrayBuffer());
      return WebAssembly.Module.exports(module).some(
        entry => entry.kind === "function" && entry.name === "connectIrohTunnel"
      );
      """,
      arguments: ["tunnel": tunnel], in: nil, contentWorld: .defaultClient
    ) { result in
      defer { compiled.fulfill() }
      switch result {
      case .success(let canConnect): XCTAssertEqual(canConnect as? Bool, true)
      case .failure(let error): XCTFail("WebKit could not compile the bundled tunnel: \(error)")
      }
    }
    await fulfillment(of: [compiled], timeout: 20)
  }
}
