import ChatDomain
import Foundation

extension ChatElicitation {
  public enum Action: String, Sendable {
    case accept, decline, cancel
  }

  public enum Issue: Error, Equatable, Sendable {
    case required, invalid, integer, number
    case format(Format)
    case minimum(Double)
    case maximum(Double)
    case tooShort(Int)
    case tooLong(Int)
    case tooFew(Int)
    case tooMany(Int)
  }

  public struct Validation: Sendable {
    public let issues: [String: Issue]
    let content: [String: Value]
  }

  /// Defaults and error hints must be valid input at the exact bound, even in comma locales.
  public static func numberText(_ value: Double) -> String {
    if value == 0 { return "0" }
    let raw = String(value)
    return raw.hasSuffix(".0") ? String(raw.dropLast(2)) : raw
  }

  public func validate(_ values: [String: Input]) -> Validation {
    var issues: [String: Issue] = [:]
    var content: [String: Value] = [:]
    for field in fields {
      do {
        content[field.id] = try field.validate(values[field.id])
      } catch {
        issues[field.id] = error
      }
    }
    return Validation(issues: issues, content: content)
  }

  /// Workspace decisions and authenticated tool confirmations keep their own approval UI.
  public var isChatQuestion: Bool {
    guard !requiresMemberConfirmation, !fields.isEmpty else { return false }
    guard let source, fields.contains(where: { $0.id == "decision" || $0.id == "approval_choice" })
    else { return true }
    return source.wholeMatch(
      of:
        #/gmail|google-(?:gmail-mcp|workspace|drive|workspace-(?:drive|slides|docs|sheets|calendar|people)-mcp|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people)/#
    ) == nil
  }

  private func answerContent(_ values: [String: Input]) throws -> [String: Value] {
    let result = validate(values)
    guard result.issues.isEmpty,
      values.keys.allSatisfy({ key in fields.contains { $0.id.utf8.elementsEqual(key.utf8) } })
    else { throw Issue.invalid }
    return result.content
  }

  /// The agent reads the typed result. All clients can display the adjacent plain transcript.
  public func questionAnswer(
    _ action: Action, values: [String: Input], yes: String, no: String, skipped: String
  ) throws -> ChatDraftDocument {
    guard isChatQuestion, action != .cancel else { throw Issue.invalid }
    let content = action == .accept ? try answerContent(values) : [:]
    var lines: [String] = []
    let items = fields.map { field -> Value in
      let answers: [String]
      switch content[field.id] {
      case .bool(let flag): answers = [flag ? yes : no]
      case .array(let options) where !options.isEmpty:
        answers = options.map { field.display(.array([$0])) }
      case .array, nil: answers = [skipped]
      case .some(let value): answers = [field.display(value)]
      }
      lines.append(([field.title] + answers).joined(separator: "\n"))
      return .object([
        "key": .string(field.id), "question": .string(field.title),
        "answers": .array(answers.map(Value.string))
      ])
    }
    var wire: [String: Value] = [
      "type": .string("ai_question_answer"), "elicitationId": .string(requestID),
      "action": .string(action.rawValue), "items": .array(items)
    ]
    if action == .accept { wire["content"] = .object(content) }
    let json = try encodeResponse(wire)
    return ChatDraftDocument(parts: [
      .object([
        "type": .string("additional_info"), "text": .string("Okou question answer v1:\n" + json)
      ]),
      .object(["type": .string("text"), "text": .string(lines.joined(separator: "\n\n"))])
    ])
  }

  /// Only explicit submission includes content, even if a provider's selected value is "deny".
  public func response(_ action: Action, values: [String: Input]) throws -> String {
    guard !requiresMemberConfirmation else { throw Issue.invalid }
    let subject = (title ?? source ?? "form request").formSummary
    var wire: [String: Value] = [
      "elicitationId": .string(requestID), "action": .string(action.rawValue)
    ]
    let summary: String
    switch action {
    case .accept:
      let content = try answerContent(values)
      wire["content"] = .object(content)
      let details = fields.compactMap { field -> String? in
        guard let value = content[field.id] else { return nil }
        let display = field.display(value).formSummary
        return content.count == 1 ? display : "\(field.title.formSummary): \(display)"
      }
      let suffix = details.isEmpty ? "" : ": " + details.joined(separator: "; ")
      summary = "Submitted response for \"\(subject)\"\(suffix)."
    case .decline: summary = "Declined \"\(subject)\"."
    case .cancel: summary = "Canceled \"\(subject)\"."
    }
    return "\(summary)\n\n```json\n\(try encodeResponse(wire))\n```"
  }

  private func encodeResponse(_ wire: [String: Value]) throws -> String {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.withoutEscapingSlashes, .sortedKeys]
    guard let json = String(data: try encoder.encode(wire), encoding: .utf8) else {
      throw Issue.invalid
    }
    return json
  }
}

extension ChatElicitation.Field {
  fileprivate func validate(_ input: ChatElicitation.Input?) throws(ChatElicitation.Issue)
    -> ChatElicitation.Value?
  {
    guard let input else {
      if required { throw .required }
      return nil
    }
    switch (kind, input) {
    case (.boolean, .bool(let flag)): return .bool(flag)
    case (.single(let options), .string(let value)):
      if !required && value.isEmpty { return nil }
      guard options.contains(where: { $0.matches(value) }) else { throw .invalid }
      return .string(value)
    case (.multiple(let options, let minimum, let maximum), .array(let items)):
      if !required && items.isEmpty { return nil }
      guard options.accepts(items) else { throw .invalid }
      let lower = minimum ?? (required ? 1 : 0)
      if items.count < lower { throw .tooFew(lower) }
      if items.count > maximum { throw .tooMany(maximum) }
      return .array(items.map(ChatElicitation.Value.string))
    case (.text(let minimum, let maximum, let format), .string(let text)):
      if !required && text.isEmpty { return nil }
      if required && minimum == nil && text.formTrimmed.isEmpty { throw .required }
      let length = text.unicodeScalars.count
      if let minimum, length < minimum { throw .tooShort(minimum) }
      if length > maximum { throw .tooLong(maximum) }
      if let format, !format.accepts(text) { throw .format(format) }
      return .string(text)
    case (.number(let integer, let lower, let upper), .string(let raw)):
      return try validateNumber(raw.formTrimmed, integer: integer, lower: lower, upper: upper)
    default: throw .invalid
    }
  }

  private func validateNumber(_ text: String, integer: Bool, lower: Double?, upper: Double?)
    throws(ChatElicitation.Issue) -> ChatElicitation.Value?
  {
    if text.isEmpty {
      if required { throw .required }
      return nil
    }
    guard let number = text.formNumber, number.isFinite else { throw .number }
    if integer && number.rounded() != number { throw .integer }
    if let lower, number < lower { throw .minimum(lower) }
    if let upper, number > upper { throw .maximum(upper) }
    return .number(number)
  }

  fileprivate func display(_ input: ChatElicitation.Value) -> String {
    switch (kind, input) {
    case (.single(let options), .string(let value)):
      return options.first { $0.matches(value) }?.label ?? value
    case (.multiple(let options, _, _), .array(let items)):
      return items.compactMap(\.string).compactMap { item in
        options.first { $0.matches(item) }?.label
      }
      .joined(separator: ", ")
    case (_, .bool(let flag)): return String(flag)
    case (_, .number(let number)): return ChatElicitation.numberText(number)
    default: return input.string ?? ""
    }
  }
}

extension ChatElicitation.Format {
  fileprivate func accepts(_ text: String) -> Bool {
    switch self {
    case .email:
      return text.wholeMatch(
        of:
          #/(?:[A-Za-z0-9_'+-]+\.)*[A-Za-z0-9_'+-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9-]*\.)+[A-Za-z]{2,}/#
      ) != nil
    case .uri: return text.isFormURI
    case .date: return text.isFormDate
    case .dateTime:
      guard
        let match = text.wholeMatch(
          of:
            #/([0-9]{4}-[0-9]{2}-[0-9]{2})T(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\.[0-9]+)?(?:Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])/#
        )
      else { return false }
      return String(match.1).isFormDate
    }
  }
}

extension String {
  fileprivate var isFormURI: Bool {
    // Match the Web URL parser for validation only. Keep the original answer on the wire.
    let input = formTrimmed.components(separatedBy: CharacterSet(charactersIn: "\t\n\r")).joined()
    guard let colon = input.firstIndex(of: ":") else { return false }
    let scheme = input[..<colon].lowercased()
    let network = ["http", "https", "ftp", "ws", "wss"].contains(scheme)
    let normalized: String
    if network {
      let target = input[input.index(after: colon)...].replacing("\\", with: "/")
      normalized = "\(scheme)://" + target.drop(while: { $0 == "/" })
    } else {
      normalized = input
    }
    guard let parts = URLComponents(string: normalized), parts.scheme != nil, parts.hasValidFormPort
    else { return false }
    if scheme == "file" {
      guard parts.user == nil, parts.password == nil, parts.port == nil else { return false }
      // A drive letter can end in a colon. A file host cannot even have an empty port.
      if let range = parts.rangeOfHost, let url = parts.string,
        url[range.upperBound...].hasPrefix(":"), url[range].wholeMatch(of: #/[A-Za-z]/#) == nil
      {
        return false
      }
    }
    guard let encoded = parts.encodedHost, !encoded.isEmpty else {
      return !network && parts.user == nil && parts.port == nil
    }
    if encoded.hasPrefix("[") {
      var address = in6_addr()
      return inet_pton(AF_INET6, String(encoded.dropFirst().dropLast()), &address) == 1
    }
    guard network || scheme == "file" else { return true }
    guard let host = encoded.removingPercentEncoding else { return false }
    return host.isFormHost
  }

  private var isFormHost: Bool {
    guard
      !unicodeScalars.contains(where: {
        $0.value <= 32 || $0.value == 127 || "#%/:<>?@[\\]^|".unicodeScalars.contains($0)
      })
    else { return false }
    // The shared Web URL validator treats a numeric final domain label as IPv4.
    let domain = hasSuffix(".") ? dropLast() : self[...]
    let last = domain.split(separator: ".", omittingEmptySubsequences: false).last
    guard last?.wholeMatch(of: #/[0-9]+|0[xX][0-9a-fA-F]*/#) != nil else { return true }
    var address = in_addr()
    return inet_aton(String(domain), &address) == 1
  }

  fileprivate var isFormDate: Bool {
    guard let match = wholeMatch(of: #/([0-9]{4})-([0-9]{2})-([0-9]{2})/#),
      let year = Int(match.1), let month = Int(match.2), let day = Int(match.3)
    else { return false }
    // ISO dates use Gregorian rules for every year, without a calendar cutover in 1582.
    let lastDay: Int
    switch month {
    case 2:
      let leap = year.isMultiple(of: 4) && (!year.isMultiple(of: 100) || year.isMultiple(of: 400))
      lastDay = leap ? 29 : 28
    case 4, 6, 9, 11: lastDay = 30
    case 1, 3, 5, 7, 8, 10, 12: lastDay = 31
    default: return false
    }
    return (1...lastDay).contains(day)
  }

  fileprivate var formSummary: String {
    split(whereSeparator: { $0.isWhitespace || $0 == "\u{FEFF}" }).joined(separator: " ")
  }

  fileprivate var formNumber: Double? {
    if wholeMatch(of: #/[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?/#) != nil {
      return Double(self)
    }
    let radix: Int
    switch prefix(2).lowercased() {
    case "0x": radix = 16
    case "0o": radix = 8
    case "0b": radix = 2
    default: return nil
    }
    guard count > 2 else { return nil }
    // All three radices are powers of two. Round once, keeping a sticky bit for
    // nonzero digits that do not fit so ties round the same way as JavaScript.
    let bits = radix.trailingZeroBitCount
    var significand: UInt64 = 0
    var exponent = 0
    for character in dropFirst(2) {
      guard character.isASCII, let digit = character.hexDigitValue, digit < radix else {
        return nil
      }
      if significand.leadingZeroBitCount >= bits {
        significand = (significand << bits) | UInt64(digit)
      } else {
        exponent += bits
        if digit != 0 { significand |= 1 }
      }
    }
    return Double(sign: .plus, exponent: exponent, significand: Double(significand))
  }
}
