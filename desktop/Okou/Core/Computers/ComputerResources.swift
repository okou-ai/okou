import Foundation

public enum DashboardAccess: Error {
  case verificationRequired
}

/// Network observations are local to this viewer, never part of the remote machine sample.
public struct ComputerNetwork: Decodable, Sendable {
  public let direct: Bool
  public let rttMs: Double?
  private let pathRelay: String?
  private var region: String?

  func localized(regions: [String: String]?) -> Self {
    var result = self
    if let pathRelay, let key = regions?[pathRelay] {
      result.region =
        [
          "ap-cn2": "Asia Pacific CN2", "apac": "Asia Pacific", "cn-beijing": "Beijing",
          "eeur": "Eastern Europe", "enam": "Eastern North America", "sam": "South America",
          "us-cn2": "US CN2", "weur": "Western Europe", "wnam": "Western North America",
        ][key]
    }
    return result
  }

  public var route: String {
    guard rttMs != nil else { return "—" }
    if direct { return "Direct" }
    return region.map { "Relay · \($0)" } ?? "Relay"
  }
}

public struct ComputerResources: Decodable, Sendable {
  public struct Capacity: Sendable {
    public let used: Double
    public let total: Double
    public var percent: Int { Int((used / total * 100).rounded()) }

    init?(available: Double?, total: Double?) {
      guard let available, let total, total > 0, available >= 0 else { return nil }
      self.used = max(0, total - available)
      self.total = total
    }
  }

  public let os: String
  public let host: String?
  public let cores: Int
  public let load: Double
  private let cpuIdle: Double
  private let memoryTotal: Double?
  private let memoryAvailable: Double?
  private let diskTotal: Double?
  private let diskAvailable: Double?
  public let tx: Double
  public let rx: Double

  public var cpu: Int { Int((100 - min(100, max(0, cpuIdle))).rounded()) }
  public var memory: Capacity? { Capacity(available: memoryAvailable, total: memoryTotal) }
  public var disk: Capacity? { Capacity(available: diskAvailable, total: diskTotal) }
}

public struct ComputerTraffic: Sendable {
  public struct Point: Sendable {
    public let time: ContinuousClock.Instant
    public let upload: Double
    public let download: Double
  }

  public private(set) var points: [Point] = []

  public init() {}

  public mutating func append(_ sample: ComputerResources, at time: ContinuousClock.Instant = .now)
  {
    points.removeAll { $0.time.duration(to: time) >= .seconds(30) }
    if points.count == 30 { points.removeFirst() }
    points.append(Point(time: time, upload: sample.tx, download: sample.rx))
  }
}

/// The node uses a close-delimited HTTP response with one JSON data line per event.
/// Mux records can split a header, UTF-8 scalar or event, or contain multiple events.
struct ResourceStream {
  private var pending = Data()
  private var receivedHead = false
  private var previous: ComputerResources?
  private static let limit = 65_536

  mutating func consume(_ chunk: Data) throws -> [ComputerResources] {
    pending.append(chunk)
    if !receivedHead {
      guard let boundary = pending.range(of: Data("\r\n\r\n".utf8)) else {
        guard pending.count < Self.limit else { throw ComputerFailure.unsupported }
        return []
      }
      let header = pending[..<boundary.lowerBound]
      guard header.count < Self.limit, let text = String(data: header, encoding: .utf8) else {
        throw ComputerFailure.unsupported
      }
      let lines = text.components(separatedBy: "\r\n")
      let status = lines[0].split(separator: " ")
      guard status.count >= 2, ["HTTP/1.0", "HTTP/1.1"].contains(status[0]) else {
        throw ComputerFailure.unsupported
      }
      if status[1] == "401" || status[1] == "403" { throw ComputerFailure.denied }
      guard status[1] == "200",
        lines.dropFirst().contains(where: {
          let fields = $0.lowercased().split(separator: ":", maxSplits: 1)
          return fields.count == 2 && fields[0] == "content-type"
            && fields[1].trimmingCharacters(in: .whitespaces).hasPrefix("text/event-stream")
        })
      else { throw ComputerFailure.unsupported }
      pending.removeSubrange(..<boundary.upperBound)
      receivedHead = true
    }
    var samples: [ComputerResources] = []
    while let end = pending.firstIndex(of: 10) {
      var line = pending[..<end]
      guard line.count < Self.limit else { throw ComputerFailure.unsupported }
      pending.removeSubrange(...end)
      if line.last == 13 { line = line.dropLast() }
      if line.starts(with: "data:".utf8) {
        let value = try JSONDecoder().decode(ComputerResources.self, from: line.dropFirst(5))
        guard value.tx >= 0, value.rx >= 0 else { throw ComputerFailure.unsupported }
        previous = value
        samples.append(value)
      } else if line.elementsEqual(": keepalive".utf8), let previous {
        samples.append(previous)
      }
    }
    guard pending.count < Self.limit else { throw ComputerFailure.unsupported }
    return samples
  }
}

extension ComputerClient {
  public func monitor(
    _ computer: RemoteComputer, verify: Bool,
    network: @escaping @MainActor @Sendable (ComputerNetwork) -> Void,
    receive: @escaping @MainActor @Sendable (ComputerResources) -> Void
  ) async throws {
    let offer = try await offer(for: computer, purpose: .dashboard(verify: verify))
    try await ComputerMux(helper: helper, target: offer.target).run(network: network) {
      path, stop in
      let (control, resources) = try await ComputerMux.setup(abort: stop) {
        let control = try await ComputerChannel.connect(path: path)
        _ = try await control.hello(offer, version: version)
        let resources = try await ComputerChannel.connect(path: path)
        try await resources.openResources()
        return (control, resources)
      }
      defer { withExtendedLifetime(control) {} }
      var stream = ResourceStream()
      while true {
        let chunk = try await ComputerMux.setup(abort: stop) { try await resources.readChunk() }
        for sample in try stream.consume(chunk) {
          try Task.checkCancellation()
          await receive(sample)
        }
      }
    }
  }
}
