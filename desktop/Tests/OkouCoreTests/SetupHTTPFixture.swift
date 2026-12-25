import Foundation

@testable import OkouCore

final class SyncHTTPBoundary: @unchecked Sendable {
  private let lock = NSLock()
  private var requests: [URLRequest] = []
  private var bodies: [JSONValue] = []
  private var handler: (@Sendable (SyncURLProtocol) -> Void)?

  func set(_ handler: @escaping @Sendable (SyncURLProtocol) -> Void) {
    lock.withLock {
      self.handler = handler
      requests = []
      bodies = []
    }
  }

  func serve(_ connection: SyncURLProtocol) {
    let body = connection.decodedBody
    let handler = lock.withLock {
      requests.append(connection.request)
      bodies.append(body)
      return self.handler
    }
    handler?(connection)
  }

  var capturedRequests: [URLRequest] { lock.withLock { requests } }
  var capturedBodies: [JSONValue] { lock.withLock { bodies } }
}

final class SyncURLProtocol: URLProtocol, @unchecked Sendable {
  static let boundary = SyncHTTPBoundary()
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() { Self.boundary.serve(self) }
  override func stopLoading() {}

  var decodedBody: JSONValue {
    if let data = request.httpBody, !data.isEmpty {
      return (try? JSONDecoder().decode(JSONValue.self, from: data)) ?? .null
    }
    guard let stream = request.httpBodyStream else { return .null }
    stream.open()
    defer { stream.close() }
    var bytes = [UInt8](repeating: 0, count: 4096)
    var data = Data()
    while stream.hasBytesAvailable {
      let count = stream.read(&bytes, maxLength: bytes.count)
      if count <= 0 { break }
      data.append(contentsOf: bytes.prefix(count))
    }
    return data.isEmpty ? .null : ((try? JSONDecoder().decode(JSONValue.self, from: data)) ?? .null)
  }

  func reply(_ body: JSONValue, status: Int = 200) {
    let data = try! JSONEncoder().encode(body)
    let response = HTTPURLResponse(
      url: request.url!, statusCode: status, httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "application/json"])!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: data)
    client?.urlProtocolDidFinishLoading(self)
  }
}

func syncTestAPI() -> (APIClient, URLSession) {
  let configuration = URLSessionConfiguration.ephemeral
  configuration.protocolClasses = [SyncURLProtocol.self]
  let session = URLSession(configuration: configuration)
  return (
    APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.52.2", session: session),
    session
  )
}
