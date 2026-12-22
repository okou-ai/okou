import ChatDomain
import Foundation

/// A form describes the response requested by the server. It conveys no permissions.
public struct ChatElicitation: Equatable, Sendable {
  /// The shared form validator uses finite JavaScript numbers for bounds, defaults and answers.
  typealias Value = ChatJSON<Double>

  // Swift's String equality merges canonical equivalents. The server distinguishes
  // their identifiers and counts their Unicode scalars when validating text edits.
  public enum Input: Equatable, Sendable {
    case string(String)
    case bool(Bool)
    case array([String])

    public static func == (lhs: Self, rhs: Self) -> Bool {
      switch (lhs, rhs) {
      case (.string(let a), .string(let b)): a.utf8.elementsEqual(b.utf8)
      case (.bool(let a), .bool(let b)): a == b
      case (.array(let a), .array(let b)): a.elementsEqual(b) { $0.utf8.elementsEqual($1.utf8) }
      default: false
      }
    }
  }

  public struct Option: Equatable, Identifiable, Sendable {
    public let value: String
    public let label: String
    public var id: Data { Data(value.utf8) }

    public func matches(_ candidate: String) -> Bool {
      value.utf8.elementsEqual(candidate.utf8)
    }

    public static func == (lhs: Self, rhs: Self) -> Bool {
      lhs.matches(rhs.value) && lhs.label == rhs.label
    }
  }

  public enum Format: String, Sendable {
    case email, uri, date
    case dateTime = "date-time"
  }

  public enum Kind: Equatable, Sendable {
    case text(minimum: Int?, maximum: Int, format: Format?)
    case number(integer: Bool, minimum: Double?, maximum: Double?)
    case boolean
    case single([Option])
    case multiple([Option], minimum: Int?, maximum: Int)
  }

  public struct Field: Equatable, Sendable, Identifiable {
    public let id: String
    public let title: String
    public let description: String?
    public let required: Bool
    public let kind: Kind
    let initial: Input?
  }

  public let requestID: String
  public let threadID: String
  public let title: String?
  public let source: String?
  public let message: String
  public let fields: [Field]
  public struct Grant: Encodable, Equatable, Sendable {
    public let slug: String
    public let toolName: String
  }

  public let requiresMemberConfirmation: Bool
  public let grant: Grant?
  public let toolContext: String?
  private let payloadBytes: Data

  // Bind a shared draft to the exact payload. Comparing parsed fields alone would
  // merge distinct wire keys that Swift considers canonically equivalent.
  public static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.requestID == rhs.requestID && lhs.threadID == rhs.threadID
      && lhs.payloadBytes == rhs.payloadBytes
  }

  public var initialValues: [String: Input] {
    fields.reduce(into: [:]) { $0[$1.id] = $1.initial }
  }

  public static func trustedURL(_ value: String, webURL: URL) -> URL? {
    guard value.contains("/elicitation/"),
      let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let scheme = url.scheme?.lowercased(), ["https", "http"].contains(scheme),
      scheme == webURL.scheme?.lowercased(), let host = url.host?.lowercased(),
      host == webURL.host?.lowercased(), url.user == nil, url.password == nil,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false), parts.hasValidFormPort,
      (url.port ?? (scheme == "https" ? 443 : 80))
        == (webURL.port ?? (scheme == "https" ? 443 : 80)),
      url.path(percentEncoded: true).hasPrefix("/elicitation/")
    else { return nil }
    return url
  }

  public init?(value: String, webURL: URL, threadID: String) {
    guard value.utf8.count <= 8192, value == value.formTrimmed,
      !value.utf8.contains(where: { $0 < 32 || $0 == 127 }),
      let url = Self.trustedURL(value, webURL: webURL), url.absoluteString.utf8.count <= 8192,
      url.fragment == nil,
      let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
      items.count == 2,
      let claimed = items.first(where: { $0.name == "threadId" })?.value,
      claimed.lowercased() == threadID.lowercased(), Self.validID(claimed),
      let encoded = items.first(where: { $0.name == "payload" })?.value,
      let data = Self.decode(encoded)
    else { return nil }
    let id = String(url.path(percentEncoded: true).dropFirst("/elicitation/".count))
    guard Self.validID(id), let payload = try? FormPayload(data: data) else { return nil }
    requestID = id.lowercased()
    self.threadID = claimed.lowercased()
    payloadBytes = data
    requiresMemberConfirmation = payload.requiresMemberConfirmation
    grant = payload.grant
    toolContext = nil
    title = payload.title
    source = payload.source
    message = payload.message
    fields = payload.fields
  }

  // Only authenticated responses may supply a member prompt, context or fields.
  init(reference: ChatElicitation, response: Data, payload: [String: Value]) throws {
    let form = try FormPayload(data: response, memberPayload: payload)
    guard reference.requiresMemberConfirmation, form.grant == reference.grant else {
      throw APIClientError.incompatibleData
    }
    requestID = reference.requestID
    threadID = reference.threadID
    requiresMemberConfirmation = true
    grant = form.grant
    toolContext = form.toolContext
    title = form.title
    source = form.source
    message = form.message
    fields = form.fields
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    payloadBytes = try encoder.encode(payload)
  }

  private static func validID(_ id: String) -> Bool {
    guard let uuid = UUID(uuidString: id)?.uuid else { return false }
    return (1...8).contains(uuid.6 >> 4) && uuid.8 >> 6 == 2
      || id == "00000000-0000-0000-0000-000000000000"
      || id.lowercased() == "ffffffff-ffff-ffff-ffff-ffffffffffff"
  }

  private static func decode(_ value: String) -> Data? {
    let base64 = value.replacingOccurrences(of: "-", with: "+")
      .replacingOccurrences(of: "_", with: "/")
    let padded = base64 + String(repeating: "=", count: (4 - base64.utf8.count % 4) % 4)
    guard !value.contains(where: { "+/=".contains($0) }),
      let data = Data(base64Encoded: padded), data.base64EncodedString() == padded,
      String(data: data, encoding: .utf8) != nil
    else { return nil }
    return data
  }
}

extension URLComponents {
  // Foundation reports nil both for a missing port and for one too large to fit in Int.
  var hasValidFormPort: Bool {
    guard let range = rangeOfPort, !range.isEmpty else { return true }
    guard let port else { return false }
    return UInt16(exactly: port) != nil
  }
}

extension String {
  var formTrimmed: String {
    trimmingCharacters(
      in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
  }
}

public enum ChatGmailSendResult: Sendable {
  case updated(ChatMailDraft)
  case approval(ChatGmailApproval)
  case declined
}

public struct ChatGmailAnswer: Encodable, Sendable {
  public let requestId: String
  public let choice: String
}

/// Gmail uses the same Google Workspace single-choice schema on each continuation.
public struct ChatGmailApproval: Equatable, Decodable, Sendable {
  public let requestID: String
  public let message: String
  public let title: String?
  public let description: String?
  public let allow: ChatElicitation.Option
  public let deny: ChatElicitation.Option
  public let persistent: [ChatElicitation.Option]

  public init(from decoder: Decoder) throws {
    struct Envelope: Decodable {
      let requestId: String
      let payload: ChatElicitation.Value
    }
    let envelope = try Envelope(from: decoder)
    let form = try FormPayload(data: JSONEncoder().encode(envelope.payload))
    guard UUID(uuidString: envelope.requestId) != nil, form.source == "gmail",
      let approval = Self(requestID: envelope.requestId, message: form.message, fields: form.fields)
    else { throw APIClientError.incompatibleData }
    self = approval
  }

  init?(requestID: String, message: String, fields: [ChatElicitation.Field]) {
    guard fields.count == 1, let field = fields.first, field.id == "approval_choice",
      case .single(let options) = field.kind,
      let allow = options.first(where: { $0.matches("ALLOW_ONCE") }),
      let deny = options.first(where: { $0.matches("DENY_ONCE") })
    else { return nil }
    let scopes = [
      "ALLOW_RESOURCE_ALWAYS", "ALLOW_TOOL_ALWAYS", "ALLOW_AUDIENCE_ALWAYS", "ALLOW_OWNER_ALWAYS"
    ]
    let persistent = options.filter { option in scopes.contains(where: option.matches) }
    guard options.count == persistent.count + 2 else { return nil }
    self.requestID = requestID
    self.message = message
    title = field.title == field.id ? nil : field.title
    description = field.description
    self.allow = allow
    self.deny = deny
    self.persistent = persistent
  }

  public func answer(_ choice: ChatElicitation.Option) -> ChatGmailAnswer? {
    guard choice == allow || choice == deny || persistent.contains(choice) else { return nil }
    return ChatGmailAnswer(requestId: requestID, choice: choice.value)
  }
}

private enum FormError: Error {
  case invalid
}

private struct FormPayload {
  typealias Option = ChatElicitation.Option
  typealias Field = ChatElicitation.Field
  typealias Object = [String: ChatElicitation.Value]
  let title: String?
  let source: String?
  let message: String
  let fields: [Field]
  let requiresMemberConfirmation: Bool
  let grant: ChatElicitation.Grant?
  let toolContext: String?

  init(data: Data, memberPayload: Object? = nil) throws {
    let names = try Self.propertyNames(in: data, depth: memberPayload == nil ? 3 : 4)
    var payload = try memberPayload ?? JSONDecoder().decode(Object.self, from: data)
    guard payload["v"] == .number(1) else { throw FormError.invalid }
    let reference = memberPayload == nil && payload["confirmation"] != nil
    requiresMemberConfirmation = reference || memberPayload != nil
    grant =
      requiresMemberConfirmation ? try Self.parseGrant(payload.removeValue(forKey: "grant")) : nil
    if memberPayload != nil, let context = payload.removeValue(forKey: "toolContext") {
      guard let text = context.string?.formTrimmed else { throw FormError.invalid }
      toolContext = text.isEmpty ? nil : text
    } else {
      toolContext = nil
    }
    if reference {
      try payload.checkKeys(["v", "confirmation"])
      guard payload["confirmation"] == .string("member") else { throw FormError.invalid }
      title = grant.map { "\($0.slug) · \($0.toolName)" }
      source = nil
      message = ""
      fields = []
      return
    }
    try payload.checkKeys(["v", "title", "source", "message", "requestedSchema"])
    guard let prompt = payload["message"]?.string?.formTrimmed,
      (1...2000).contains(prompt.utf16.count),
      case .object(let schema) = payload["requestedSchema"]
    else { throw FormError.invalid }
    title = try payload.text("title")
    source = try payload.text("source")
    message = prompt
    try schema.checkKeys([
      "type", "properties", "required", "title", "description", "additionalProperties", "$schema"
    ])
    _ = try schema.text("$schema", limit: 256)
    _ = try schema.text("title")
    _ = try schema.text("description", limit: 512)
    if let extra = schema["additionalProperties"], extra != .bool(true), extra != .bool(false) {
      throw FormError.invalid
    }
    let required = try schema["required"]?.strings() ?? []
    guard schema["type"] == .string("object"), case .object(let properties) = schema["properties"],
      names.count <= 16, names.count == properties.count, Set(names) == Set(properties.keys),
      Set(required).count == required.count,
      required.allSatisfy({ key in names.contains { $0.utf8.elementsEqual(key.utf8) } })
    else { throw FormError.invalid }
    fields = try names.map { name in
      guard name.utf16.count <= 64, !name.formTrimmed.isEmpty,
        !["__proto__", "constructor", "prototype"].contains(name),
        case .object(let field) = properties[name]
      else { throw FormError.invalid }
      return try Self.parseField(field, id: name, required: required.contains(name))
    }
  }

  private static func parseGrant(_ value: ChatElicitation.Value?) throws -> ChatElicitation.Grant? {
    guard let value else { return nil }
    guard case .object(let target) = value, target.count == 2,
      let slug = target["slug"]?.string, let tool = target["toolName"]?.string,
      slug.range(of: #"^[a-z0-9][a-z0-9-]{0,63}\z"#, options: .regularExpression) != nil,
      tool.range(of: #"^[A-Za-z0-9_.-]{1,128}\z"#, options: .regularExpression) != nil
    else { throw FormError.invalid }
    return ChatElicitation.Grant(slug: slug, toolName: tool)
  }

  // JSONDecoder loses property order, takes the first duplicate key and accepts trailing
  // commas. Reject ambiguous input before decoding. The tool-form envelope adds one level.
  private static func propertyNames(in data: Data, depth: Int) throws -> [String] {
    var names: [String] = []
    var keys: [Set<String>] = []
    var start: Int?
    var escaped = false
    var key: Range<Int>?
    var afterComma = false
    for (index, byte) in data.enumerated() {
      if let first = start {
        if escaped {
          escaped = false
        } else if byte == UInt8(ascii: "\\") {
          escaped = true
        } else if byte == UInt8(ascii: "\"") {
          start = nil
          key = first..<(index + 1)
        }
        continue
      }
      switch byte {
      case 9, 10, 13, 32: continue
      case UInt8(ascii: "\""): start = index
      case UInt8(ascii: "{"), UInt8(ascii: "["):
        guard keys.count < 10 else { throw FormError.invalid }
        keys.append([])
      case UInt8(ascii: "}"), UInt8(ascii: "]"):
        guard !afterComma, keys.popLast() != nil else { throw FormError.invalid }
      case UInt8(ascii: ":"):
        guard let key, !keys.isEmpty else { throw FormError.invalid }
        let name = try JSONDecoder().decode(String.self, from: data[key])
        guard keys[keys.count - 1].insert(name).inserted else { throw FormError.invalid }
        if keys.count == depth { names.append(name) }
      default: break
      }
      afterComma = byte == UInt8(ascii: ",")
    }
    return names
  }
}

extension FormPayload {
  fileprivate static func parseField(_ field: Object, id: String, required: Bool) throws -> Field {
    let common: Set<String> = ["type", "title", "description", "default"]
    let kind: ChatElicitation.Kind
    let raw = field["default"]
    let initial: ChatElicitation.Input?
    switch field["type"]?.string {
    case "boolean":
      try field.checkKeys(common)
      switch raw {
      case .bool(let flag): initial = .bool(flag)
      case nil: initial = required ? .bool(false) : nil
      default: throw FormError.invalid
      }
      kind = .boolean
    case "integer", "number":
      try field.checkKeys(common.union(["minimum", "maximum"]))
      let lower = try field["minimum"]?.finiteNumber()
      let upper = try field["maximum"]?.finiteNumber()
      let integer = field["type"] == .string("integer")
      if let lower, let upper, lower > upper { throw FormError.invalid }
      if let value = try raw?.finiteNumber() {
        guard !integer || value.rounded() == value,
          value >= lower ?? -.infinity, value <= upper ?? .infinity
        else { throw FormError.invalid }
        initial = .string(ChatElicitation.numberText(value))
      } else {
        initial = nil
      }
      kind = .number(integer: integer, minimum: lower, maximum: upper)
    case "string":
      guard raw == nil || raw?.string != nil else { throw FormError.invalid }
      initial = raw?.string.map(ChatElicitation.Input.string)
      if field["enum"] != nil || field["oneOf"] != nil {
        let options = try options(field, common: common, multiple: false)
        if let value = raw?.string, !options.contains(where: { $0.matches(value) }) {
          throw FormError.invalid
        }
        kind = .single(options)
      } else {
        try field.checkKeys(common.union(["minLength", "maxLength", "format"]))
        let lower = try field["minLength"]?.limit(0...2000)
        let upper = try field["maxLength"]?.limit(1...2000) ?? 2000
        let format = field["format"]?.string.flatMap(ChatElicitation.Format.init(rawValue:))
        guard lower ?? 0 <= upper, field["format"] == nil || format != nil,
          (raw?.string?.unicodeScalars.count ?? 0) <= 2000
        else { throw FormError.invalid }
        kind = .text(minimum: lower, maximum: upper, format: format)
      }
    case "array":
      try field.checkKeys(common.union(["items", "minItems", "maxItems", "uniqueItems"]))
      let lower = try field["minItems"]?.limit(0...32)
      let upper = try field["maxItems"]?.limit(1...32) ?? 32
      guard case .object(let items) = field["items"], lower ?? 0 <= upper,
        field["uniqueItems"] == nil || field["uniqueItems"] == .bool(true),
        items["type"] == .string("string") || (items["type"] == nil && items["anyOf"] != nil)
      else { throw FormError.invalid }
      let options = try options(items, common: ["type"], multiple: true)
      let values = try raw?.strings() ?? []
      guard options.accepts(values) else { throw FormError.invalid }
      initial = .array(values)
      kind = .multiple(options, minimum: lower, maximum: upper)
    default: throw FormError.invalid
    }
    return try Field(
      id: id, title: field.text("title") ?? id, description: field.text("description", limit: 512),
      required: required, kind: kind, initial: initial)
  }

  private static func options(_ object: Object, common: Set<String>, multiple: Bool) throws
    -> [Option]
  {
    let options: [Option]
    if let list = object["enum"] {
      try object.checkKeys(common.union(multiple ? ["enum"] : ["enum", "enumNames"]))
      let values = try list.strings()
      let labels = try object["enumNames"]?.strings()
      guard labels == nil || labels?.count == values.count else { throw FormError.invalid }
      options = try values.enumerated().map { index, value in
        let label = try labels.map { try optionLabel($0[index]) }
        return Option(value: value, label: label ?? value)
      }
    } else {
      let key = multiple ? "anyOf" : "oneOf"
      try object.checkKeys(common.union([key]))
      guard case .array(let items) = object[key] else { throw FormError.invalid }
      options = try items.map { item in
        guard case .object(let option) = item, option.count == 2,
          let value = option["const"]?.string, let title = option["title"]?.string
        else { throw FormError.invalid }
        return try Option(value: value, label: optionLabel(title))
      }
    }
    guard (1...32).contains(options.count), Set(options.map(\.id)).count == options.count,
      options.allSatisfy({ (1...256).contains($0.value.utf16.count) })
    else { throw FormError.invalid }
    return options
  }

  private static func optionLabel(_ text: String) throws -> String {
    let label = text.formTrimmed
    guard (1...128).contains(label.utf16.count) else { throw FormError.invalid }
    return label
  }
}

extension Array where Element == ChatElicitation.Option {
  func accepts(_ values: [String]) -> Bool {
    let selected = Set(values.map { Data($0.utf8) })
    return selected.count == values.count && selected.isSubset(of: map(\.id))
  }
}

extension Dictionary where Key == String, Value == ChatElicitation.Value {
  fileprivate func checkKeys(_ keys: Set<String>) throws {
    guard keys.isSuperset(of: self.keys) else { throw FormError.invalid }
  }

  fileprivate func text(_ key: String, limit: Int = 128) throws -> String? {
    guard let raw = self[key] else { return nil }
    guard let text = raw.string, text.utf16.count <= limit else { throw FormError.invalid }
    return text.formTrimmed.isEmpty ? nil : text.formTrimmed
  }
}

extension ChatElicitation.Value {
  fileprivate func strings() throws -> [String] {
    guard case .array(let items) = self else { throw FormError.invalid }
    return try items.map {
      guard let value = $0.string else { throw FormError.invalid }
      return value
    }
  }

  fileprivate func finiteNumber() throws -> Double {
    guard case .number(let value) = self, value.isFinite else { throw FormError.invalid }
    return value
  }

  fileprivate func limit(_ range: ClosedRange<Int>) throws -> Int {
    guard let value = try Int(exactly: finiteNumber()), range.contains(value) else {
      throw FormError.invalid
    }
    return value
  }
}
