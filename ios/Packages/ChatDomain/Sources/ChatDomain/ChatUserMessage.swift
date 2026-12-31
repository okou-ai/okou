import Foundation

/// The durable user message, including the context needed to render its original meaning.
public struct ChatUserMessage: Decodable, Equatable, Sendable {
  public let version: Int
  public let parts: [Part]

  public init(version: Int = 1, parts: [Part]) {
    self.version = version
    self.parts = parts
  }

  private enum CodingKeys: CodingKey { case version, parts }

  public init(from decoder: Decoder) throws {
    let fields = try decoder.container(keyedBy: CodingKeys.self)
    version = try fields.decode(Int.self, forKey: .version)
    parts = try Part.readStoredParts(
      from: fields.superDecoder(forKey: .parts), types: Part.messageTypes)
  }

  public var annotation: Part? {
    parts.first { ["source", "automation"].contains($0.type) || $0.isForwardedChat }
  }

  public var bodyParts: [Part] {
    let visible = parts.filter {
      !$0.isForwardedChat
        && (Part.noteTypes.contains($0.type) || $0.type == "feedback")
    }
    if annotation?.type == "automation",
      visible.map(\.displayText).joined()
        .trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
      let brief = annotation?.automationBrief?.trimmingCharacters(in: .whitespacesAndNewlines),
      !brief.isEmpty
    {
      return [.init(type: "text", text: brief)]
    }
    return visible
  }

  /// A template chosen for the message leads it and has a card of its own. One named inside a
  /// sentence stays there, or the sentence would lose its word.
  public var leadingTemplates: [Part] { Array(bodyParts.prefix { $0.type == "template" }) }

  /// Voice recordings render in one player outside the bubble. A voice-only
  /// message omits a whitespace-only body bubble.
  public var transcriptBodyParts: [Part] {
    let body = Array(bodyParts.dropFirst(leadingTemplates.count))
    guard parts.contains(where: { $0.type == "voice" && $0.clips?.isEmpty == false }) else {
      return body
    }
    return body.allSatisfy { $0.type == "text" && !$0.hasWrittenText } ? [] : body
  }

  /// Context annotations and model metadata never become user-authored text.
  public var displayText: String {
    let written = bodyParts.dropFirst(leadingTemplates.count)
    // A message can be its template alone; it still needs a name wherever it is listed.
    return (written.isEmpty ? bodyParts[...] : written).map(\.displayText).joined()
  }

  public var model: Model? {
    guard let part = parts.first(where: { $0.type == "model" }),
      let id = part.selectedModel
    else { return nil }
    return Model(id: id, isFast: part.serviceTier == "priority")
  }

  public func validate() throws {
    for part in parts { try part.validate() }
  }

  public func attachments() throws -> [ChatMessageAttachment] {
    try parts.flatMap { part -> [ChatMessageAttachment] in
      if part.type == "voice" { return part.voiceAttachments }
      guard part.type == "file" else { return [] }
      guard let id = part.fileId, !id.isEmpty,
        let filename = part.filenameSnapshot, !filename.isEmpty,
        let contentType = part.contentType, !contentType.isEmpty
      else { throw ChatError.invalidContract("Attachment identity or metadata is missing.") }
      if let rendered = part.annotatedFileId {
        guard !rendered.isEmpty else { throw ChatError.invalidContract("Missing image ID.") }
        let dot = filename.lastIndex(of: ".")
        let stem = dot.flatMap { $0 == filename.startIndex ? nil : String(filename[..<$0]) }
        return [
          ChatMessageAttachment(
            id: rendered, filename: (stem ?? filename) + ".annotated.png", contentType: "image/png")
        ]
      }
      return [ChatMessageAttachment(id: id, filename: filename, contentType: contentType)]
    }
  }

  public struct Model: Equatable, Sendable {
    public let id: String
    public let isFast: Bool

    public func selectsSameModel(as other: Model) -> Bool {
      id == other.id
        || (["auto", "okou-1.0"].contains(id) && ["auto", "okou-1.0"].contains(other.id))
    }
  }

  public struct Part: Decodable, Equatable, Sendable {
    public let type: String
    public let text: String?
    fileprivate var hasWrittenText: Bool {
      type == "text" && !displayText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
    public let titleSnapshot: String?
    public let nameSnapshot: String?
    public let fileId: String?
    public let contentType: String?
    public let filenameSnapshot: String?
    public let workflowName: String?
    public let kind: String?
    public let href: String?
    public let clientName: String?
    public let threadId: String?
    public let deviceId: String?
    public let projectId: String?
    public let artifactId: String?
    public let workspaceId: String?
    public let path: String?
    public let entryKind: String?
    public let name: String?
    public let scope: String?
    public var isForwardedChat: Bool { type == "chat_thread" && runId != nil }
    public let runId: String?
    public let workflowId: String?
    public let automationBrief: String?
    public let eventId: String?
    public let range: FeedbackRange?
    public let quote: String?
    public var note: [Part]? { storedNote?.parts }
    private let storedNote: StoredFeedbackNote?
    public let source: FeedbackSource?
    public let selectedModel: String?
    public let serviceTier: String?
    fileprivate let annotatedFileId: String?
    public struct VoiceClip: Decodable, Equatable, Sendable {
      public let fileId: String
    }
    public let clips: [VoiceClip]?
    private let template: MessageJSON?
    /// The reference as the draft held it, to find the template in the catalogue.
    public var templateReference: MessageJSON? {
      guard type == "template" else { return nil }
      var fields: [String: MessageJSON] = ["type": .string(type)]
      fields["titleSnapshot"] = titleSnapshot.map(MessageJSON.string)
      fields["template"] = template
      return .object(fields)
    }
    public var voiceAttachments: [ChatMessageAttachment] {
      guard type == "voice", let clips else { return [] }
      return clips.map {
        ChatMessageAttachment(
          id: $0.fileId, filename: "Voice recording", contentType: "audio/*", isVoiceRecording: true
        )
      }
    }

    private enum CodingKeys: String, CodingKey {
      case type, text, clips, titleSnapshot, nameSnapshot, fileId, contentType, filenameSnapshot
      case workflowName, kind, href, clientName, threadId, deviceId, projectId, artifactId, runId,
        workflowId
      case automationBrief, eventId, range, quote, source, selectedModel, serviceTier,
        annotatedFileId
      case workspaceId, path, entryKind, name, scope, template
      case storedNote = "note"
    }

    fileprivate static let noteTypes: Set<String> = [
      "text", "chat_thread", "project", "artifact", "workspace_file", "workspace_skill",
      "template", "remote_device"
    ]
    fileprivate static let messageTypes = noteTypes.union([
      "additional_info", "automation", "feedback", "file", "voice", "model", "source"
    ])
    private static let sourceKinds: Set<String> = [
      "slack", "discord", "wechat", "feishu", "lark", "teams", "telegram", "github", "agentphone",
      "mcp"
    ]

    fileprivate static func readStoredParts(from decoder: Decoder, types: Set<String>) throws
      -> [Part]
    {
      var items = try decoder.unkeyedContainer()
      var parts: [Part] = []
      while !items.isAtEnd {
        let item = try items.superDecoder()
        let fields = try item.container(keyedBy: CodingKeys.self)
        let type = try fields.decode(String.self, forKey: .type)
        guard types.contains(type) else { continue }
        if type == "source", !sourceKinds.contains(try fields.decode(String.self, forKey: .kind)) {
          continue
        }
        if type == "artifact" || type == "workspace_file" || type == "workspace_skill" {
          let value = try item.singleValueContainer().decode(MessageJSON.self)
          guard isMention(value) else {
            throw ChatError.invalidContract("Invalid structured mention fields.")
          }
        }
        parts.append(try Part(from: item))
      }
      return parts
    }

    public init(
      type: String, text: String? = nil, titleSnapshot: String? = nil,
      nameSnapshot: String? = nil, fileId: String? = nil, contentType: String? = nil,
      filenameSnapshot: String? = nil, workflowName: String? = nil,
      kind: String? = nil, href: String? = nil, clientName: String? = nil,
      threadId: String? = nil, deviceId: String? = nil, projectId: String? = nil,
      artifactId: String? = nil, workspaceId: String? = nil, path: String? = nil,
      entryKind: String? = nil, name: String? = nil, scope: String? = nil,
      runId: String? = nil,
      workflowId: String? = nil, automationBrief: String? = nil,
      quote: String? = nil, note: [Part]? = nil, source: FeedbackSource? = nil,
      eventId: String? = nil, range: FeedbackRange? = nil,
      selectedModel: String? = nil, serviceTier: String? = nil
    ) {
      self.clips = nil
      self.template = nil
      self.type = type
      self.text = text
      self.titleSnapshot = titleSnapshot
      self.nameSnapshot = nameSnapshot
      self.fileId = fileId
      self.contentType = contentType
      self.filenameSnapshot = filenameSnapshot
      self.workflowName = workflowName
      self.kind = kind
      self.href = href
      self.clientName = clientName
      self.threadId = threadId
      self.deviceId = deviceId
      self.projectId = projectId
      self.artifactId = artifactId
      self.workspaceId = workspaceId
      self.path = path
      self.entryKind = entryKind
      self.name = name
      self.scope = scope
      self.runId = runId
      self.workflowId = workflowId
      self.automationBrief = automationBrief
      self.eventId = eventId
      self.range = range
      self.quote = quote
      self.storedNote = note.map(StoredFeedbackNote.init(parts:))
      self.source = source
      self.selectedModel = selectedModel
      self.serviceTier = serviceTier
      self.annotatedFileId = nil
    }

    public var displayText: String {
      switch type {
      case "text": text ?? ""
      case "chat_thread", "artifact", "template": titleSnapshot ?? ""
      case "project": nameSnapshot ?? ""
      case "workspace_file": "@" + (path ?? "")
      case "workspace_skill": "/" + (name ?? "")
      case "remote_device": "@" + (nameSnapshot ?? "")
      case "feedback": "\n" + (quote ?? "") + "\n" + (note ?? []).map(\.displayText).joined() + "\n"
      default: ""
      }
    }

    static func isMention(_ value: MessageJSON) -> Bool {
      guard case .object(let fields) = value else { return false }
      switch fields["type"]?.string {
      case "artifact":
        return fields.count == 3 && fields["titleSnapshot"]?.string?.isEmpty == false
          && isMentionIdentity(fields["artifactId"]?.string)
      case "project":
        return fields.count == 3 && isMentionIdentity(fields["projectId"]?.string)
          && (1...120).contains(fields["nameSnapshot"]?.string?.utf16.count ?? 0)
      case "workspace_file":
        return fields.count == 4
          && isValidPath(
            workspaceId: fields["workspaceId"]?.string, path: fields["path"]?.string,
            kind: fields["entryKind"]?.string)
      case "workspace_skill":
        return fields.count == 5
          && isValidSkill(
            workspaceId: fields["workspaceId"]?.string, name: fields["name"]?.string,
            path: fields["path"]?.string, scope: fields["scope"]?.string)
      default: return false
      }
    }

    private static func isValidSkill(
      workspaceId: String?, name: String?, path: String?, scope: String?
    ) -> Bool {
      isMentionIdentity(workspaceId)
        && (1...120).contains(
          name?.trimmingCharacters(in: .whitespacesAndNewlines).utf16.count ?? 0)
        && (1...2048).contains(path?.utf16.count ?? 0)
        && (scope == "workspace" || scope == "personal")
    }

    private static func isValidPath(workspaceId: String?, path: String?, kind: String?) -> Bool {
      isMentionIdentity(workspaceId) && (1...4096).contains(path?.utf16.count ?? 0)
        && (kind == "file" || kind == "directory")
    }

    private static func isMentionIdentity(_ value: String?) -> Bool {
      guard let uuid = value.flatMap(UUID.init(uuidString:)) else { return false }
      if uuid.uuidString == "00000000-0000-0000-0000-000000000000"
        || uuid.uuidString == "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF"
      {
        return true
      }
      // Foundation also accepts non-RFC version/variant bits; match the catalog contract.
      return (1...8).contains(Int(uuid.uuid.6 >> 4)) && uuid.uuid.8 >> 6 == 2
    }

    fileprivate func validate() throws {
      func present(_ value: String?) -> Bool { value?.isEmpty == false }
      func identity(_ value: String?) -> Bool { value.flatMap(UUID.init(uuidString:)) != nil }
      let valid: Bool
      switch type {
      case "text": valid = present(text)
      case "chat_thread":
        valid = present(titleSnapshot) && identity(threadId) && (runId == nil || identity(runId))
      case "remote_device": valid = present(nameSnapshot) && identity(deviceId)
      case "project": valid = present(nameSnapshot) && identity(projectId)
      case "workspace_file":
        valid = Self.isValidPath(workspaceId: workspaceId, path: path, kind: entryKind)
      case "workspace_skill":
        valid = Self.isValidSkill(workspaceId: workspaceId, name: name, path: path, scope: scope)
      case "artifact": valid = present(titleSnapshot) && Self.isMentionIdentity(artifactId)
      case "template": valid = present(titleSnapshot)
      case "automation":
        valid = present(workflowName) && (workflowId == nil || identity(workflowId))
      case "feedback":
        valid =
          present(quote) && note != nil
          && ((eventId == nil) == (range == nil))
          && (eventId == nil || present(eventId))
          && (range.map { $0.start >= 0 && $0.end > $0.start } ?? true)
        for part in note ?? [] { try part.validate() }
        try source?.validate()
      case "model": valid = present(selectedModel)
      case "source": valid = kind.map(Self.sourceKinds.contains) == true
      default: valid = true
      }
      guard valid else {
        throw ChatError.invalidContract("Invalid structured user message part: \(type).")
      }
    }
  }

  public struct FeedbackRange: Decodable, Equatable, Sendable {
    public let start: Int
    public let end: Int
  }

  public enum FeedbackSource: Decodable, Equatable, Sendable {
    case mail(id: String, status: MailStatus, sentId: String?)
    case artifact(fileId: String, filenameSnapshot: String, artifactId: String?)

    public enum MailStatus: String, Decodable, Sendable {
      case draft, sent
    }

    private enum CodingKeys: CodingKey {
      case type, id, status, sentId, fileId, filenameSnapshot, artifactId
    }

    public init(from decoder: Decoder) throws {
      let fields = try decoder.container(keyedBy: CodingKeys.self)
      switch try fields.decode(String.self, forKey: .type) {
      case "mail":
        self = .mail(
          id: try fields.decode(String.self, forKey: .id),
          status: try fields.decode(MailStatus.self, forKey: .status),
          sentId: try fields.decodeIfPresent(String.self, forKey: .sentId))
      case "artifact":
        self = .artifact(
          fileId: try fields.decode(String.self, forKey: .fileId),
          filenameSnapshot: try fields.decode(String.self, forKey: .filenameSnapshot),
          artifactId: try fields.decodeIfPresent(String.self, forKey: .artifactId))
      default:
        throw ChatError.invalidContract("Invalid quoted feedback source.")
      }
    }

    fileprivate func validate() throws {
      let valid: Bool
      switch self {
      case .mail(let id, _, let sentId):
        valid = !id.isEmpty && (sentId.map { !$0.isEmpty } ?? true)
      case .artifact(let fileId, let filenameSnapshot, let artifactId):
        valid =
          !fileId.isEmpty && !filenameSnapshot.isEmpty
          && (artifactId.map { !$0.isEmpty } ?? true)
      }
      guard valid else {
        throw ChatError.invalidContract("Invalid quoted feedback source.")
      }
    }
  }
}

private struct StoredFeedbackNote: Decodable, Equatable, Sendable {
  let parts: [ChatUserMessage.Part]
}

extension StoredFeedbackNote {
  init(from decoder: Decoder) throws {
    parts = try ChatUserMessage.Part.readStoredParts(
      from: decoder, types: ChatUserMessage.Part.noteTypes)
  }
}

public enum ChatModelChange: Equatable, Sendable {
  case model(ChatUserMessage.Model)
  case fastMode(Bool)
}
