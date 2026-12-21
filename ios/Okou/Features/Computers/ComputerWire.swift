import Foundation

enum ComputerConnectionFailure: Error {
  case denied, unsupported, disconnected, invalidVideo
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
    else { throw ComputerConnectionFailure.denied }
    guard welcome.version == 3, welcome.streamGrants == true else {
      throw ComputerConnectionFailure.unsupported
    }
    return welcome
  }

  enum Operation: String { case desktop, terminal }

  func open(_ grant: Data, operation: Operation) async throws {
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
    guard operation == .desktop else { return }
    guard try await read(4) == Data("OKS2".utf8) else {
      throw ComputerConnectionFailure.unsupported
    }
    // H.264 and HEVC, embedded cursor, 1080p capture ceiling.
    try await write(Data([1 | 2 | 8]))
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

  /// Consume probes and cursor messages until one picture has been decoded.
  /// The host waits for the first acknowledgement before sending picture two.
  func receivePicture(
    first: Bool,
    display: @Sendable (Data, Bool) async throws -> Void,
    acknowledge: @Sendable () async throws -> Void
  ) async throws {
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
        return
      default:
        throw ComputerConnectionFailure.invalidVideo
      }
    }
  }
}
