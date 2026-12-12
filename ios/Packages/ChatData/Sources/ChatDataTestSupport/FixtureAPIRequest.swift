import Foundation

/// The API registry supplies the method and wire fields. Each fixture owns the values in its scenario.
private struct FixtureOperation: Decodable, Sendable {
  struct Shape: Decodable, Sendable {
    var kind: String?
    var required: Set<String>?
    var optional: Set<String>?
    var values: [String: Set<String>]?

    func matches(_ value: Any) -> Bool {
      if kind == "array" { return value is [Any] }
      guard let fields = value as? [String: Any] else { return false }
      let keys = Set(fields.keys)
      let required = required ?? []
      return required.isSubset(of: keys) && keys.isSubset(of: required.union(optional ?? []))
        && (values ?? [:]).allSatisfy { name, allowed in
          guard let field = fields[name] else { return true }
          return (field as? String).map(allowed.contains) == true
        }
    }
  }

  let method: String
  let path: String
  let query: [Shape]?
  let body: [Shape]?

  /// Match literal routes before parameter routes (e.g. GET /projects/events vs PATCH /projects/:id).
  private struct Route: Sendable {
    let parts: [Substring]
    let literals: Int
    let operations: [FixtureOperation]

    func matches(_ actual: [Substring]) -> Bool {
      parts.count == actual.count
        && zip(parts, actual).allSatisfy {
          $0 == $1 || ($0.first == ":" && !$1.isEmpty)
        }
    }
  }

  private static let routesByRoot: [Substring: [Route]] = {
    let url = Bundle.module.url(forResource: "ApiFixtureRoutes", withExtension: "json")!
    let operations = try! JSONDecoder().decode([Self].self, from: Data(contentsOf: url))
    let byPattern = Dictionary(grouping: operations) { operation in
      operation.path.split(separator: "/").map { $0.first == ":" ? ":" : $0 }
    }
    let routes = byPattern.map { parts, operations in
      Route(parts: parts, literals: parts.filter { $0 != ":" }.count, operations: operations)
    }.sorted { $0.literals > $1.literals }
    return Dictionary(grouping: routes) { $0.parts[1] }
  }()

  static func match(method: String?, parts: [Substring]) throws -> Self {
    guard parts.count >= 2,
      let route = routesByRoot[parts[1]]?.first(where: { $0.matches(parts) }),
      let operation = route.operations.first(where: { $0.method == method })
    else { throw URLError(.unsupportedURL) }
    return operation
  }

  func validateQuery(_ items: [URLQueryItem]) throws {
    var fields: [String: String] = [:]
    for item in items {
      guard let value = item.value, fields.updateValue(value, forKey: item.name) == nil
      else { throw URLError(.unsupportedURL) }
    }
    let matches = query?.contains { $0.matches(fields) } ?? fields.isEmpty
    guard matches else { throw URLError(.unsupportedURL) }
  }

  func validateBody(of request: URLRequest) throws -> URLRequest {
    if body?.first?.kind == "binary" { return request }
    let hasBody = request.httpBody != nil || request.httpBodyStream != nil
    let data = hasBody ? chatRequestBody(request) : Data()
    if let body {
      let value: Any
      if data.isEmpty {
        value = [String: Any]()
      } else {
        guard let json = try? JSONSerialization.jsonObject(with: data) else {
          throw URLError(.unsupportedURL)
        }
        value = json
      }
      guard body.contains(where: { $0.matches(value) }) else { throw URLError(.unsupportedURL) }
    } else if !data.isEmpty {
      throw URLError(.unsupportedURL)
    }
    guard request.httpBodyStream != nil else { return request }
    // URLProtocol may deliver a one-shot body stream. A valid handler must see those same bytes.
    var buffered = request
    buffered.httpBody = data
    return buffered
  }
}

/// Check every registered iOS API operation before any scenario can observe or mutate state.
/// Signed downloads and other external fixture resources are routed by their own handlers.
public func validatedFixtureAPIRequest(_ request: URLRequest) throws -> URLRequest {
  guard let url = request.url else { throw URLError(.unsupportedURL) }
  let path = url.path(percentEncoded: true)
  guard path.hasPrefix("/api/") else { return request }
  let parts = path.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
  let operation = try FixtureOperation.match(method: request.httpMethod, parts: parts)
  let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
  try operation.validateQuery(items)
  switch operation.path {
  case "/api/chat-threads/events", "/api/projects/events":
    _ = try listEventsCursor(request, path: operation.path)
  case "/api/chat-threads/:threadId/event-rows":
    _ = try ChatEventRowsCursor(request, threadID: String(parts[2]))
  default: break
  }
  return try operation.validateBody(of: request)
}
