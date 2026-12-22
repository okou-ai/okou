#if DEBUG || STAGING
  import CCStateSwiftUI
  import ChatData
  import SwiftUI
  import Synchronization

  /// Exercise the production viewer, video decoder and system PiP on a
  /// device without signing in, enrolling a computer or sending real input.
  struct ComputerPicturePreview: View {
    static let enabled = ProcessInfo.processInfo.arguments.contains("--computer-pip")
    // Keep authentication, chat and workspace ownership live. Only
    // the device service uses the local transport in this opt-in regression run.
    static let workspaceClient: APIClient? =
      ProcessInfo.processInfo.arguments.contains("--computer-pip-workspace")
      ? try? PreviewWorkspace.makeClient() : nil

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
              ComputersView(resources: resources.remoteDevices)
            }
          }
          .onChange(of: resources.remoteDevices.viewer.floating?.id) { _, id in
            if id != nil { settings = false }
          }
          .modifier(ComputerViewerPrivacy(resources: resources.remoteDevices))
        }
      case .failure(let error):
        Text(verbatim: error.localizedDescription)
      }
    }

    /// Echo the last short keyboard or click packet at the offline peer, after
    /// encoding and queueing. Ignore video ACKs, pointer motion and text batches.
    static func input(on view: UIView) -> @Sendable (Data) async -> Void {
      guard enabled else { return { _ in } }
      let label = UILabel()
      label.textColor = .white
      label.backgroundColor = .black
      label.font = .preferredFont(forTextStyle: .subheadline)
      label.accessibilityIdentifier = "computer-preview-input"
      label.translatesAutoresizingMaskIntoConstraints = false
      view.addSubview(label)
      NSLayoutConstraint.activate([
        label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
        label.topAnchor.constraint(equalTo: view.topAnchor, constant: OkouSpace.sm)
      ])
      return { @MainActor [weak label] data in
        guard (6...60).contains(data.count), data.count.isMultiple(of: 6),
          data.first == 2 || data.count > 6
        else { return }
        var events: [String] = []
        for offset in stride(from: 0, to: data.count, by: 6) {
          let edge = data[offset + 1] == 0 ? "↑" : "↓"
          if data[offset] == 3 {
            events.append("Click" + edge)
          } else {
            let code = data[(offset + 2)..<(offset + 6)].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            let name = DesktopModifier(rawValue: code)?.glyph ?? String(format: "%04x", code)
            events.append(name + edge)
          }
        }
        label?.text = events.joined(separator: " ")
      }
    }

    /// Locally encoded numbered AVC frames let device tests verify live playback offline.
    static let frames = [
      "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhMxwABBqjgACBzJ"
        + "ycnGYAgAAQNwABAbADgWNzc2No8EAAQCEkhACcxsHAIBWODggjEnJ1111zOGKYnrrrrrrp666666"
        + "4rAEAACBsAAIDQAeC5sbG5vHggXdwiREDgEArHBwQRjrrw==",
      "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAgjxwABBXjgACC9J"
        + "ycZgOAAIPgAAgwgACBKAOSwgAB0BEIAAeAdYOAgIZBwEBDODgQFMg4EBTIvACwABAtAAEGEAaHCw"
        + "tDxMTE3QQAIjGhAAR3uwcBARjg4EBWJOTrrrhZQHAAEC0AAQEABoclv/BwADAAAgHmQcAAwAAIB5"
        + "nBwADAAAgHmQcAAwAAIB5kQAERCAAR1gcBELlhwEQuXgcCOVLDgRypZnFcqWlrrisBwABB9AAEGA"
        + "AAQJQBxMEAAOgJEAAPAPg4EBWIOBAViDgICMQcBARgLOA4AAgWAACAgAMAAES2WBwADIAAgHGRwA"
        + "DIAAgHGccAAyAAIBxkcAAyAAIBxn/xAAgACBShAAEAAQMEHAiFSw4EQqX4cBHLlhwEcuX4TwHAAE"
        + "C0AAQEQBodlgcAAwAAIB5kHAAMAACAeZwcAAwAAIB5kHAAMAACAeZ/8IASnOEATGMnrrrilAEAAC"
        + "BaAAICAAwOlpYWFseCABEawIACO58HAgKxwcBARjFKA4AAg+gACDCAAIEgA5LCAAGwOhAADgCIHA"
        + "gKZBwICmcHAQEMg4CAhnT114",
      "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhMxwAxwABBNiO8n"
        + "GYDgACEgAAIOoAAgcgAhLCWhAADYGWKsVeDggYyDggYyLwAsAAQNwABB1ADwWNjcGCsrK+gDhAAi"
        + "Mbivg4IGYvLhObvXXCygOAAIG4AAgNAB4LS3/g4ABoAAQGTIOAAaAAEBkzg4ABoAAQGTIOAAaAAE"
        + "BkyVCAAiLNptwOCITLDgiEy04YUxddddcLqA4AAgbAACA0AHAtLA4ABsAAQGDI4ABsAAQGDOOAAb"
        + "AAEBgyOAAbAAEBgz/50IAERH1+4cIhEsOEQiX6euuuuuKwHAAEJEAAQdQABA4ABCWEWhAADQGQti"
        + "3g4QOZBwgczisAQAAIGwAAgNAB4Lmxsbm8eUV8HBAzHXXg==",
      "AAAAAWdCwAraHJsBEAAAAwAQAAADAyjxImoAAAABaM4PyAAAAAFliIQ6EYoAAhPxwABA0jgACAFJ"
        + "xmAIAAEDgAAQHQASDBwcnJxHggEhChKT4OIAmOJCwIxQABFFiAACAOAMhAAEZDMAQAAIHIAAgOgA"
        + "gGDk5ODiPBASFKFTeDkAbHEAsScnXXM8ssLOA4AAgcgACA4ACQYlv/BwADQAAgNmQcAA0AAIDZnB"
        + "wADQAAgNmQcAA0AAIDZkQCVCWsDkMSWHIYkvBiUsolLM889ddddrC6gOAAIHAAAgOAAgGJYHAANg"
        + "ACA0ZHAANgACA0ZxwADYAAgNGRwADYAAgNGf/EASoRaDiGLLDiGLL8qnLKpy/T111111xWAIAAED"
        + "gAAQHAASDJwcHJzHgltgOg5AGxxALHXXgA=="
    ]
  }

  @MainActor private final class PreviewWorkspace {
    let workspace: WorkspaceStore
    let origin: URL

    init() throws {
      let client = try Self.makeClient()
      origin = client.baseURL
      workspace = WorkspaceStore(client: client, webURL: origin)
    }

    static func makeClient() throws -> APIClient {
      guard let origin = URL(string: "https://\(UUID().uuidString).computer-preview.invalid") else {
        throw APIClientError.invalidURL
      }
      let config = URLSessionConfiguration.ephemeral
      config.protocolClasses = [PicturePreviewTransport.self]
      return APIClient(
        baseURL: origin, clientVersion: "1.0.0", session: URLSession(configuration: config)
      ) { "local-preview" }
    }
  }

  // URLProtocol requires restating inherited Sendability. Cancellation can race delivery.
  private final class PicturePreviewTransport: URLProtocol, @unchecked Sendable {
    override static func canInit(with request: URLRequest) -> Bool { true }
    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    private let cancelled = Mutex(false)

    override func stopLoading() { cancelled.withLock { $0 = true } }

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
      if method == "GET", ProcessInfo.processInfo.arguments.contains("--computer-list") {
        loadList(url, response: response)
        return
      }
      if method == "GET", path == "/api/org" {
        body = #"{"computerLimit":1}"#
      } else if method == "GET", path == "/api/remote-devices/directory" {
        body = """
          {"devices":[{"id":"19300000-0000-4000-8000-000000000001","displayName":"Preview Mac",
          "software":{"product":"desktop","version":"preview"},
          "sharedWithMe":true,"supportsTunnelV3":true,"serviceSessions":true,
          "connections":[{"id":"19300000-0000-4000-8000-000000000002","kind":"desktop",
          "displayName":"Preview Mac","supportsRemoteDesktop":true,"supportsTerminal":true}],
          "services":[{"service":"exec","action":"ask"},{"service":"forward","action":"allow"}]}]}
          """
      } else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      deliver(body, response: response)
    }

    // Opt into a slow first host, an offline one, a terminal-only server,
    // and an unavailable status without changing the single-host PiP preview.
    private func loadList(_ url: URL, response: HTTPURLResponse) {
      switch url.path {
      case "/api/org":
        deliver(#"{"computerLimit":20}"#, response: response)
      case "/api/remote-devices/directory":
        let devices = (1...19).map(previewDevice).joined(separator: ",")
        deliver(#"{"devices":[\#(devices)]}"#, response: response)
      default:
        guard url.path.hasPrefix("/api/computer-use/hosts/"),
          let index = Int(url.lastPathComponent.suffix(2)), (1...19).contains(index)
        else {
          client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
          return
        }
        let delay = index == 1 ? 20.0 : (index <= 5 ? 0.1 : 1.5)
        DispatchQueue.global().asyncAfter(deadline: .now() + delay) { [weak self] in
          guard let self, !self.cancelled.withLock({ $0 }) else { return }
          if index == 5 {
            self.client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
          }
          let body = """
            {"status":"\(index == 3 ? "offline" : "online")","appVersion":"preview",
            "osVersion":"\(index == 4 ? "Linux" : "macOS")",
            "permissions":{"screenRecording":true,"accessibility":true}}
            """
          self.deliver(body, response: response)
        }
      }
    }

    private func previewDevice(_ index: Int) -> String {
      let names = ["Slow Mac", "Office Mac", "Offline Mac", "Lab server", "Travel Mac"]
      let name = index <= names.count ? names[index - 1] : "Studio \(index)"
      let suffix = String(format: "%012d", index)
      return """
        {"id":"19300000-0000-4000-8000-\(suffix)","displayName":"\(name)",
        "software":{"product":"\(index == 4 ? "node" : "desktop")","version":"preview"},
        "supportsTunnelV3":true,"serviceSessions":true,
        "connections":[{"id":"19400000-0000-4000-8000-\(suffix)","kind":"desktop",
        "displayName":"\(name)","supportsRemoteDesktop":\(index != 4),"supportsTerminal":true}]}
        """
    }

    private func deliver(_ body: String, response: HTTPURLResponse) {
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(body.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }
  }
#endif
