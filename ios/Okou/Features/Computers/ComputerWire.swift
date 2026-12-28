import Foundation

/// Only device classes cross the wire, never a user-provided host name.
enum DesktopController: UInt8, Sendable {
  case mac = 1
  case phone, tablet, browser, android, other

  var name: String {
    switch self {
    case .mac: "Mac"
    case .phone: "iPhone"
    case .tablet: "iPad"
    case .browser: computerText("Web browser")
    case .android: "Android"
    case .other: computerText("Another device")
    }
  }
}

enum DesktopQuality: UInt8, CaseIterable, Sendable {
  case fullHD = 1
  case quadHD
  case ultraHD

  var height: Int {
    switch self {
    case .fullHD: 1080
    case .quadHD: 1440
    case .ultraHD: 2160
    }
  }

  func accepts(width: Int, height: Int) -> Bool {
    (1...self.height).contains(height) && (1...(self.height * 16 / 9)).contains(width)
  }
}

enum ComputerConnectionFailure: Error, Equatable {
  case denied, unsupported, disconnected, invalidVideo
  case replaced(DesktopController)
}

/// The connection and the stream grant are issued separately for this viewer.
struct ComputerOffer: Decodable, Sendable {
  struct Target: Decodable, Sendable {
    let nodeId: UUID
    let endpointId: String
    let relayUrls: [String]
    let relayToken: String?
    let directAddrs: [String]
  }

  let service: String
  let target: Target
  let ticket: String

  static func parse(_ data: Data, host: UUID) throws -> Self {
    let offer = try JSONDecoder().decode(Self.self, from: data)
    guard offer.service == "control", offer.target.nodeId == host, !offer.ticket.isEmpty,
      !offer.target.directAddrs.isEmpty || !offer.target.relayUrls.isEmpty
    else { throw ComputerConnectionFailure.denied }
    return offer
  }
}

struct DesktopFormat: Sendable {
  let width: Int
  let height: Int
  let codec: Int
  let pixelScroll: Bool
}

struct ComputerDisplays: Sendable, Equatable {
  struct Monitor: Identifiable, Sendable, Equatable {
    let id: Int
    let width: Int
    let height: Int
    let primary: Bool
  }

  let epoch: Int
  let selection: Int
  let active: Int
  let width: Int
  let height: Int
  let displays: [Monitor]

  var current: Monitor? { displays.first { $0.id == active } }
  var showChoices: Bool { displays.count > 1 || (active == 0 && !displays.isEmpty) }

  static func validLength(_ size: Int) -> Bool {
    (16...(16 + 64 * 9)).contains(size) && (size - 16) % 9 == 0
  }

  init(_ data: Data, quality: DesktopQuality = .fullHD) throws {
    guard Self.validLength(data.count) else { throw ComputerConnectionFailure.invalidVideo }
    var rest = data
    func read(_ count: Int) -> Int {
      defer { rest.removeFirst(count) }
      return rest.prefix(count).reduce(0) { $0 << 8 | Int($1) }
    }
    epoch = read(4)
    selection = read(4)
    active = read(4)
    width = read(2)
    height = read(2)
    var ids = Set<Int>()
    var entries: [Monitor] = []
    while !rest.isEmpty {
      let id = read(4)
      let w = read(2)
      let h = read(2)
      let primary = read(1)
      guard id > 0, ids.insert(id).inserted, w > 0, h > 0, primary <= 1
      else { throw ComputerConnectionFailure.invalidVideo }
      entries.append(Monitor(id: id, width: w, height: h, primary: primary == 1))
    }
    let valid =
      active == 0
      ? width == 0 && height == 0
      : ids.contains(active) && quality.accepts(width: width, height: height)
    guard epoch > 0, valid else { throw ComputerConnectionFailure.invalidVideo }
    displays = entries
  }
}

/// A single ordered QUIC stream. The transport must return exactly the requested byte count.
struct ComputerChannel: Sendable {
  let read: @Sendable (Int) async throws -> Data
  let write: @Sendable (Data) async throws -> Void

  struct Welcome: Decodable, Sendable {
    let version: Int
    let nodeId: UUID
    let endpointId: String
    let kind: String
    let services: [String]
    let sessionId: UUID
    let streamGrants: Bool?
    let screenFeatures: [String]?
  }

  func hello(_ offer: ComputerOffer, version: String, interactive: Bool = true) async throws
    -> Welcome
  {
    struct Hello: Encodable {
      let type = "hello"
      let versions = [3, 3]
      let ticket: String
      let client: [String: String]
    }
    // V3 uses "web" for interactive viewers on every platform.
    let hello = Hello(ticket: offer.ticket, client: ["kind": "web", "version": version])
    let data = try await exchange(hello, expecting: "welcome")
    let welcome = try JSONDecoder().decode(Welcome.self, from: data)
    guard welcome.nodeId == offer.target.nodeId, welcome.endpointId == offer.target.endpointId,
      welcome.kind == "desktop" || welcome.kind == "standalone",
      welcome.services == ["svc:control"]
    else { throw ComputerConnectionFailure.denied }
    guard welcome.version == 3, !interactive || welcome.streamGrants == true else {
      throw ComputerConnectionFailure.unsupported
    }
    return welcome
  }

  enum Operation: String { case desktop, terminal }

  @discardableResult
  func open(
    _ grant: Data, operation: Operation, displaySwitch: Bool = false,
    quality: DesktopQuality = .fullHD, controller: DesktopController? = nil
  ) async throws -> UUID {
    struct Grant: Decodable {
      let id: UUID
      let ticket: String
    }
    struct Request: Encodable {
      let target = "svc:control"
      let operation: String
      let authorization: [String: String]
    }
    let grant = try JSONDecoder().decode(Grant.self, from: grant)
    guard !grant.ticket.isEmpty else { throw ComputerConnectionFailure.denied }
    let request = Request(operation: operation.rawValue, authorization: ["ticket": grant.ticket])
    _ = try await exchange(request, expecting: "opened")
    guard operation == .desktop else { return grant.id }
    guard try await read(4) == Data("OKS2".utf8) else {
      throw ComputerConnectionFailure.unsupported
    }
    let capabilities: UInt8 = (displaySwitch ? 0x23 : 0x03) | (quality.rawValue << 3)
    if displaySwitch, let controller {
      try await write(Data([capabilities | 0x80, controller.rawValue]))
    } else {
      try await write(Data([capabilities]))
    }
    return grant.id
  }

  func openClipboard(desktop: UUID) async throws {
    struct Request: Encodable {
      let target = "svc:control"
      let operation = "desktop"
      let authorization: [String: String]
    }
    let request = Request(authorization: ["desktop": desktop.uuidString.lowercased()])
    _ = try await exchange(request, expecting: "opened")
  }

  func openResources() async throws {
    _ = try await exchange(
      ["target": "svc:control", "operation": "resources"], expecting: "opened")
    let request =
      "GET /v1/resources HTTP/1.1\r\nHost: okou-node\r\n"
      + "Connection: close\r\nAccept: text/event-stream\r\n\r\n"
    try await write(Data(request.utf8))
  }

  func openFiles() async throws {
    _ = try await exchange(["target": "svc:control", "operation": "fs"], expecting: "opened")
  }

  private struct Response: Decodable {
    let type: String
    let code: String?
  }

  static func packet(_ request: some Encodable) throws -> Data {
    let json = try JSONEncoder().encode(request)
    guard (1...65_536).contains(json.count) else { throw ComputerConnectionFailure.unsupported }
    var packet = withUnsafeBytes(of: UInt32(json.count).bigEndian) { Data($0) }
    packet.append(json)
    return packet
  }

  func message() async throws -> Data {
    let size = try await read(4).reduce(0) { $0 << 8 | Int($1) }
    guard (1...65_536).contains(size) else { throw ComputerConnectionFailure.unsupported }
    return try await read(size)
  }

  private func exchange(_ request: some Encodable, expecting type: String) async throws -> Data {
    try Task.checkCancellation()
    try await write(Self.packet(request))
    let data = try await message()
    let reply = try JSONDecoder().decode(Response.self, from: data)
    guard reply.type == type else {
      switch reply.code {
      case "policy_denied", "unauthorized", "wrong_audience", "ticket_invalid":
        throw ComputerConnectionFailure.denied
      case "unsupported_version", "refused": throw ComputerConnectionFailure.unsupported
      default: throw ComputerConnectionFailure.disconnected
      }
    }
    return data
  }

  /// Nil means an idle desktop. Even an inherited off state overrides local preferences.
  func claimDesktop(
    confirm: @MainActor @Sendable (DesktopController) async -> Bool
  ) async throws -> ComputerPrivacy.Style? {
    guard let value = try await read(1).first else { throw ComputerConnectionFailure.disconnected }
    if value == 0 { return nil }
    guard let owner = DesktopController(rawValue: value) else {
      throw ComputerConnectionFailure.invalidVideo
    }
    guard await confirm(owner) else { throw CancellationError() }
    try Task.checkCancellation()
    try await write(Data([1]))
    guard let byte = try await read(1).first, let style = ComputerPrivacy.Style(rawValue: byte)
    else { throw ComputerConnectionFailure.invalidVideo }
    return style
  }

  func negotiate(pixelScroll: Bool) async throws -> DesktopFormat {
    let header = try await read(6)
    guard header.count == 6 else { throw ComputerConnectionFailure.invalidVideo }
    let width = Int(header[0]) << 8 | Int(header[1])
    let height = Int(header[2]) << 8 | Int(header[3])
    let codec = Int(header[4])
    guard (1...3840).contains(width), (1...2160).contains(height), codec == 1 || codec == 2
    else { throw ComputerConnectionFailure.invalidVideo }
    // A zero-length offer selects the reliable in-stream video channel.
    try await write(Data(repeating: 0, count: 4))
    return DesktopFormat(width: width, height: height, codec: codec, pixelScroll: pixelScroll)
  }

  /// A configuration is an ordered boundary between pictures.
  /// The host waits for the first acknowledgement before sending picture two.
  @discardableResult
  func receivePicture(
    first: Bool,
    displaySwitch: Bool = false, quality: DesktopQuality = .fullHD,
    privacy: (@Sendable (Data) async throws -> Void)? = nil,
    display: @Sendable (Data, Bool) async throws -> Void,
    acknowledge: @Sendable () async throws -> Void
  ) async throws -> ComputerDisplays? {
    while true {
      try Task.checkCancellation()
      let header = try await read(5)
      guard header.count == 5 else { throw ComputerConnectionFailure.invalidVideo }
      let length = header.dropFirst().reduce(0) { $0 << 8 | Int($1) }
      switch header[0] {
      case 0 where length == 0:
        try await acknowledge()
      case 3 where (1...65_536).contains(length):
        _ = try await read(length)
      case 4 where displaySwitch && ComputerDisplays.validLength(length):
        return try await ComputerDisplays(read(length), quality: quality)
      case 7 where displaySwitch && length == 1:
        guard let byte = try await read(1).first, let device = DesktopController(rawValue: byte)
        else { throw ComputerConnectionFailure.invalidVideo }
        throw ComputerConnectionFailure.replaced(device)
      case 6 where displaySwitch && length == 2:
        guard let privacy else { throw ComputerConnectionFailure.invalidVideo }
        try await privacy(read(length))
      case 1, 2:
        let key = header[0] == 1
        guard !first || key, (1...16 * 1024 * 1024).contains(length) else {
          throw ComputerConnectionFailure.invalidVideo
        }
        let data = try await read(length)
        try Task.checkCancellation()
        try await display(data, key)
        try Task.checkCancellation()
        try await acknowledge()
        return nil
      default:
        throw ComputerConnectionFailure.invalidVideo
      }
    }
  }
}
