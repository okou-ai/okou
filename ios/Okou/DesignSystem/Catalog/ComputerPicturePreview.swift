#if DEBUG || STAGING
  import CCStateSwiftUI
  import ChatData
  import SwiftUI

  /// Exercise the production viewer, WebKit scheduling and system PiP on a
  /// device without signing in, enrolling a computer or sending real input.
  struct ComputerPicturePreview: View {
    static let enabled = ProcessInfo.processInfo.arguments.contains("--computer-pip")
    @State private var preview = Result { try PreviewWorkspace() }
    @State private var settings = false
    @State private var draft = ""

    var body: some View {
      switch preview {
      case .success(let preview):
        let resources = preview.workspace.settingsResources
        StoreProvider(preview.workspace.graph) {
          VStack(spacing: OkouSpace.xl) {
            Text(verbatim: "Local preview · No remote connection")
            Button("Settings") { settings = true }
            TextField("Message", text: $draft).textFieldStyle(.roundedBorder)
          }
          .padding(OkouSpace.xl)
          .sheet(isPresented: $settings) {
            NavigationStack {
              ComputerDestination(resources: resources.remoteDevices, webURL: preview.origin)
            }
          }
          .onChange(of: resources.remoteDevices.viewer.floating?.id) { _, id in
            if id != nil { settings = false }
          }
          .modifier(ComputerViewerPrivacy(resources: resources.remoteDevices))
          .task { _ = try? await resources.featureSnapshot.refresh() }
        }
      case .failure(let error):
        Text(verbatim: error.localizedDescription)
      }
    }

    /// Instead of dialing iroh, publish four numbered AVC access units through
    /// the same isolated script bridge. A static image cannot prove liveness.
    static let source = """
      const bridge = window.webkit.messageHandlers.computer;
      const frames = [
        "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhMxwABBqjgACBzJ" +
        "ycnGYAgAAQNwABAbADgWNzc2No8EAAQCEkhACcxsHAIBWODggjEnJ1111zOGKYnrrrrrrp666666" +
        "4rAEAACBsAAIDQAeC5sbG5vHggXdwiREDgEArHBwQRjrrw==",
        "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAgjxwABBXjgACC9J" +
        "ycZgOAAIPgAAgwgACBKAOSwgAB0BEIAAeAdYOAgIZBwEBDODgQFMg4EBTIvACwABAtAAEGEAaHCw" +
        "tDxMTE3QQAIjGhAAR3uwcBARjg4EBWJOTrrrhZQHAAEC0AAQEABoclv/BwADAAAgHmQcAAwAAIB5" +
        "nBwADAAAgHmQcAAwAAIB5kQAERCAAR1gcBELlhwEQuXgcCOVLDgRypZnFcqWlrrisBwABB9AAEGA" +
        "AAQJQBxMEAAOgJEAAPAPg4EBWIOBAViDgICMQcBARgLOA4AAgWAACAgAMAAES2WBwADIAAgHGRwA" +
        "DIAAgHGccAAyAAIBxkcAAyAAIBxn/xAAgACBShAAEAAQMEHAiFSw4EQqX4cBHLlhwEcuX4TwHAAE" +
        "C0AAQEQBodlgcAAwAAIB5kHAAMAACAeZwcAAwAAIB5kHAAMAACAeZ/8IASnOEATGMnrrrilAEAAC" +
        "BaAAICAAwOlpYWFseCABEawIACO58HAgKxwcBARjFKA4AAg+gACDCAAIEgA5LCAAGwOhAADgCIHA" +
        "gKZBwICmcHAQEMg4CAhnT114",
        "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhMxwAxwABBNiO8n" +
        "GYDgACEgAAIOoAAgcgAhLCWhAADYGWKsVeDggYyDggYyLwAsAAQNwABB1ADwWNjcGCsrK+gDhAAi" +
        "Mbivg4IGYvLhObvXXCygOAAIG4AAgNAB4LS3/g4ABoAAQGTIOAAaAAEBkzg4ABoAAQGTIOAAaAAE" +
        "BkyVCAAiLNptwOCITLDgiEy04YUxddddcLqA4AAgbAACA0AHAtLA4ABsAAQGDI4ABsAAQGDOOAAb" +
        "AAEBgyOAAbAAEBgz/50IAERH1+4cIhEsOEQiX6euuuuuKwHAAEJEAAQdQABA4ABCWEWhAADQGQti" +
        "3g4QOZBwgczisAQAAIGwAAgNAB4Lmxsbm8eUV8HBAzHXXg==",
        "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhPxwABA0jgACAFJ" +
        "xmAIAAEDgAAQHQASDBwcnJxHggEhChKT4OIAmOJCwIxQABFFiAACAOAMhAAEZDMAQAAIHIAAgOgA" +
        "gGDk5ODiPBASFKFTeDkAbHEAsScnXXM8ssLOA4AAgcgACA4ACQYlv/BwADQAAgNmQcAA0AAIDZnB" +
        "wADQAAgNmQcAA0AAIDZkQCVCWsDkMSWHIYkvBiUsolLM889ddddrC6gOAAIHAAAgOAAgGJYHAANg" +
        "ACA0ZHAANgACA0ZxwADYAAgNGRwADYAAgNGf/EASoRaDiGLLDiGLL8qnLKpy/T111111xWAIAAED" +
        "gAAQHAASDJwcHJzHgltgOg5AGxxALHXXgA=="
      ].map(data => Uint8Array.fromBase64(data));
      let timer;
      window.startComputer = async config => {
        await bridge.postMessage({sessionId: "12300000-0000-4000-8000-000000000001"});
        let control = !config.watching;
        const update = () => bridge.postMessage({phase: control ? "controlling" : "watching"});
        window.computerInput = ({action}) => {
          if (action === "watch" || action === "control") {
            control = action === "watch" ? false : !control;
            return update();
          }
        };
        let count = 0;
        await update();
        async function tick() {
          const video = frames[count++ % frames.length].toBase64();
          await bridge.postMessage({video, key: true, codec: 1});
          timer = setTimeout(tick, 700);
        }
        tick();
      };
      window.stopComputer = () => clearTimeout(timer);
      window.addEventListener("pagehide", window.stopComputer, {once: true});
      """
  }

  @MainActor private final class PreviewWorkspace {
    let workspace: WorkspaceStore
    let origin: URL

    init() throws {
      guard let origin = URL(string: "https://\(UUID().uuidString).computer-preview.invalid") else {
        throw APIClientError.invalidURL
      }
      self.origin = origin
      let config = URLSessionConfiguration.ephemeral
      config.protocolClasses = [PicturePreviewTransport.self]
      let client = APIClient(
        baseURL: origin, clientVersion: "1.0.0", session: URLSession(configuration: config)
      ) { "local-preview" }
      workspace = WorkspaceStore(client: client, webURL: origin)
    }
  }

  // URLProtocol requires restating inherited Sendability. No shared mutable state.
  private final class PicturePreviewTransport: URLProtocol, @unchecked Sendable {
    override static func canInit(with request: URLRequest) -> Bool { true }
    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
      guard let url = request.url, url.host()?.hasSuffix(".computer-preview.invalid") == true,
        let response = HTTPURLResponse(
          url: url, statusCode: 200, httpVersion: nil,
          headerFields: ["Content-Type": "application/json"])
      else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      let body: String
      let path = url.path
      let method = request.httpMethod
      if method == "GET", path == "/api/feature-switches/enabled" {
        body = #"{"enabled":["computers"]}"#
      } else if method == "GET", path == "/api/org" {
        body = #"{"computerLimit":1}"#
      } else if method == "GET", path == "/api/remote-devices/directory" {
        body = """
          {"devices":[{"id":"19300000-0000-4000-8000-000000000001","displayName":"Preview Mac",
          "sharedWithMe":true,"supportsTunnelV3":true,"serviceSessions":true,
          "connections":[{"id":"19300000-0000-4000-8000-000000000002","kind":"desktop",
          "displayName":"Preview Mac","supportsRemoteDesktop":true}],
          "services":[{"service":"exec","action":"ask"},{"service":"forward","action":"allow"}]}]}
          """
      } else if method == "POST",
        path == "/api/node-tunnel/v3/connect" || path == "/api/node-tunnel/v3/authorize-stream"
      {
        body = "{}"
      } else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(body.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }
  }
#endif
