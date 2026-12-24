import Foundation

struct ComputerResources: Decodable, Sendable {
  struct Capacity: Sendable {
    let used: Double
    let total: Double
    var percent: Int { Int((used / total * 100).rounded()) }

    init?(available: Double?, total: Double?) {
      guard let available, let total, total > 0, available >= 0 else { return nil }
      self.used = max(0, total - available)
      self.total = total
    }
  }

  let os: String
  let host: String?
  let cores: Int
  let load: Double
  private let cpuIdle: Double
  private let memoryTotal: Double?
  private let memoryAvailable: Double?
  private let diskTotal: Double?
  private let diskAvailable: Double?
  let tx: Double
  let rx: Double

  var cpu: Int { Int((100 - min(100, max(0, cpuIdle))).rounded()) }
  var memory: Capacity? { Capacity(available: memoryAvailable, total: memoryTotal) }
  var disk: Capacity? { Capacity(available: diskAvailable, total: diskTotal) }
}

struct ComputerTraffic: Sendable {
  struct Point: Sendable {
    let time: ContinuousClock.Instant
    let upload: Double
    let download: Double
  }

  private(set) var points: [Point] = []

  mutating func append(_ sample: ComputerResources, at time: ContinuousClock.Instant = .now) {
    points.removeAll { $0.time.duration(to: time) >= .seconds(30) }
    if points.count == 30 { points.removeFirst() }
    points.append(Point(time: time, upload: sample.tx, download: sample.rx))
  }
}

/// The node uses a close-delimited HTTP response with one JSON data line per event.
/// QUIC reads can split a header, UTF-8 scalar or event, or contain multiple events.
struct ResourceStream {
  private var pending = Data()
  private var receivedHead = false
  private var previous: ComputerResources?
  private static let limit = 65_536

  mutating func consume(_ chunk: Data) throws -> [ComputerResources] {
    pending.append(chunk)
    if !receivedHead {
      guard let boundary = pending.range(of: Data("\r\n\r\n".utf8)) else {
        guard pending.count < Self.limit else { throw ComputerConnectionFailure.unsupported }
        return []
      }
      let header = pending[..<boundary.lowerBound]
      guard header.count < Self.limit, let text = String(data: header, encoding: .utf8) else {
        throw ComputerConnectionFailure.unsupported
      }
      let lines = text.components(separatedBy: "\r\n")
      let status = lines[0].split(separator: " ")
      guard status.count >= 2, ["HTTP/1.0", "HTTP/1.1"].contains(status[0]) else {
        throw ComputerConnectionFailure.unsupported
      }
      if status[1] == "401" || status[1] == "403" { throw ComputerConnectionFailure.denied }
      guard status[1] == "200",
        lines.dropFirst().contains(where: {
          let fields = $0.lowercased().split(separator: ":", maxSplits: 1)
          return fields.count == 2 && fields[0] == "content-type"
            && fields[1].trimmingCharacters(in: .whitespaces).hasPrefix("text/event-stream")
        })
      else { throw ComputerConnectionFailure.unsupported }
      pending.removeSubrange(..<boundary.upperBound)
      receivedHead = true
    }
    var samples: [ComputerResources] = []
    while let end = pending.firstIndex(of: 10) {
      var line = pending[..<end]
      guard line.count < Self.limit else { throw ComputerConnectionFailure.unsupported }
      pending.removeSubrange(...end)
      if line.last == 13 { line = line.dropLast() }
      if line.starts(with: "data:".utf8) {
        let value = try JSONDecoder().decode(ComputerResources.self, from: line.dropFirst(5))
        guard value.tx >= 0, value.rx >= 0 else { throw ComputerConnectionFailure.unsupported }
        previous = value
        samples.append(value)
      } else if line.elementsEqual(": keepalive".utf8), let previous {
        samples.append(previous)
      }
    }
    guard pending.count < Self.limit else { throw ComputerConnectionFailure.unsupported }
    return samples
  }
}
