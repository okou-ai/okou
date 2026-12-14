import CoreFoundation
import Foundation

/// The generator interns the input rules used by the iOS registry. Indices refer to that same table.
struct FixtureRequestRule: Decodable, Sendable {
  let types: [String]?
  let literals: [Scalar]?
  let never: Bool?
  let not: Int?
  let anyOf: [Int]?
  let oneOf: [Int]?
  let properties: [String: Int]?
  let required: Set<String>?
  let additionalProperties: Int?
  let propertyNames: Int?
  let items: Int?
  let prefixItems: [Int]?
  let minItems: Int?
  let maxItems: Int?
  let minLength: Int?
  let maxLength: Int?
  let trim: Bool?
  let format: String?
  let pattern: String?
  let minimum: Double?
  let exclusiveMinimum: Double?
  let maximum: Double?

  enum Scalar: Decodable, Equatable, Sendable {
    case string(String)
    case number(Double)
    case boolean(Bool)

    init(from decoder: Decoder) throws {
      let container = try decoder.singleValueContainer()
      if let string = try? container.decode(String.self) {
        self = .string(string)
      } else if let bool = try? container.decode(Bool.self) {
        self = .boolean(bool)
      } else {
        self = .number(try container.decode(Double.self))
      }
    }

    init?(_ value: Any) {
      if let string = value as? String {
        self = .string(string)
      } else if let number = value as? NSNumber {
        self =
          CFGetTypeID(number) == CFBooleanGetTypeID()
          ? .boolean(number.boolValue) : .number(number.doubleValue)
      } else {
        return nil
      }
    }
  }

  func matches(_ value: Any, rules: [Self], urlFields: Bool = false) -> Bool {
    func matchesChild(_ index: Int) -> Bool {
      rules[index].matches(value, rules: rules, urlFields: urlFields)
    }
    if never == true || not.map(matchesChild) == true { return false }
    if let anyOf, !anyOf.contains(where: matchesChild) { return false }
    if let oneOf, oneOf.filter(matchesChild).count != 1 { return false }
    guard let types else { return true }
    return types.contains { type in
      switch type {
      case "object":
        guard let fields = value as? [String: Any] else { return false }
        return matchesObject(fields, rules: rules, urlFields: urlFields)
      case "array":
        guard let array = value as? [Any] else { return false }
        return matchesArray(array, rules: rules)
      case "null": return value is NSNull
      default: return matchesScalar(value, type: type, urlFields: urlFields)
      }
    }
  }

  private func matchesObject(_ fields: [String: Any], rules: [Self], urlFields: Bool) -> Bool {
    guard required?.isSubset(of: fields.keys) != false else { return false }
    return fields.allSatisfy { key, field in
      if let propertyNames, !rules[propertyNames].matches(key, rules: rules) { return false }
      guard let rule = properties?[key] ?? additionalProperties else { return false }
      return rules[rule].matches(field, rules: rules, urlFields: urlFields)
    }
  }

  private func matchesArray(_ array: [Any], rules: [Self]) -> Bool {
    guard array.count >= minItems ?? 0, array.count <= maxItems ?? Int.max else { return false }
    let prefix = prefixItems ?? []
    return array.enumerated().allSatisfy { index, item in
      guard let rule = index < prefix.count ? prefix[index] : items else { return true }
      return rules[rule].matches(item, rules: rules)
    }
  }

  private func matchesScalar(_ value: Any, type: String, urlFields: Bool) -> Bool {
    var scalar = Scalar(value)
    if urlFields, case .string(let text) = scalar {
      // URL parameters carry text even for integer and boolean input schemas.
      if type == "number" || type == "integer" { scalar = Double(text).map(Scalar.number) }
      if type == "boolean" { scalar = Bool(text).map(Scalar.boolean) }
    }
    guard let scalar, literals?.contains(scalar) != false else { return false }
    switch (type, scalar) {
    case ("string", .string(let text)):
      return matchesString(trim == true ? fixtureTrimmedString(text) : text)
    case ("number", .number(let number)), ("integer", .number(let number)):
      return number.isFinite && (type != "integer" || number.rounded() == number)
        && minimum.map { number >= $0 } != false && maximum.map { number <= $0 } != false
        && exclusiveMinimum.map { number > $0 } != false
    case ("boolean", .boolean): return true
    default: return false
    }
  }

  private func matchesString(_ text: String) -> Bool {
    guard text.utf16.count >= minLength ?? 0, text.utf16.count <= maxLength ?? Int.max else {
      return false
    }
    if format == "uri" && URL(string: text, encodingInvalidCharacters: false)?.scheme == nil {
      return false
    }
    return pattern.map { text.range(of: $0, options: .regularExpression) != nil } ?? true
  }
}

// ECMAScript WhiteSpace and LineTerminator characters used by the server's String.trim().
func fixtureTrimmedString(_ text: String) -> String {
  text.trimmingCharacters(
    in: CharacterSet(
      charactersIn:
        "\u{0009}\u{000A}\u{000B}\u{000C}\u{000D} \u{00A0}\u{1680}\u{2000}\u{2001}\u{2002}\u{2003}\u{2004}"
        + "\u{2005}\u{2006}\u{2007}\u{2008}\u{2009}\u{200A}\u{2028}\u{2029}\u{202F}\u{205F}\u{3000}\u{FEFF}"
    ))
}
