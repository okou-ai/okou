import Foundation

/// Cross-field input rules that JSON Schema cannot express. The same examples run against Zod.
enum FixtureBodyFields {
  typealias Fields = [String: Any]

  static func accepts(_ fields: Fields, method: String, path: String) -> Bool {
    switch (method, path) {
    case ("POST", "/api/projects"):
      return (fields["connectionId"] == nil) == (fields["path"] == nil)
        && workspacePath(fields["path"])
    case ("PATCH", "/api/projects/:id"):
      return (fields["name"] == nil) != (fields["archived"] == nil)
    case ("POST", "/api/banking/workspace/connect-sessions"):
      return (fields["mode"] as? String == "fix") == (fields["institutionLoginId"] != nil)
    case ("PUT", "/api/instructions"):
      return !(fields["content"] as? String ?? "").contains("\0")
    case ("POST", "/api/chat-threads/:id/usage"):
      return ["chatEventIds", "runIds"].contains { !(fields[$0] as? [String] ?? []).isEmpty }
    case ("PUT", "/api/connector-permissions"):
      let grants = fields["grants"] as? [Fields] ?? []
      return distinct(grants.compactMap { $0["permission"] as? String })
    case ("POST", "/api/chat-threads"):
      let workspace = fields["workspace"] as? Fields
      let overrides = fields["initialRemoteAccessOverrides"] as? [Fields] ?? []
      return workspacePath(workspace?["path"])
        && distinct(
          overrides.map {
            [$0["protocol"] as? String ?? "", $0["connectionId"] as? String ?? ""]
          })
    case ("POST", "/api/chat-threads/:id/computer-use-host"), ("POST", "/api/chat/events"):
      return
        !(fields["cloudBrowserEnabled"] as? Bool == true && fields["computerUseHostId"] is String)
        && message(fields["userMessage"] as? Fields, sending: true)
    case ("PATCH", "/api/chat-drafts/composer"), ("PATCH", "/api/chat-threads/:id/composer-draft"),
      ("PUT", "/api/chat-drafts/composer"), ("PUT", "/api/chat-threads/:id/composer-draft"),
      ("PATCH", "/api/chat-threads/:id"):
      return draft(fields)
    case ("POST", "/api/feed/items/:id/suggestion/consume"),
      ("POST", "/api/feed/items/:id/suggestion/feedback"):
      return suggestion(fields["snapshot"] as? Fields)
    case ("POST", "/api/browser/user-actions/:requestToken/apply"):
      return browserValues(fields["values"] as? [Fields] ?? [])
    case ("POST", "/api/voice-io/polish/segments"):
      let segments = (fields["segments"] as? [String] ?? []).map(fixtureTrimmedString)
      return segments.allSatisfy { !$0.isEmpty }
        && segments.reduce(max(0, segments.count - 1)) { $0 + $1.utf16.count } <= 262_144
    default: return true
    }
  }

  private static func workspacePath(_ value: Any?) -> Bool {
    !(value as? String ?? "").unicodeScalars.contains { [0, 10, 13].contains($0.value) }
  }

  private static func distinct<T: Hashable>(_ values: [T]) -> Bool {
    Set(values).count == values.count
  }

  private static func draft(_ fields: Fields) -> Bool {
    let document = fields["draftUserMessage"] as? Fields
    let attachments = fields["draftAttachments"] as? [Fields] ?? []
    return (attachments.isEmpty || document != nil) && message(document, sending: false)
  }

  private static func message(_ document: Fields?, sending: Bool) -> Bool {
    let parts = document?["parts"] as? [Fields] ?? []
    let references = parts.filter { part in
      let type = part["type"] as? String
      return type == "source" || type == "automation"
        || (type == "chat_thread" && part["runId"] != nil)
    }
    guard references.count <= 1, parts.filter({ $0["type"] as? String == "model" }).count <= 1
    else {
      return false
    }
    return parts.allSatisfy { part in
      switch part["type"] as? String {
      case "feedback":
        guard (part["eventId"] == nil) == (part["range"] == nil) else { return false }
        guard let range = part["range"] as? Fields else { return true }
        return (range["end"] as? Int ?? 0) > (range["start"] as? Int ?? 0)
      case "source" where part["kind"] as? String == "mcp":
        return !fixtureTrimmedString(part["clientId"] as? String ?? "").isEmpty
      case "file" where sending:
        return (part["annotatedFileId"] == nil) == (part["annotations"] == nil)
      default: return true
      }
    }
  }

  private static func browserValues(_ values: [Fields]) -> Bool {
    guard distinct(values.compactMap { ($0["key"] as? String).map(fixtureTrimmedString) }) else {
      return false
    }
    return values.allSatisfy { value in
      if let indexes = value["optionIndexes"] as? [Int] { return distinct(indexes) }
      if let files = value["files"] as? [Fields] {
        let bytes = files.compactMap { $0["size"] as? Int }.reduce(0, +)
        return (value["operation"] as? String == "replace") == !files.isEmpty
          && bytes <= 10 * 1_024 * 1_024
      }
      return true
    }
  }

  private static func suggestion(_ snapshot: Fields?) -> Bool {
    guard let content = snapshot?["content"] as? Fields else { return true }
    let options = content["options"] as? [Fields] ?? []
    let ids = options.compactMap { ($0["id"] as? String).map(fixtureTrimmedString) }
    guard distinct(ids), !ids.contains("custom"), fitsSuggestionLimit(options),
      options.allSatisfy({ suggestionDraft($0["draft"] as? Fields) }),
      let custom = content["customOption"] as? Fields, let customDraft = custom["draft"] as? Fields,
      fitsSuggestionLimit(customDraft), suggestionDraft(customDraft)
    else { return false }
    let parts = (customDraft["draftUserMessage"] as? Fields)?["parts"] as? [Fields] ?? []
    let feedback = parts.filter { $0["type"] as? String == "feedback" }
    let files = (customDraft["draftAttachments"] as? [Fields] ?? []).compactMap {
      $0["id"] as? String
    }
    guard feedback.count == 1, let quote = feedback.first,
      !fixtureTrimmedString(quote["quote"] as? String ?? "").isEmpty,
      (quote["note"] as? [Any])?.isEmpty == true,
      quote["source"] == nil, quote["eventId"] == nil
    else { return false }
    return parts.allSatisfy { part in
      part["type"] as? String == "feedback"
        || (part["type"] as? String == "file" && files.contains(part["fileId"] as? String ?? ""))
    }
  }

  private static func suggestionDraft(_ value: Fields?) -> Bool {
    guard let value, draft(value), let document = value["draftUserMessage"] as? Fields,
      let parts = document["parts"] as? [Fields]
    else { return false }
    return parts.contains {
      $0["type"] as? String != "text" || !fixtureTrimmedString($0["text"] as? String ?? "").isEmpty
    }
  }

  private static func fitsSuggestionLimit(_ value: Any) -> Bool {
    guard
      let data = try? JSONSerialization.data(
        withJSONObject: value, options: .withoutEscapingSlashes),
      let json = String(data: data, encoding: .utf8)
    else { return false }
    return json.utf16.count <= 65_536
  }
}
