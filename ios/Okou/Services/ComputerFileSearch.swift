import ChatData
import Foundation
import IrohLib

struct ComputerFolderListing: Decodable, Sendable {
  struct Directory: Decodable, Sendable, Identifiable {
    let name: String
    let path: String

    // A remote filesystem can distinguish canonically equivalent names.
    var id: Data { Data(path.utf8) }
  }
  let path: String
  let parentPath: String?
  let homePath: String
  let directories: [Directory]
  let truncated: Bool

  var breadcrumbs: [String] { ProjectFolderPath.breadcrumbs(path, home: homePath) }
}

enum FolderReadError: Error { case invalidPath, denied, missing, access }

/// Bounded reads over the computer's non-interactive file service.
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
    let request = try fileRequest(
      "search",
      items: [
        URLQueryItem(name: "workspace", value: root), URLQueryItem(name: "q", value: query),
        URLQueryItem(name: "limit", value: "8")
      ])
    let reply = try await read(host, devices: devices, request: request, limit: 256 * 1024)
    return try entries(from: reply)
  }

  static func folders(on host: UUID, path: String?, devices: ChatRemoteDevices) async throws
    -> ComputerFolderListing
  {
    let reply = try await read(
      host, devices: devices, request: directoryRequest(path), limit: 2 * 1024 * 1024)
    return try listing(from: reply)
  }

  private static func read(_ host: UUID, devices: ChatRemoteDevices, request: Data, limit: Int)
    async throws -> Data
  {
    let data = try await devices.openFiles(connectionID: host)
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
        try await channel.openFiles()
        try Task.checkCancellation()
        try await channel.write(request)
        let reply = try await stream.recv().readToEnd(sizeLimit: numericCast(limit))
        try Task.checkCancellation()
        return reply
      }
    }
  }

  static func directoryRequest(_ path: String?) throws -> Data {
    try fileRequest("list", items: path.map { [URLQueryItem(name: "path", value: $0)] } ?? [])
  }

  private static func fileRequest(_ route: String, items: [URLQueryItem]) throws -> Data {
    var query = ""
    if !items.isEmpty {
      var url = URLComponents()
      url.queryItems = items
      guard let params = url.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
      else { throw ComputerConnectionFailure.unsupported }
      query = "?\(params)"
    }
    let head =
      "GET /v1/fs/\(route)\(query) HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n"
    return Data(head.utf8)
  }

  /// The node returns a single, fixed-length JSON response on this stream.
  private static func responseBody(_ response: Data) throws -> Data {
    guard let split = response.range(of: Data("\r\n\r\n".utf8)),
      split.lowerBound <= 65_536,
      let head = String(data: response[..<split.lowerBound], encoding: .utf8)
    else { throw ComputerConnectionFailure.disconnected }
    let body = response[split.upperBound...]
    let headers = head.components(separatedBy: "\r\n").dropFirst()
    guard let length = headers.first(where: { $0.lowercased().hasPrefix("content-length:") }),
      Int(length.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces))
        == body.count
    else { throw ComputerConnectionFailure.disconnected }
    if head.hasPrefix("HTTP/1.1 400 ") || head.hasPrefix("HTTP/1.1 409 ") {
      throw FolderReadError.invalidPath
    }
    if head.hasPrefix("HTTP/1.1 403 ") { throw FolderReadError.denied }
    if head.hasPrefix("HTTP/1.1 404 ") { throw FolderReadError.missing }
    guard head.hasPrefix("HTTP/1.1 200 ") else { throw ComputerConnectionFailure.disconnected }
    return body
  }

  static func listing(from response: Data) throws -> ComputerFolderListing {
    let result = try JSONDecoder().decode(ComputerFolderListing.self, from: responseBody(response))
    guard ProjectFolderPath.isAbsolute(result.path), result.directories.count <= 200 else {
      throw ComputerConnectionFailure.disconnected
    }
    return result
  }

  private static func entries(from response: Data) throws -> [Entry] {
    struct Page: Decodable { let items: [Entry] }
    let page = try JSONDecoder().decode(Page.self, from: responseBody(response))
    return page.items.prefix(8).filter {
      !$0.path.isEmpty && $0.path.utf16.count <= 4096 && !$0.path.hasPrefix("/")
        && !$0.path.split(separator: "/").contains("..")
    }
  }
}
