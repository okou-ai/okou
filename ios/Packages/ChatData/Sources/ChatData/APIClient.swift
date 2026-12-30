import Foundation
import OSLog
import Synchronization

public enum APIClientError: LocalizedError, Sendable {
  case http(
    status: Int, message: String, code: String? = nil, retryAfter: TimeInterval? = nil)
  case invalidResponse
  case incompatibleData
  case invalidURL
  case uploadFailed(status: Int, retryAfter: TimeInterval? = nil)
  case downloadFailed(status: Int)

  public var statusCode: Int? {
    if case .http(let status, _, _, _) = self { return status }
    return nil
  }

  public var serverCode: String? {
    if case .http(_, _, let code, _) = self { return code }
    return nil
  }

  public var retryAfter: TimeInterval? {
    if case .http(_, _, _, let delay) = self { return delay }
    if case .uploadFailed(_, let delay) = self { return delay }
    return nil
  }

  public var errorDescription: String? {
    switch self {
    case .http(400, _, "CODEX_UNSUPPORTED_REGION", _):
      String(
        localized: "This subscription is unavailable in your current region.",
        table: "Subscriptions")
    case .http(401, _, _, _): "Your session expired. Sign in again."
    case .http(426, _, _, _): "Update Okou to continue."
    case .http(402, _, "INSUFFICIENT_CREDITS", _):
      String(localized: "Out of credits", table: "RunFailures")
    case .http(402, _, "AUDIO_INPUT_QUOTA_EXCEEDED", _):
      String(localized: "Your voice input limit has been reached.")
    case .http(402, _, "PRO_REQUIRED", _), .http(402, _, "TEAM_REQUIRED", _):
      String(localized: "This action is unavailable on your current plan.")
    case .http(402, _, _, _): String(localized: "Limit reached")
    case .http(403, let message, _, _):
      "\(message) Check your workspace access on the Okou website."
    case .http(429, let message, _, _): "\(message) Wait a moment, then refresh."
    case .http(_, let message, _, _): message
    case .invalidResponse: "The server returned an invalid response. Try refreshing."
    case .incompatibleData:
      "This app could not read the server response. Please try again or use Okou on the web."
    case .invalidURL: "The app's API address is invalid. Check its configuration."
    case .uploadFailed: "File upload failed. Try again."
    case .downloadFailed: "File download failed. Try again."
    }
  }
}

public enum ClientDistribution: String, Sendable, CaseIterable {
  case appStore = "app-store"
  case testFlight = "testflight"
  case unknown
}

public struct APIResponse: Sendable {
  public let data: Data
  public let response: HTTPURLResponse
}

/// Calls the canonical API using a fresh, organization-scoped session token.
/// Requests are never automatically resubmitted by this client.
public struct APIClient: Sendable {
  public let baseURL: URL
  public let member: WorkspaceMemberID?
  private let distribution: @Sendable () async -> ClientDistribution
  private let clientVersion: String
  private let clientSessionId = UUID().uuidString.lowercased()
  private let challenge: (@Sendable () async throws -> Void)?
  private let bearerToken: @Sendable () async throws -> String
  private let session: URLSession

  public init(
    baseURL: URL,
    clientVersion: String,
    session: URLSession = .shared,
    member: WorkspaceMemberID? = nil,
    distribution: @escaping @Sendable () async -> ClientDistribution = { .unknown },
    reverify: (@Sendable () async throws -> Void)? = nil,
    bearerToken: @escaping @Sendable () async throws -> String
  ) {
    self.baseURL = baseURL
    self.member = member
    self.clientVersion = clientVersion
    self.distribution = distribution
    self.session = session
    self.challenge = reverify
    self.bearerToken = bearerToken
  }

  private struct VerificationPolicy: Decodable, Sendable {
    let required: Bool
  }

  func reverify() async throws {
    guard let challenge else { return }
    let policy: VerificationPolicy = try await request("/api/org/reverification")
    try Task.checkCancellation()
    if policy.required { try await challenge() }
  }

  public func request<Response: Decodable & Sendable>(
    _ path: String,
    method: String = "GET",
    query: [URLQueryItem] = [],
    body: Data? = nil,
    headers: [String: String] = [:],
    as type: Response.Type = Response.self
  ) async throws -> Response {
    let result = try await data(path, method: method, query: query, body: body, headers: headers)
    do {
      return try Self.decoder().decode(type, from: result.data)
    } catch let error as DecodingError {
      let field: String
      switch error {
      case .keyNotFound(let key, let context):
        field =
          "missing field " + (context.codingPath + [key]).map(\.stringValue).joined(separator: ".")
      case .typeMismatch(let type, let context):
        field =
          "expected \(type) at " + context.codingPath.map(\.stringValue).joined(separator: ".")
      case .valueNotFound(let type, let context):
        field = "null \(type) at " + context.codingPath.map(\.stringValue).joined(separator: ".")
      case .dataCorrupted(let context):
        field = "invalid value at " + context.codingPath.map(\.stringValue).joined(separator: ".")
      @unknown default:
        field = "unknown decoding failure"
      }
      Logger(subsystem: "ai.okou.ios", category: "API")
        .error(
          "event=api.response.decode.failed path=\(path, privacy: .private) field=\(field, privacy: .private) error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code)"
        )
      throw APIClientError.incompatibleData
    } catch {
      throw APIClientError.incompatibleData
    }
  }

  @discardableResult
  public func data(
    _ path: String,
    method: String = "GET",
    query: [URLQueryItem] = [],
    body: Data? = nil,
    headers: [String: String] = [:]
  ) async throws -> APIResponse {
    let request = try await makeRequest(
      path, method: method, query: query, body: body, headers: headers)
    return try await execute(request)
  }

  /// Streams newline-delimited JSON items as each line arrives from an authenticated API endpoint.
  public func streamNDJSON<Item: Decodable & Sendable>(
    _ path: String,
    headers: [String: String] = [:],
    as type: Item.Type = Item.self,
    onItem: @Sendable (Item) async throws -> Void
  ) async throws {
    var streamHeaders = headers
    if streamHeaders["Accept"] == nil {
      streamHeaders["Accept"] = "application/x-ndjson"
    }
    let request = try await makeRequest(
      path, method: "GET", query: [], body: nil, headers: streamHeaders)
    try Task.checkCancellation()
    let (bytes, response) = try await session.bytes(for: request)
    try Task.checkCancellation()
    guard let response = response as? HTTPURLResponse else { throw APIClientError.invalidResponse }
    guard (200..<300).contains(response.statusCode) else {
      var errorData = Data()
      for try await byte in bytes {
        try Task.checkCancellation()
        if errorData.count >= 65_536 { break }
        errorData.append(byte)
      }
      throw Self.httpError(response: response, data: errorData)
    }
    let decoder = Self.decoder()
    for try await line in bytes.lines {
      try Task.checkCancellation()
      guard !line.isEmpty else { continue }
      let item: Item
      do {
        item = try decoder.decode(type, from: Data(line.utf8))
      } catch {
        throw APIClientError.incompatibleData
      }
      try await onItem(item)
    }
  }

  private func makeRequest(
    _ path: String,
    method: String,
    query: [URLQueryItem],
    body: Data?,
    headers: [String: String]
  ) async throws -> URLRequest {
    guard path.hasPrefix("/api/"),
      var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
    else { throw APIClientError.invalidURL }
    components.path = path
    components.queryItems = query.isEmpty ? nil : query
    // URLSearchParams on the API interprets a literal "+" as a space.
    components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(
      of: "+", with: "%2B")
    guard let url = components.url else { throw APIClientError.invalidURL }
    let token = try await bearerToken()
    try Task.checkCancellation()
    guard !token.isEmpty else {
      throw APIClientError.http(status: 401, message: "Sign in to continue.")
    }
    var request = URLRequest(url: url)
    request.httpMethod = method
    request.httpBody = body
    request.cachePolicy = .reloadIgnoringLocalCacheData
    request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    request.setValue(UUID().uuidString, forHTTPHeaderField: "X-Client-Request-Id")
    if body != nil { request.setValue("application/json", forHTTPHeaderField: "Content-Type") }
    // Case-sensitive wire value; the API keys the iOS compatibility floor on it.
    request.setValue("iOS", forHTTPHeaderField: "X-Client-Type")
    request.setValue(clientVersion, forHTTPHeaderField: "X-Client-Version")
    request.setValue(clientSessionId, forHTTPHeaderField: "X-Client-Session-Id")
    for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
    let channel = await distribution()
    try Task.checkCancellation()
    request.setValue(channel.rawValue, forHTTPHeaderField: "X-Client-Distribution")
    return request
  }

  /// Snapshot URLs are signed separately. Never forward the user's bearer token or client headers.
  public func downloadSnapshot(_ url: URL) async throws -> Data {
    guard
      url.scheme == "https"
        || (url.scheme == "http" && ["localhost", "127.0.0.1", "::1"].contains(url.host ?? ""))
    else {
      throw APIClientError.invalidURL
    }
    var request = URLRequest(url: url)
    request.cachePolicy = .reloadIgnoringLocalCacheData
    return try await execute(request).data
  }

  private static func retryDelay(_ value: String?) -> TimeInterval? {
    guard let value else { return nil }
    if let seconds = TimeInterval(value), seconds.isFinite { return max(0, seconds) }
    let formatter = DateFormatter()
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.timeZone = TimeZone(secondsFromGMT: 0)
    formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
    return formatter.date(from: value).map { max(0, $0.timeIntervalSinceNow) }
  }

  private static func httpError(response: HTTPURLResponse, data: Data) -> APIClientError {
    let serverError = try? Self.decoder().decode(ErrorEnvelope.self, from: data)
    return APIClientError.http(
      status: response.statusCode,
      message: serverError?.error.message
        ?? HTTPURLResponse.localizedString(forStatusCode: response.statusCode),
      code: serverError?.error.code,
      retryAfter: Self.retryDelay(response.value(forHTTPHeaderField: "Retry-After"))
    )
  }

  private func execute(_ request: URLRequest) async throws -> APIResponse {
    try Task.checkCancellation()
    let (data, response) = try await session.data(for: request)
    try Task.checkCancellation()
    guard let response = response as? HTTPURLResponse else { throw APIClientError.invalidResponse }
    guard (200..<300).contains(response.statusCode) else {
      throw Self.httpError(response: response, data: data)
    }
    return APIResponse(data: data, response: response)
  }

  /// Signed storage requests carry only upload headers, never API credentials or client identity.
  func uploadAttachmentBytes(
    _ data: Data, to url: URL, headers: [String: String],
    progress: @escaping @Sendable (Double) -> Void
  ) async throws {
    guard
      url.scheme == "https"
        || (url.scheme == "http" && ["localhost", "127.0.0.1", "::1"].contains(url.host ?? ""))
    else { throw APIClientError.invalidURL }
    try Task.checkCancellation()
    var request = URLRequest(url: url)
    request.httpMethod = "PUT"
    request.cachePolicy = .reloadIgnoringLocalCacheData
    for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
    let (_, response) = try await session.upload(
      for: request, from: data, delegate: AttachmentUploadProgress(progress: progress))
    try Task.checkCancellation()
    guard let response = response as? HTTPURLResponse else { throw APIClientError.invalidResponse }
    guard (200..<300).contains(response.statusCode) else {
      throw APIClientError.uploadFailed(
        status: response.statusCode,
        retryAfter: Self.retryDelay(response.value(forHTTPHeaderField: "Retry-After")))
    }
    progress(1)
  }

  func downloadAttachmentBytes(_ url: URL, maximumSize: Int) async throws -> URL {
    guard Self.isStorageURL(url) else { throw APIClientError.invalidURL }
    var request = URLRequest(url: url)
    request.cachePolicy = .reloadIgnoringLocalCacheData
    request.httpShouldHandleCookies = false
    let delegate = AttachmentDownloadDelegate(maximumSize: maximumSize)
    let file: URL
    let response: URLResponse
    do {
      (file, response) = try await session.download(for: request, delegate: delegate)
    } catch {
      // URLSession reports the delegate's size cutoff as cancellation.
      try Task.checkCancellation()
      guard delegate.exceededSizeLimit.withLock({ $0 }) else { throw error }
      throw URLError(.dataLengthExceedsMaximum)
    }
    do {
      try Task.checkCancellation()
      guard let response = response as? HTTPURLResponse else {
        throw APIClientError.invalidResponse
      }
      guard (200..<300).contains(response.statusCode) else {
        throw APIClientError.downloadFailed(status: response.statusCode)
      }
      let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize
      guard let size, size <= maximumSize else { throw URLError(.dataLengthExceedsMaximum) }
      return file
    } catch {
      try? FileManager.default.removeItem(at: file)
      throw error
    }
  }

  fileprivate static func isStorageURL(_ url: URL) -> Bool {
    url.scheme == "https"
      || (url.scheme == "http" && ["localhost", "127.0.0.1", "::1"].contains(url.host ?? ""))
  }

  public static func decoder() -> JSONDecoder {
    let decoder = JSONDecoder()
    let fractionalStyle = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
    let wholeStyle = Date.ISO8601FormatStyle(includingFractionalSeconds: false)
    let formatters = Mutex<(ISO8601DateFormatter, ISO8601DateFormatter)?>(nil)
    decoder.dateDecodingStrategy = .custom { decoder in
      let value = try decoder.singleValueContainer().decode(String.self)
      let style = value.contains(".") ? fractionalStyle : wholeStyle
      if value.hasSuffix("Z"), let date = try? style.parse(value) {
        return date
      }
      // The list snapshot SQL serializes UTC timestamp-without-timezone columns directly.
      if value.range(
        of: #"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,6})?$"#,
        options: .regularExpression
      ) != nil,
        let date = try? style.parse(value + "Z")
      {
        return date
      }
      // Preserve other supported timezone spellings without initializing ICU for
      // the common UTC formats. The decoding closure can run concurrently.
      if let date = formatters.withLock({ parsers in
        if parsers == nil {
          let fractional = ISO8601DateFormatter()
          fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
          parsers = (fractional, ISO8601DateFormatter())
        }
        return parsers?.0.date(from: value) ?? parsers?.1.date(from: value)
      }) {
        return date
      }
      throw DecodingError.dataCorrupted(
        .init(codingPath: decoder.codingPath, debugDescription: "Invalid API timestamp"))
    }
    return decoder
  }

  private struct ErrorEnvelope: Decodable {
    let error: Detail
    struct Detail: Decodable {
      let message: String
      let code: String?
    }
  }
}

private final class AttachmentUploadProgress: NSObject, URLSessionTaskDelegate, Sendable {
  let progress: @Sendable (Double) -> Void

  init(progress: @escaping @Sendable (Double) -> Void) { self.progress = progress }

  func urlSession(
    _ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
    totalBytesSent: Int64, totalBytesExpectedToSend: Int64
  ) {
    guard totalBytesExpectedToSend > 0 else { return }
    progress(min(1, Double(totalBytesSent) / Double(totalBytesExpectedToSend)))
  }
}

private final class AttachmentDownloadDelegate: NSObject, URLSessionDownloadDelegate, Sendable {
  let maximumSize: Int
  let exceededSizeLimit = Mutex(false)
  init(maximumSize: Int) { self.maximumSize = maximumSize }

  func urlSession(
    _ session: URLSession, downloadTask: URLSessionDownloadTask,
    didFinishDownloadingTo location: URL
  ) {}

  func urlSession(
    _ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64
  ) {
    if totalBytesWritten > maximumSize || totalBytesExpectedToWrite > maximumSize {
      exceededSizeLimit.withLock { $0 = true }
      downloadTask.cancel()
    }
  }

  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest
  ) async -> URLRequest? {
    guard let url = request.url, APIClient.isStorageURL(url) else { return nil }
    var redirected = URLRequest(url: url)
    redirected.cachePolicy = .reloadIgnoringLocalCacheData
    redirected.httpShouldHandleCookies = false
    return redirected
  }
}
