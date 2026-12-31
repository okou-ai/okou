import Foundation

/// Lossless values for composer parts that native text editing does not own.
public typealias MessageJSON = ChatJSON<Decimal>

/// Preserve the numeric representation required by each chat contract.
public enum ChatJSON<Number: Numeric & Codable & Sendable>: Codable, Equatable, Sendable {
  case object([String: Self])
  case array([Self])
  case string(String)
  case number(Number)
  case bool(Bool)
  case null

  public init(from decoder: Decoder) throws {
    let value = try decoder.singleValueContainer()
    if value.decodeNil() {
      self = .null
    } else if let bool = try? value.decode(Bool.self) {
      self = .bool(bool)
    } else if let string = try? value.decode(String.self) {
      self = .string(string)
    } else if let number = try? value.decode(Number.self) {
      self = .number(number)
    } else if let array = try? value.decode([Self].self) {
      self = .array(array)
    } else {
      self = .object(try value.decode([String: Self].self))
    }
  }

  public func encode(to encoder: Encoder) throws {
    var value = encoder.singleValueContainer()
    switch self {
    case .object(let object): try value.encode(object)
    case .array(let array): try value.encode(array)
    case .string(let string): try value.encode(string)
    case .number(let number): try value.encode(number)
    case .bool(let bool): try value.encode(bool)
    case .null: try value.encodeNil()
    }
  }

  public subscript(_ key: String) -> Self? {
    if case .object(let object) = self { return object[key] }
    return nil
  }
  public var string: String? {
    if case .string(let value) = self { return value }
    return nil
  }
}

public struct ChatDraftDocument: Codable, Equatable, Sendable {
  public let version: Int
  public var parts: [MessageJSON]

  public init(parts: [MessageJSON] = []) {
    self.version = 1
    self.parts = parts
  }

  public init(from decoder: Decoder) throws {
    let fields = try decoder.container(keyedBy: CodingKeys.self)
    version = try fields.decode(Int.self, forKey: .version)
    parts = try fields.decode([MessageJSON].self, forKey: .parts)
    guard version == 1 else { return }
    for index in parts.indices {
      if parts[index]["type"]?.string == "feedback", case .object(var quote) = parts[index],
        case .array(let note) = quote["note"]
      {
        quote["note"] = .array(note.map(Self.restoreReference))
        parts[index] = .object(quote)
      } else {
        parts[index] = Self.restoreReference(parts[index])
      }
    }
  }

  /// Draft reads expose computer mentions as tagged text. Restore the write format once,
  /// before editing, local persistence or sending. A typed @name never carries an ID.
  private static func restoreReference(_ part: MessageJSON) -> MessageJSON {
    guard part["type"]?.string == "text", let id = part["remoteDeviceId"]?.string,
      UUID(uuidString: id) != nil, let label = part["text"]?.string, label.hasPrefix("@"),
      label.count > 1
    else { return part }
    var reference: [String: MessageJSON] = [
      "type": .string("remote_device"), "deviceId": .string(id),
      "nameSnapshot": .string(String(label.dropFirst()))
    ]
    reference["chromeProfiles"] = part["chromeProfiles"]
    return .object(reference)
  }

  public static func isInline(_ part: MessageJSON) -> Bool {
    [
      "text", "chat_thread", "remote_device", "project", "artifact", "workspace_file",
      "workspace_skill", "template"
    ]
    .contains(
      part["type"]?.string ?? "")
  }

  private static func isEditableInline(_ part: MessageJSON) -> Bool {
    switch part["type"]?.string {
    case "text": part["remoteDeviceId"] == nil && part["chromeProfiles"] == nil
    case "artifact", "project", "workspace_file", "workspace_skill":
      ChatUserMessage.Part.isMention(part)
    case "remote_device":
      part["deviceId"]?.string.flatMap(UUID.init(uuidString:)) != nil
        && part["nameSnapshot"]?.string?.isEmpty == false
    default: isInline(part)
    }
  }

  public var text: String {
    parts.filter { $0["type"]?.string == "text" }.compactMap { $0["text"]?.string }.joined()
  }
  public var isSupported: Bool {
    version == 1
      && parts.allSatisfy {
        guard let type = $0["type"]?.string else { return false }
        if type == "feedback" {
          guard let quote = $0["quote"]?.string, !quote.isEmpty,
            case .array(let note) = $0["note"]
          else { return false }
          return note.allSatisfy(Self.isEditableInline)
        }
        return Self.isEditableInline($0)
          || ["file", "voice", "source", "additional_info", "automation"].contains(type)
      }
  }
  public var hasFeedback: Bool { parts.contains { $0["type"]?.string == "feedback" } }

  /// The templates this message follows, wherever another composer placed them.
  public var templates: [MessageJSON] {
    parts.flatMap { part -> [MessageJSON] in
      if Self.isTemplate(part) { return [part] }
      guard case .array(let note) = part["note"] else { return [] }
      return note.filter(Self.isTemplate)
    }
  }

  public static func isTemplate(_ part: MessageJSON) -> Bool {
    part["type"]?.string == "template"
  }

  /// A message follows one template. It leads the message, before any quoted passage.
  public mutating func replaceTemplates(with template: MessageJSON?) {
    parts = parts.compactMap { part in
      if Self.isTemplate(part) { return nil }
      guard case .object(var quote) = part, case .array(let note) = quote["note"],
        note.contains(where: Self.isTemplate)
      else { return part }
      quote["note"] = .array(note.filter { !Self.isTemplate($0) })
      return .object(quote)
    }
    if let template { parts.insert(template, at: 0) }
  }
  public var voiceClipIDs: [String] {
    parts.flatMap { part -> [String] in
      guard part["type"]?.string == "voice", case .array(let clips) = part["clips"] else {
        return []
      }
      return clips.compactMap { $0["fileId"]?.string }
    }
  }
  public var hasTextContent: Bool {
    parts.contains { part in
      if part["type"]?.string == "text" {
        return !(part["text"]?.string ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      }
      return [
        "voice", "chat_thread", "remote_device", "project", "artifact", "workspace_file",
        "workspace_skill", "template", "feedback"
      ].contains(
        part["type"]?.string ?? "")
    }
  }

  public var contextLabels: [String] {
    parts.compactMap { part in
      switch part["type"]?.string {
      case "text", "file", "voice": return nil
      case "chat_thread", "artifact", "template": return part["titleSnapshot"]?.string
      case "remote_device", "project": return part["nameSnapshot"]?.string
      case "workspace_file": return part["path"]?.string
      case "workspace_skill": return part["name"]?.string.map { "/" + $0 }
      case "feedback": return nil
      case "source": return "Source context"
      case "additional_info": return "Additional context"
      case "automation": return part["workflowName"]?.string
      default: return "Content requires a newer app"
      }
    }
  }

  /// Keep the destination's source and retain competing suggestion sources as prompt context.
  public func prependingSuggestion(_ suggestion: ChatDraftDocument) throws -> ChatDraftDocument {
    guard !parts.isEmpty else { return suggestion }
    let prefix: [MessageJSON]
    if parts.contains(where: Self.isSourcePart) {
      let encoder = JSONEncoder()
      encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
      prefix = try suggestion.parts.map { part in
        guard Self.isSourcePart(part) else { return part }
        guard let context = String(data: try encoder.encode(part), encoding: .utf8) else {
          throw DecodingError.dataCorrupted(
            .init(codingPath: [], debugDescription: "Expected UTF-8 suggestion source context."))
        }
        return .object([
          "type": .string("additional_info"),
          "text": .string("Suggested action source context: \(context)")
        ])
      }
    } else {
      prefix = suggestion.parts
    }
    let separator = MessageJSON.object(["type": .string("text"), "text": .string("\n\n")])
    return ChatDraftDocument(parts: prefix + [separator] + parts)
  }

  private static func isSourcePart(_ part: MessageJSON) -> Bool {
    switch part["type"]?.string {
    case "source", "automation": true
    case "chat_thread": part["runId"]?.string != nil
    default: false
    }
  }

  /// Trim the sent body's edges without changing spacing around inline references or quoted notes.
  public func trimmingWhitespace() -> ChatDraftDocument {
    var result = self
    for leading in [true, false] {
      let indices = leading ? Array(result.parts.indices) : Array(result.parts.indices.reversed())
      for index in indices {
        guard case .object(var part) = result.parts[index], let type = part["type"]?.string else {
          break
        }
        // These envelopes do not render inside the message body.
        if ["file", "voice", "source", "additional_info", "automation"].contains(type) { continue }
        guard type == "text", let text = part["text"]?.string else { break }
        let trimmed =
          leading
          ? String(text.drop(while: \.isWhitespace))
          : String(text.reversed().drop(while: \.isWhitespace).reversed())
        part["text"] = .string(trimmed)
        result.parts[index] = .object(part)
        if !trimmed.isEmpty { break }
      }
    }
    result.parts.removeAll { $0["type"]?.string == "text" && $0["text"]?.string == "" }
    return result
  }

  /// Apply the text field's edit only to text spans; reference/file envelopes retain their order.
  public mutating func replaceText(_ replacement: String) {
    let old = Array(text)
    let new = Array(replacement)
    var prefix = 0
    while prefix < min(old.count, new.count), old[prefix] == new[prefix] { prefix += 1 }
    var suffix = 0
    while suffix < min(old.count, new.count) - prefix,
      old[old.count - suffix - 1] == new[new.count - suffix - 1]
    { suffix += 1 }
    let end = old.count - suffix
    let inserted = String(new[prefix..<(new.count - suffix)])
    var offset = 0
    var didInsert = false
    parts = parts.compactMap { part in
      guard part["type"]?.string == "text", let text = part["text"]?.string else { return part }
      let characters = Array(text)
      let start = offset
      offset += characters.count
      guard offset >= prefix, start <= end else { return part }
      var result = String(characters.prefix(max(0, min(characters.count, prefix - start))))
      if !didInsert {
        result += inserted
        didInsert = true
      }
      result += String(characters.suffix(max(0, min(characters.count, offset - end))))
      return result.isEmpty ? nil : .object(["type": .string("text"), "text": .string(result)])
    }
    if !didInsert, !inserted.isEmpty {
      parts.append(.object(["type": .string("text"), "text": .string(inserted)]))
    }
  }

  /// Aggregates all recorded clips into one leading `voice` part in recording order.
  public mutating func appendVoiceClip(_ fileID: String) {
    let clips = (voiceClipIDs + [fileID]).map { MessageJSON.object(["fileId": .string($0)]) }
    parts.removeAll { $0["type"]?.string == "voice" }
    parts.insert(.object(["type": .string("voice"), "clips": .array(clips)]), at: 0)
  }

  public mutating func removeVoiceClips() {
    parts.removeAll { $0["type"]?.string == "voice" }
  }
}
