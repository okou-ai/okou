import Foundation

private struct FixtureOperation: Decodable, Sendable {
  let method: String
  let path: String
  let pathParams: Int?
  let query: Int?
  let body: Int?
  let binary: Bool?

  func validateURL(_ url: URL, parts: [Substring], rules: [FixtureRequestRule]) throws {
    if let pathParams {
      var fields: [String: String] = [:]
      for (template, actual) in zip(path.split(separator: "/"), parts) where template.first == ":" {
        guard let value = actual.removingPercentEncoding else { throw URLError(.unsupportedURL) }
        fields[String(template.dropFirst())] = value
      }
      guard rules[pathParams].matches(fields, rules: rules, urlFields: true) else {
        throw URLError(.unsupportedURL)
      }
    }
    var fields: [String: String] = [:]
    for item in URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? [] {
      guard let value = item.value, fields.updateValue(value, forKey: item.name) == nil
      else { throw URLError(.unsupportedURL) }
    }
    guard query.map({ rules[$0].matches(fields, rules: rules, urlFields: true) }) ?? fields.isEmpty
    else { throw URLError(.unsupportedURL) }
  }

  func validateBody(of request: URLRequest, rules: [FixtureRequestRule]) throws -> URLRequest {
    if binary == true {
      guard path == "/api/voice-io/transcribe/segment" else { throw URLError(.unsupportedURL) }
      var buffered = request
      buffered.httpBody = chatRequestBody(request)
      _ = try FixtureVoiceSegment(buffered)
      return buffered
    }
    let hasBody = request.httpBody != nil || request.httpBodyStream != nil
    let data = hasBody ? chatRequestBody(request) : Data()
    if let body {
      let value: Any
      if data.isEmpty {
        value = [String: Any]()
      } else {
        guard let json = try? JSONSerialization.jsonObject(with: data, options: .fragmentsAllowed)
        else { throw URLError(.unsupportedURL) }
        value = json
      }
      guard rules[body].matches(value, rules: rules) else { throw URLError(.unsupportedURL) }
      if let fields = value as? [String: Any],
        !FixtureBodyFields.accepts(fields, method: method, path: path)
      {
        throw URLError(.unsupportedURL)
      }
    } else if !data.isEmpty {
      throw URLError(.unsupportedURL)
    }
    guard request.httpBodyStream != nil else { return request }
    // A successful handler must receive the same bytes from a one-shot URLProtocol body stream.
    var buffered = request
    buffered.httpBody = data
    return buffered
  }
}

private struct FixtureRouteRegistry: Sendable {
  private struct RouteGroup: Decodable {
    let operations: [FixtureOperation]
    let rules: [FixtureRequestRule]

    var routes: [Route] {
      let byPattern = Dictionary(grouping: operations) { operation in
        operation.path.split(separator: "/").map { $0.first == ":" ? ":" : $0 }
      }
      return byPattern.map { parts, operations in
        Route(
          parts: parts, literals: parts.filter { $0 != ":" }.count, operations: operations,
          rules: rules)
      }
    }
  }

  private struct Route: Sendable {
    let parts: [Substring]
    let literals: Int
    let operations: [FixtureOperation]
    let rules: [FixtureRequestRule]

    func matches(_ actual: [Substring]) -> Bool {
      parts.count == actual.count
        && zip(parts, actual).allSatisfy { $0 == $1 || ($0 == ":" && !$1.isEmpty) }
    }
  }

  static let shared = FixtureRouteRegistry()
  private let routesByRoot: [Substring: [Route]]

  private init() {
    let url = Bundle.module.url(forResource: "ApiFixtureRoutes", withExtension: "json")!
    let groups = try! JSONDecoder().decode([RouteGroup].self, from: Data(contentsOf: url))
    // A literal route such as /projects/events takes precedence over /projects/:id.
    let sorted = groups.flatMap(\.routes).sorted { $0.literals > $1.literals }
    routesByRoot = Dictionary(grouping: sorted) { $0.parts[1] }
  }

  func match(
    method: String?, parts: [Substring]
  ) throws -> (FixtureOperation, [FixtureRequestRule]) {
    guard parts.count >= 2,
      let route = routesByRoot[parts[1]]?.first(where: { $0.matches(parts) }),
      let operation = route.operations.first(where: { $0.method == method })
    else { throw URLError(.unsupportedURL) }
    return (operation, route.rules)
  }
}

/// Validate the registered API request before a test scenario observes it or changes state.
public func validatedFixtureAPIRequest(_ request: URLRequest) throws -> URLRequest {
  guard let original = request.url else { throw URLError(.unsupportedURL) }
  let path = original.path(percentEncoded: true)
  guard path.hasPrefix("/api/") else { return request }
  var request = request
  var partsURL = URLComponents(url: original, resolvingAgainstBaseURL: false)
  if let encoded = partsURL?.percentEncodedQuery, encoded.contains("+") {
    // The service reads form-style query parameters. Preserve an explicitly encoded plus sign.
    partsURL?.percentEncodedQuery = encoded.replacingOccurrences(of: "+", with: "%20")
    request.url = partsURL?.url
  }
  guard let url = request.url else { throw URLError(.unsupportedURL) }
  let parts = path.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
  let (operation, rules) = try FixtureRouteRegistry.shared.match(
    method: request.httpMethod, parts: parts)
  try operation.validateURL(url, parts: parts, rules: rules)
  switch operation.path {
  case "/api/chat-threads/events", "/api/projects/events":
    _ = try listEventsCursor(request, path: operation.path)
  case "/api/chat-threads/:threadId/event-rows":
    _ = try ChatEventRowsCursor(request, threadID: String(parts[2]))
  default: break
  }
  return try operation.validateBody(of: request, rules: rules)
}
