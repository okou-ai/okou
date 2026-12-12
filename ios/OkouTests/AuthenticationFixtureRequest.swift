import ChatDataTestSupport
import Foundation

/// The Clerk SDK sends these operations to the loopback identity fixture.
enum AuthenticationFixtureRequest {
  case environment, client, signIn, nativeAuth, invitations, acceptInvitation, createWorkspace
  case memberships(offset: Int, limit: Int)
  case activate(workspace: String?)
  case signOut, token

  init(_ request: URLRequest, sessionID: String, workspaces: [String]) throws {
    guard let url = request.url else { throw URLError(.unsupportedURL) }
    let session = "/v1/client/sessions/" + sessionID
    let path = url.path
    let query = try Self.fields(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
    switch (request.httpMethod, path) {
    case ("GET", "/v1/environment"): self = .environment
    case ("GET", "/v1/client"): self = .client
    case ("POST", "/v1/client/sign_ins"):
      guard try Self.form(request)["identifier"]?.isEmpty == false else {
        throw URLError(.unsupportedURL)
      }
      self = .signIn
    case ("POST", "/v1/client/sign_ins/sia_native_auth/prepare_first_factor"),
      ("POST", "/v1/client/sign_ins/sia_native_auth/attempt_first_factor"),
      ("POST", "/v1/client/sign_ups"), ("PATCH", "/v1/client/sign_ups/sua_native_auth"),
      ("POST", "/v1/client/sign_ups/sua_native_auth/prepare_verification"):
      self = .nativeAuth
    case ("GET", "/v1/me/organization_invitations"): self = .invitations
    case ("POST", "/v1/me/organization_invitations/1/accept"): self = .acceptInvitation
    case ("POST", "/v1/organizations"):
      guard
        try Self.form(request)["name"]?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
          == false
      else { throw URLError(.unsupportedURL) }
      self = .createWorkspace
    case ("GET", "/v1/me/organization_memberships"):
      guard let offset = query["offset"].flatMap(Int.init), offset >= 0,
        let limit = query["limit"].flatMap(Int.init), limit > 0
      else { throw URLError(.unsupportedURL) }
      self = .memberships(offset: offset, limit: limit)
    case ("POST", session + "/touch"):
      let form = try Self.form(request)
      guard form["intent"] == "select_org", let workspace = form["active_organization_id"],
        workspace.isEmpty || workspaces.contains(workspace)
      else { throw URLError(.unsupportedURL) }
      self = .activate(workspace: workspace.isEmpty ? nil : workspace)
    case ("POST", session + "/remove"), ("DELETE", "/v1/client/sessions"): self = .signOut
    case ("POST", session + "/tokens"): self = .token
    default: throw URLError(.unsupportedURL)
    }
  }

  static func form(_ request: URLRequest) throws -> [String: String] {
    let data = chatRequestBody(request)
    if let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
      return json.mapValues { value in
        if let boolean = value as? Bool { return boolean ? "true" : "false" }
        return String(describing: value)
      }
    }
    guard let encoded = String(data: data, encoding: .utf8),
      let components = URLComponents(
        string: "?" + encoded.replacingOccurrences(of: "+", with: "%20"))
    else { throw URLError(.unsupportedURL) }
    return try fields(components.queryItems)
  }

  private static func fields(_ items: [URLQueryItem]?) throws -> [String: String] {
    var result: [String: String] = [:]
    for item in items ?? [] {
      guard let value = item.value, result.updateValue(value, forKey: item.name) == nil
      else { throw URLError(.unsupportedURL) }
    }
    return result
  }
}
