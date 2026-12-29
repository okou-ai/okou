#if DEBUG || STAGING
  import CCStateSwiftUI
  import ChatData
  import SwiftUI
  import Synchronization

  /// Exercise the production viewer, video decoder and system PiP on a
  /// device without signing in, enrolling a computer or sending real input.
  struct ComputerPicturePreview: View {
    static let enabled = ProcessInfo.processInfo.arguments.contains("--computer-pip")
    static let replaced = ProcessInfo.processInfo.arguments.contains("--computer-replaced")

    // Exercise the production confirmation and terminal packet on an isolated device.
    static var handoffPeer: ComputerChannel? {
      guard enabled, ProcessInfo.processInfo.arguments.contains("--computer-handoff") else {
        return nil
      }
      let bytes = Mutex(Data([1, 1, 7, 0, 0, 0, 1, 1]))
      return ComputerChannel(
        read: { count in
          try bytes.withLock { packets in
            guard packets.count >= count else { throw ComputerConnectionFailure.disconnected }
            defer { packets.removeFirst(count) }
            return Data(packets.prefix(count))
          }
        },
        write: { packet in
          guard packet == Data([1]) else { throw ComputerConnectionFailure.invalidVideo }
        })
    }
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

    /// Inspect actual packets at the offline peer, after encoding and queueing.
    static func input(on view: UIView) -> @Sendable (Data) async -> Void {
      guard enabled else { return { _ in } }
      let label = InputLabel()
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
        label?.receive(data)
      }
    }

    private final class InputLabel: UILabel {
      private var left = 0
      private var right = 0
      private var held = false
      private var scroll = CGPoint.zero

      func receive(_ data: Data) {
        if data.first == 5, data.count == 9 {
          scroll.x += CGFloat(Int16(bitPattern: word(data, 5)))
          scroll.y += CGFloat(Int16(bitPattern: word(data, 7)))
          text = "Scroll \(Int(scroll.x)),\(Int(scroll.y))"
          return
        }
        guard (6...60).contains(data.count), data.count.isMultiple(of: 6),
          data.first == 2 || data.first == 3
        else { return }
        var events: [String] = []
        for offset in stride(from: 0, to: data.count, by: 6) {
          let edge = data[offset + 1] == 0 ? "↑" : "↓"
          if data[offset] == 3 {
            let mask = data[offset + 1]
            if mask == 1 && !held { left += 1 }
            if mask == 4 { right += 1 }
            let action = mask == 0 ? (held ? "Up" : "Move") : (held ? "Drag" : "Down")
            held = mask != 0
            let position = "\(word(data, offset + 2)),\(word(data, offset + 4))"
            events.append("\(action) \(position)")
          } else {
            let code = data[(offset + 2)..<(offset + 6)].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            let name = DesktopModifier(rawValue: code)?.glyph ?? String(format: "%04x", code)
            events.append(name + edge)
          }
        }
        let counts = data.first == 3 ? "L\(left) R\(right) · " : ""
        text = counts + events.joined(separator: " ")
      }

      private func word(_ data: Data, _ offset: Int) -> UInt16 {
        UInt16(data[offset]) << 8 | UInt16(data[offset + 1])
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
    private static let deviceID = "19300000-0000-4000-8000-000000000001"
    private static let stoppedNetworkHost = Mutex<String?>(nil)

    override static func canInit(with request: URLRequest) -> Bool { true }
    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    private let cancelled = Mutex(false)

    override func stopLoading() { cancelled.withLock { $0 = true } }

    override func startLoading() {
      let method = request.httpMethod
      guard let url = request.url, let host = url.host(),
        host.hasSuffix(".computer-preview.invalid"),
        let response = HTTPURLResponse(
          url: url, statusCode: method == "PUT" ? 204 : 200, httpVersion: nil,
          headerFields: ["Content-Type": "application/json"])
      else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      let body: String
      let path = url.path
      let list = ProcessInfo.processInfo.arguments.contains("--computer-list")
      if method == "GET", path == "/api/org" {
        body = list ? #"{"computerLimit":20}"# : #"{"computerLimit":1}"#
      } else if method == "GET", path == "/api/remote-devices/directory" {
        let network = Self.stoppedNetworkHost.withLock { $0 == host ? "ask" : "allow" }
        body =
          list
          ? previewList
          : """
          {"devices":[{"id":"\(Self.deviceID)","displayName":"Preview Mac",
          "software":{"product":"desktop","version":"preview"},
          "sharedWithMe":true,"supportsTunnelV3":true,"serviceSessions":true,"supportsResources":true,
          "connections":[{"id":"19300000-0000-4000-8000-000000000002","kind":"desktop",
          "displayName":"Preview Mac","supportsRemoteDesktop":true,"supportsTerminal":true}],
          "services":[{"service":"exec","action":"ask"},{"service":"forward","action":"\(network)"}]}]}
          """
      } else if !list, method == "PUT",
        path == "/api/remote-devices/\(Self.deviceID)/service-access",
        stopsNetworkAccess
      {
        Self.stoppedNetworkHost.withLock { $0 = host }
        body = ""
      } else if method == "GET", list,
        let index = Self.indices.first(where: {
          path == "/api/computer-use/hosts/\(connectionID($0))"
        })
      {
        deliverHost(index, response: response)
        return
      } else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      deliver(body, response: response)
    }

    private var stopsNetworkAccess: Bool {
      guard let stream = request.httpBodyStream ?? request.httpBody.map({ InputStream(data: $0) })
      else { return false }
      stream.open()
      defer { stream.close() }
      let change = try? JSONSerialization.jsonObject(with: stream) as? [String: String]
      return change == ["service": "forward", "action": "ask"]
    }

    // Opt into a slow first host, an offline one, a terminal-only server,
    // and an unavailable status without changing the single-host PiP preview.
    private static let indices = 1...19

    private var previewList: String {
      let devices = Self.indices.map(previewDevice).joined(separator: ",")
      return #"{"devices":[\#(devices)]}"#
    }

    private func connectionID(_ index: Int) -> String {
      String(format: "19400000-0000-4000-8000-%012d", index)
    }

    private func deliverHost(_ index: Int, response: HTTPURLResponse) {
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

    private func previewDevice(_ index: Int) -> String {
      let names = ["Slow Mac", "Office Mac", "Offline Mac", "Lab server", "Travel Mac"]
      let name = index <= names.count ? names[index - 1] : "Studio \(index)"
      // Keep the slow host first and place Studio 12 ahead of the undated names.
      let access: String
      switch index {
      case 1: access = #""lastAccessedAt":"2026-07-02T12:00:00.000Z","#
      case 12: access = #""lastAccessedAt":"2026-07-01T12:00:00.000Z","#
      default: access = ""
      }
      let suffix = String(format: "%012d", index)
      return """
        {"id":"19300000-0000-4000-8000-\(suffix)","displayName":"\(name)",
        \(access)"software":{"product":"\(index == 4 ? "node" : "desktop")","version":"preview"},
        "supportsTunnelV3":true,"serviceSessions":true,
        "connections":[{"id":"\(connectionID(index))","kind":"desktop",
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
