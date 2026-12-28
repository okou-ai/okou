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
    case .browser: "Web browser"
    case .android: "Android"
    case .other: "Another device"
    }
  }
}

public enum DesktopQuality: UInt8, CaseIterable, Sendable {
  case fullHD = 1
  case quadHD
  case ultraHD

  public var height: Int {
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

public struct DesktopFormat: Sendable {
  public let width: Int
  public let height: Int
  public let codec: Int
  public let pixelScroll: Bool
  let localCursor: Bool
}

public struct ComputerDisplays: Sendable, Equatable {
  public struct Monitor: Identifiable, Sendable, Equatable {
    public let id: Int
    public let width: Int
    public let height: Int
    public let primary: Bool
  }

  public let epoch: Int
  public let selection: Int
  public let active: Int
  public let width: Int
  public let height: Int
  public let displays: [Monitor]

  public var current: Monitor? { displays.first { $0.id == active } }
  public var showChoices: Bool { displays.count > 1 || (active == 0 && !displays.isEmpty) }

  static func validLength(_ size: Int) -> Bool {
    (16...(16 + 64 * 9)).contains(size) && (size - 16) % 9 == 0
  }

  init(_ data: Data, quality: DesktopQuality = .fullHD) throws {
    guard Self.validLength(data.count) else { throw ComputerFailure.invalidVideo }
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
      else { throw ComputerFailure.invalidVideo }
      entries.append(Monitor(id: id, width: w, height: h, primary: primary == 1))
    }
    let valid =
      active == 0
      ? width == 0 && height == 0
      : ids.contains(active) && quality.accepts(width: width, height: height)
    guard epoch > 0, valid else { throw ComputerFailure.invalidVideo }
    displays = entries
  }
}

/// A single ordered QUIC stream. The transport must return exactly the requested byte count.
struct ComputerChannel: Sendable {
  let read: @Sendable (Int) async throws -> Data
  let write: @Sendable (Data) async throws -> Void
  let readChunk: @Sendable () async throws -> Data

  struct Welcome: Decodable, Sendable {
    let version: Int
    let nodeId: String
    let endpointId: String
    let kind: String
    let services: [String]
    let sessionId: UUID
    let streamGrants: Bool?
    let screenFeatures: [String]?
  }

  func hello(_ offer: ComputerOffer, version: String) async throws -> Welcome {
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
    else { throw ComputerFailure.denied }
    guard welcome.version == 3 else {
      throw ComputerFailure.unsupported
    }
    return welcome
  }

  func openResources() async throws {
    _ = try await exchange(
      ["target": "svc:control", "operation": "resources"], expecting: "opened")
    let request =
      "GET /v1/resources HTTP/1.1\r\nHost: okou-node\r\n"
      + "Connection: close\r\nAccept: text/event-stream\r\n\r\n"
    try await write(Data(request.utf8))
    try await write(Data())  // Local FIN closes only the request direction.
  }

  enum Operation: String, Sendable { case desktop, terminal, agent }

  private struct Request: Encodable {
    let target = "svc:control"
    let operation: String
    let authorization: [String: String]
  }

  func openClipboard(desktop: String) async throws {
    guard UUID(uuidString: desktop) != nil else { throw ComputerFailure.denied }
    let request = Request(operation: "desktop", authorization: ["desktop": desktop])
    _ = try await exchange(request, expecting: "opened")
  }

  func open(
    _ grant: ComputerStreamGrant, operation: Operation = .desktop, displaySwitch: Bool,
    quality: DesktopQuality = .fullHD, controller: DesktopController? = nil
  ) async throws {
    guard UUID(uuidString: grant.id) != nil, !grant.ticket.isEmpty else {
      throw ComputerFailure.denied
    }
    // The signed grant selects the Agent protocol on the terminal stream.
    let request = Request(
      operation: operation == .agent ? "terminal" : operation.rawValue,
      authorization: ["ticket": grant.ticket])
    _ = try await exchange(request, expecting: "opened")
    guard operation == .desktop else { return }
    guard try await read(4) == Data("OKS2".utf8) else {
      throw ComputerFailure.unsupported
    }
    let capabilities: UInt8 = (displaySwitch ? 0x23 : 0x03) | (quality.rawValue << 3)
    if displaySwitch, let controller {
      try await write(Data([capabilities | 0x80, controller.rawValue]))
    } else {
      try await write(Data([capabilities]))
    }
  }

  private struct Response: Decodable {
    let type: String
    let code: String?
  }

  static func packet(_ request: some Encodable) throws -> Data {
    let json = try JSONEncoder().encode(request)
    guard (1...65_536).contains(json.count) else { throw ComputerFailure.unsupported }
    var packet = withUnsafeBytes(of: UInt32(json.count).bigEndian) { Data($0) }
    packet.append(json)
    return packet
  }

  /// A logical packet (including its header) can span several local mux records.
  func send(_ packet: Data) async throws {
    var remaining = packet
    while !remaining.isEmpty {
      try Task.checkCancellation()
      try await write(Data(remaining.prefix(65_536)))
      remaining = remaining.dropFirst(65_536)
    }
  }

  func message() async throws -> Data {
    let size = try await read(4).reduce(0) { $0 << 8 | Int($1) }
    guard (1...65_536).contains(size) else { throw ComputerFailure.unsupported }
    return try await read(size)
  }

  private func exchange(_ request: some Encodable, expecting type: String) async throws -> Data {
    try Task.checkCancellation()
    try await send(Self.packet(request))
    let data = try await message()
    let reply = try JSONDecoder().decode(Response.self, from: data)
    guard reply.type == type else {
      switch reply.code {
      case "policy_denied", "unauthorized", "wrong_audience", "ticket_invalid":
        throw ComputerFailure.denied
      case "unsupported_version", "refused": throw ComputerFailure.unsupported
      default: throw ComputerFailure.disconnected
      }
    }
    return data
  }

  /// Nil means an idle desktop. Even an inherited off state overrides local preferences.
  func claimDesktop(
    confirm: @MainActor @Sendable (DesktopController) async -> Bool
  ) async throws -> PrivacyScreen? {
    guard let value = try await read(1).first else { throw ComputerFailure.disconnected }
    if value == 0 { return nil }
    guard let owner = DesktopController(rawValue: value) else { throw ComputerFailure.invalidVideo }
    guard await confirm(owner) else { throw CancellationError() }
    try Task.checkCancellation()
    try await write(Data([1]))
    guard let byte = try await read(1).first, let style = PrivacyScreen(rawValue: byte)
    else { throw ComputerFailure.invalidVideo }
    return style
  }

  func negotiate(pixelScroll: Bool) async throws -> DesktopFormat {
    let header = try await read(6)
    guard header.count == 6 else { throw ComputerFailure.invalidVideo }
    let width = Int(header[0]) << 8 | Int(header[1])
    let height = Int(header[2]) << 8 | Int(header[3])
    let codec = Int(header[4])
    guard (1...3840).contains(width), (1...2160).contains(height), codec == 1 || codec == 2
    else { throw ComputerFailure.invalidVideo }
    // A zero-length offer selects the reliable in-stream video channel.
    try await write(Data(repeating: 0, count: 4))
    return DesktopFormat(
      width: width, height: height, codec: codec, pixelScroll: pixelScroll,
      localCursor: header[5] == 1)
  }

  /// A configuration is an ordered boundary between pictures.
  /// The host waits for the first acknowledgement before sending picture two.
  @discardableResult
  func receivePicture(
    first: Bool,
    displaySwitch: Bool,
    quality: DesktopQuality = .fullHD,
    privacy: (@Sendable (Data) async throws -> Void)? = nil,
    cursor: @Sendable (Data) async -> Void,
    display: @Sendable (Data, Bool) async throws -> Void,
    acknowledge: @Sendable () async throws -> Void
  ) async throws -> ComputerDisplays? {
    while true {
      try Task.checkCancellation()
      let header = try await read(5)
      guard header.count == 5 else { throw ComputerFailure.invalidVideo }
      let length = header.dropFirst().reduce(0) { $0 << 8 | Int($1) }
      switch header[0] {
      case 0 where length == 0:
        try await acknowledge()
      case 3 where (1...65_536).contains(length):
        let shape = try await read(length)
        try Task.checkCancellation()
        await cursor(shape)
      case 7 where displaySwitch && length == 1:
        guard let byte = try await read(1).first, let device = DesktopController(rawValue: byte)
        else { throw ComputerFailure.invalidVideo }
        throw ComputerFailure.replaced(device.name)
      case 6 where displaySwitch && length == 2:
        guard let privacy else { throw ComputerFailure.invalidVideo }
        try await privacy(read(length))
      case 4 where displaySwitch && ComputerDisplays.validLength(length):
        return try await ComputerDisplays(read(length), quality: quality)
      case 1, 2:
        let key = header[0] == 1
        guard !first || key, (1...16 * 1024 * 1024).contains(length) else {
          throw ComputerFailure.invalidVideo
        }
        let data = try await read(length)
        try Task.checkCancellation()
        try await display(data, key)
        try Task.checkCancellation()
        try await acknowledge()
        return nil
      default:
        throw ComputerFailure.invalidVideo
      }
    }
  }
}
