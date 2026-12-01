import ChatDomain
import Foundation

/// A trusted Browser input request link (`/browser/actions/<token>?threadId=...&callbackPrompt=...`).
public struct ChatBrowserUserActionLink: Hashable, Sendable {
  public static let maxCallbackPromptLength = 200
  public static let maxValueLength = 4096

  public let requestToken: String
  public let threadID: String
  public let callbackPrompt: String
  public let originalURL: URL

  public static func parse(_ value: String, webURL: URL, threadID: String) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      let origin = URLComponents(url: webURL, resolvingAgainstBaseURL: false),
      ["http", "https"].contains(parts.scheme?.lowercased() ?? ""),
      parts.scheme?.lowercased() == origin.scheme?.lowercased(),
      parts.host?.lowercased() == origin.host?.lowercased(),
      (parts.port ?? (parts.scheme == "https" ? 443 : 80))
        == (origin.port ?? (origin.scheme == "https" ? 443 : 80)),
      parts.user == nil, parts.password == nil, parts.fragment == nil,
      let expectedThread = UUID(uuidString: threadID)
    else { return nil }
    let path = parts.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: false)
    guard path.count == 4, path[1] == "browser", path[2] == "actions" else { return nil }
    let token = String(path[3])
    guard isValidToken(token) else { return nil }
    let items = parts.percentEncodedQueryItems ?? []
    let expectedKeys: Set<String> = ["threadId", "callbackPrompt"]
    guard items.count == 2, items.allSatisfy({ expectedKeys.contains($0.name) }) else {
      return nil
    }
    let queryThread =
      items.first(where: { $0.name == "threadId" })?.value?
      .replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? ""
    let callbackPrompt =
      items.first(where: { $0.name == "callbackPrompt" })?.value?
      .replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? ""
    guard let parsedThread = UUID(uuidString: queryThread),
      parsedThread.uuidString.lowercased() == expectedThread.uuidString.lowercased(),
      !callbackPrompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
      callbackPrompt.count <= maxCallbackPromptLength
    else { return nil }
    return Self(
      requestToken: token, threadID: expectedThread.uuidString.lowercased(),
      callbackPrompt: callbackPrompt, originalURL: url)
  }

  private static func isValidToken(_ token: String) -> Bool {
    let prefix = "vm0_browser_user_action_"
    guard token.hasPrefix(prefix) else { return false }
    let suffix = token.dropFirst(prefix.count)
    guard suffix.count == 43 else { return false }
    return suffix.allSatisfy { char in
      char.isASCII && (char.isLetter || char.isNumber || char == "_" || char == "-")
    }
  }
}

public struct ChatBrowserUserAction: Decodable, Equatable, Sendable {
  public enum State: String, Decodable, Sendable {
    case pending, applying, succeeded, cancelled, stale, uncertain
  }

  public enum FieldKind: String, Decodable, Sendable {
    case text, username, password
    case oneTimeCode = "one_time_code"
    case number, range, color
    case dateTime = "date_time"
    case select, checkbox, radio, file
  }

  public struct CallbackPair: Decodable, Equatable, Sendable {
    public let clientEventId: String
    public let chatThreadSortEventId: String
  }

  public struct CallbackIDs: Decodable, Equatable, Sendable {
    public let success: CallbackPair
    public let cancellation: CallbackPair
  }

  public struct SelectOption: Decodable, Equatable, Sendable, Identifiable {
    public let index: Int
    public let label: String
    public let disabled: Bool
    public let selected: Bool
    public let empty: Bool
    public var id: Int { index }
  }

  public struct RadioOption: Decodable, Equatable, Sendable, Identifiable {
    public let index: Int
    public let label: String
    public let disabled: Bool
    public let selected: Bool
    public var id: Int { index }
  }

  public struct Control: Decodable, Equatable, Sendable {
    public let tagName: String
    public let inputType: String
    public let siteRequired: Bool?
    public let checked: Bool?
    public let radioGroupFingerprint: String?
    public let radioOptions: [RadioOption]?
    public let multiple: Bool?
    public let optionSetFingerprint: String?
    public let options: [SelectOption]?
    public let minLength: Int?
    public let maxLength: Int?
    public let rangeValue: String?
    public let colorValue: String?
    public let min: String?
    public let max: String?
    public let step: String?
  }

  public struct Field: Decodable, Equatable, Sendable, Identifiable {
    public let key: String
    public let label: String
    public let description: String?
    public let fieldKind: FieldKind
    public let required: Bool
    public let control: Control
    public var id: String { key }
  }

  public let requestToken: String
  public let state: State
  public let completedAt: Date?
  public let threadId: String
  public let callbackIds: CallbackIDs
  public let callbackDelivered: Bool?
  public let kind: String
  public let title: String?
  public let reason: String?
  public let siteOrigin: URL
  public let fields: [Field]
}

public enum ChatBrowserUserActionLookup: Equatable, Sendable {
  case action(ChatBrowserUserAction)
  case expired
  case unavailable
}

public enum ChatBrowserUserActionSubmission: Encodable, Equatable, Sendable {
  case scalar(key: String, value: String)
  case select(key: String, optionIndexes: [Int], optionSetFingerprint: String)
  case checkbox(key: String, checked: Bool, observedChecked: Bool)
  case radio(
    key: String, memberIndex: Int, observedSelectedIndex: Int, groupFingerprint: String)
  case range(
    key: String, observedValue: String, observedMin: String?, observedMax: String?,
    observedStep: String?, value: String)
  case color(key: String, observedColor: String, value: String)

  private enum CodingKeys: String, CodingKey {
    case key, value, optionIndexes, optionSetFingerprint, checked, observedChecked
    case memberIndex, observedSelectedIndex, groupFingerprint
    case observedValue, observedMin, observedMax, observedStep, observedColor
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    switch self {
    case .scalar(let key, let value):
      try container.encode(key, forKey: .key)
      try container.encode(value, forKey: .value)
    case .select(let key, let optionIndexes, let fingerprint):
      try container.encode(key, forKey: .key)
      try container.encode(optionIndexes, forKey: .optionIndexes)
      try container.encode(fingerprint, forKey: .optionSetFingerprint)
    case .checkbox(let key, let checked, let observed):
      try container.encode(key, forKey: .key)
      try container.encode(checked, forKey: .checked)
      try container.encode(observed, forKey: .observedChecked)
    case .radio(let key, let memberIndex, let observedSelected, let fingerprint):
      try container.encode(key, forKey: .key)
      try container.encode(memberIndex, forKey: .memberIndex)
      try container.encode(observedSelected, forKey: .observedSelectedIndex)
      try container.encode(fingerprint, forKey: .groupFingerprint)
    case .range(let key, let observed, let min, let max, let step, let value):
      try container.encode(key, forKey: .key)
      try container.encode(observed, forKey: .observedValue)
      try container.encodeIfPresent(min, forKey: .observedMin)
      try container.encodeIfPresent(max, forKey: .observedMax)
      try container.encodeIfPresent(step, forKey: .observedStep)
      try container.encode(value, forKey: .value)
    case .color(let key, let observed, let value):
      try container.encode(key, forKey: .key)
      try container.encode(observed, forKey: .observedColor)
      try container.encode(value, forKey: .value)
    }
  }
}

extension APIClient {
  public func browserUserAction(_ link: ChatBrowserUserActionLink) async throws
    -> ChatBrowserUserActionLookup
  {
    do {
      let action: ChatBrowserUserAction = try await request(
        "/api/browser/user-actions/\(link.requestToken)")
      guard matches(action, link: link) else { return .unavailable }
      return .action(action)
    } catch let error as APIClientError {
      if error.statusCode == 410 { return .expired }
      if [403, 404, 409].contains(error.statusCode) { return .unavailable }
      throw error
    }
  }

  public func preflightBrowserUserAction(_ link: ChatBrowserUserActionLink) async throws
    -> ChatBrowserUserAction?
  {
    do {
      let action: ChatBrowserUserAction = try await request(
        "/api/browser/user-actions/\(link.requestToken)/preflight", method: "POST",
        body: Data("{}".utf8))
      guard matches(action, link: link), action.kind == "input", action.state == .pending else {
        return nil
      }
      return action
    } catch let error as APIClientError {
      if [403, 404, 409, 410, 502, 503].contains(error.statusCode) { return nil }
      throw error
    }
  }

  public func applyBrowserUserAction(
    _ link: ChatBrowserUserActionLink, values: [ChatBrowserUserActionSubmission]
  ) async throws -> ChatBrowserUserAction {
    struct Payload: Encodable { let values: [ChatBrowserUserActionSubmission] }
    let body = try JSONEncoder().encode(Payload(values: values))
    let action: ChatBrowserUserAction = try await request(
      "/api/browser/user-actions/\(link.requestToken)/apply", method: "POST", body: body)
    guard matches(action, link: link) else {
      throw ChatError.invalidContract("This browser request belongs to a different chat.")
    }
    return action
  }

  public func cancelBrowserUserAction(_ link: ChatBrowserUserActionLink) async throws
    -> ChatBrowserUserAction
  {
    let action: ChatBrowserUserAction = try await request(
      "/api/browser/user-actions/\(link.requestToken)/cancel", method: "POST",
      body: Data("{}".utf8))
    guard matches(action, link: link) else {
      throw ChatError.invalidContract("This browser request belongs to a different chat.")
    }
    return action
  }

  private func matches(_ action: ChatBrowserUserAction, link: ChatBrowserUserActionLink) -> Bool {
    action.requestToken == link.requestToken && action.threadId.lowercased() == link.threadID
  }
}
