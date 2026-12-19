import WebKit
import XCTest

@MainActor
final class ComputerTunnelResourceTests: XCTestCase {
  func testBundledTunnelCompilesInTheIsolatedWebKitWorld() async throws {
    let url = try XCTUnwrap(Bundle.main.url(forResource: "ComputerTunnel", withExtension: "wasm"))
    let tunnel = try Data(contentsOf: url).base64EncodedString()
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = .nonPersistent()
    let view = WKWebView(frame: .zero, configuration: configuration)
    let canConnect = try await view.callAsyncJavaScript(
      """
      const response = await fetch("data:application/wasm;base64," + tunnel);
      const module = await WebAssembly.compile(await response.arrayBuffer());
      return WebAssembly.Module.exports(module).some(
        entry => entry.kind === "function" && entry.name === "connectIrohTunnel"
      );
      """,
      arguments: ["tunnel": tunnel], in: nil, contentWorld: .defaultClient)
    XCTAssertEqual(canConnect as? Bool, true)
  }
}
