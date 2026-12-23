import ChatData
import Foundation
import IrohLib

/// A bounded read of the project index over the node's non-interactive Control service.
/// Only relative paths are returned to the composer. No file contents are transferred.
enum ComputerFileSearch {
  struct Entry: Decodable, Sendable {
    enum Kind: String, Decodable, Sendable { case file, directory }
    let kind: Kind
    let path: String
  }

  static func search(_ project: ChatProject, query: String, devices: ChatRemoteDevices)
    async throws -> [Entry]
  {
    guard let host = project.connectionId, let root = project.path, !root.isEmpty else { return [] }
    let data = try await devices.openProjectFiles(project)
    try Task.checkCancellation()
    let offer = try ComputerOffer.parse(data, host: host)
    let version =
      Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
      as? String ?? "ios"
    return try await ComputerTunnel.withConnection(offer) { connection, close in
      try await ComputerTunnel.handshake(abort: close) {
        let control = try await ComputerChannel(connection.openBi())
        defer { withExtendedLifetime(control) {} }
        _ = try await control.hello(offer, version: version, interactive: false)
        try Task.checkCancellation()
        let stream = try await connection.openBi()
        let channel = ComputerChannel(stream)
        return try await search(channel, root: root, query: query) {
          try await stream.recv().readToEnd(sizeLimit: 256 * 1024)
        }
      }
    }
  }

  static func search(
    _ channel: ComputerChannel, root: String, query: String,
    response: @Sendable () async throws -> Data
  ) async throws -> [Entry] {
    try await channel.openFileSearch()
    try Task.checkCancellation()
    try await channel.write(request(root: root, query: query))
    let reply = try await response()
    try Task.checkCancellation()
    return try entries(from: reply)
  }

  private static func request(root: String, query: String) throws -> Data {
    var url = URLComponents()
    url.queryItems = [
      URLQueryItem(name: "workspace", value: root), URLQueryItem(name: "q", value: query),
      URLQueryItem(name: "limit", value: "8")
    ]
    guard let params = url.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
    else { throw ComputerConnectionFailure.unsupported }
    let head =
      "GET /v1/fs/search?\(params) HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n"
    return Data(head.utf8)
  }

  /// The node returns a single, fixed-length JSON response on this stream.
  private static func entries(from response: Data) throws -> [Entry] {
    struct Page: Decodable { let items: [Entry] }
    guard let split = response.range(of: Data("\r\n\r\n".utf8)),
      split.lowerBound <= 65_536,
      let head = String(data: response[..<split.lowerBound], encoding: .utf8),
      head.hasPrefix("HTTP/1.1 200 ")
    else { throw ComputerConnectionFailure.disconnected }
    let body = response[split.upperBound...]
    let headers = head.components(separatedBy: "\r\n").dropFirst()
    guard let length = headers.first(where: { $0.lowercased().hasPrefix("content-length:") }),
      Int(length.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces))
        == body.count
    else { throw ComputerConnectionFailure.disconnected }
    return try JSONDecoder().decode(Page.self, from: body).items.prefix(8).filter {
      !$0.path.isEmpty && $0.path.utf16.count <= 4096 && !$0.path.hasPrefix("/")
        && !$0.path.split(separator: "/").contains("..")
    }
  }
}
