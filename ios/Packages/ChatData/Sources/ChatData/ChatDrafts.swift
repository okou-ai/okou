import ChatDomain
import CryptoKit
import Foundation

public enum ChatDraftTarget: Equatable, Sendable {
  case unassigned
  case workspace
  case thread(String)

  public var pendingKey: String { key + "/pending" }

  public var key: String {
    switch self {
    case .unassigned: "unassigned"
    case .workspace: "workspace"
    case .thread(let id): "thread/" + id
    }
  }
}

public struct DraftSnapshot: Codable, Equatable, Sendable {
  public let epoch: Int
  public let revision: Int
  public let ydoc: String
  public let signature: String
}

public struct DraftReceipt: Decodable, Sendable {
  public let sync: DraftSnapshot
  public let refresh: Bool
}

public struct ComposerDraft: Codable, Equatable, Sendable {
  private enum CodingKeys: String, CodingKey { case draftUserMessage, draftAttachments, sync, sent }
  public var sync: DraftSnapshot?
  fileprivate var sent: MessageJSON?
  public var draftUserMessage: ChatDraftDocument?
  public var draftAttachments: [DraftAttachment]?

  public init(document: ChatDraftDocument? = nil, attachments: [DraftAttachment]? = nil) {
    draftUserMessage = document
    draftAttachments = attachments
  }

  public struct DraftAttachment: Codable, Equatable, Sendable {
    public let id: String
    public let url: String
    public let filename: String
    public let contentType: String
    public let size: Int

    public init(attachment: ChatAttachment, url: String) {
      id = attachment.id
      filename = attachment.filename
      contentType = attachment.contentType
      size = attachment.size
      self.url = url
    }
    public var attachment: ChatAttachment {
      ChatAttachment(id: id, filename: filename, contentType: contentType, size: size, url: url)
    }
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    sync = try container.decodeIfPresent(DraftSnapshot.self, forKey: .sync)
    draftUserMessage = try container.decode(ChatDraftDocument?.self, forKey: .draftUserMessage)
    draftAttachments = try container.decode([DraftAttachment]?.self, forKey: .draftAttachments)
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encodeIfPresent(sync, forKey: .sync)
    try container.encodeIfPresent(sent, forKey: .sent)
    try container.encode(draftUserMessage, forKey: .draftUserMessage)
    try container.encode(draftAttachments, forKey: .draftAttachments)
  }
}

public struct ChatDraftRepository: Sendable {
  private let client: APIClient
  public init(client: APIClient) { self.client = client }

  public func load(_ target: ChatDraftTarget) async throws -> ComposerDraft {
    // Only readers that can round-trip catalog IDs opt into structured artifact mentions.
    let headers = ["X-Okou-Draft-Artifacts": "1"]
    switch target {
    case .unassigned: throw ChatError.composerUnavailable
    case .workspace: return try await client.request("/api/chat-drafts/composer", headers: headers)
    case .thread(let id):
      return try await withExistingChatThread(id, at: .composerDraft) {
        try await client.request("/api/chat-threads/\(id)/composer-draft", headers: headers)
      }
    }
  }
  public func commit(
    _ draft: ComposerDraft, to target: ChatDraftTarget, base: DraftSnapshot, sent: Bool
  ) async throws -> DraftReceipt {
    var request = draft
    request.sync = base
    request.sent = .bool(sent)
    let body = try JSONEncoder().encode(request)
    switch target {
    case .unassigned: throw ChatError.composerUnavailable
    case .workspace:
      return try await client.request("/api/chat-drafts/composer", method: "PUT", body: body)
    case .thread(let id):
      return try await putThreadDraft(id, body: body)
    }
  }

  /// A delayed delivery confirmation can consume only the submitted version.
  public func clearSubmittedDraft(
    threadID: String, base: DraftSnapshot
  ) async throws -> DraftReceipt {
    var request = ComposerDraft()
    request.sync = base
    request.sent = .string("ifUnchanged")
    return try await putThreadDraft(threadID, body: JSONEncoder().encode(request))
  }

  /// The blank editor after Send has no shared edits with the submitted document.
  public func replaceSubmittedDraft(
    _ draft: ComposerDraft, threadID: String, base: DraftSnapshot
  ) async throws -> DraftReceipt {
    var request = draft
    request.sync = base
    request.sent = .string("replaceIfUnchanged")
    return try await putThreadDraft(threadID, body: JSONEncoder().encode(request))
  }

  private func putThreadDraft(_ id: String, body: Data) async throws -> DraftReceipt {
    try await withExistingChatThread(id, at: .composerDraft) {
      try await client.request(
        "/api/chat-threads/\(id)/composer-draft", method: "PUT", body: body)
    }
  }

  public func save(_ draft: ComposerDraft, to target: ChatDraftTarget) async throws {
    switch target {
    case .unassigned: throw ChatError.composerUnavailable
    case .workspace:
      try await client.data(
        "/api/chat-drafts/composer", method: "PATCH", body: JSONEncoder().encode(draft))
    case .thread(let id):
      _ = try await withExistingChatThread(id, at: .composerDraft) {
        try await client.data(
          "/api/chat-threads/\(id)/composer-draft", method: "PATCH",
          body: JSONEncoder().encode(draft))
      }
    }
  }
}

/// Device-owned drafts never enter the server-confirmed history cache. Atomic files survive
/// process restarts and are scoped to the API origin, user, organization and composer owner.
public struct ChatDraftStorage: Sendable {
  private let directory: URL
  public init(scope: ChatCacheScope, directory: URL? = nil) {
    let root =
      directory
      ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    let identity = [scope.apiBaseURL.absoluteString, scope.userID, scope.workspaceID].joined(
      separator: "\u{0}")
    self.directory = root.appendingPathComponent(
      "ChatDrafts/" + Self.digest(identity), isDirectory: true)
  }
  public func load<Value: Decodable>(_ key: String, as: Value.Type) throws -> Value? {
    let url = file(key)
    guard FileManager.default.fileExists(atPath: url.path) else { return nil }
    return try JSONDecoder().decode(Value.self, from: Data(contentsOf: url))
  }
  public func save<Value: Encodable>(_ value: Value, key: String) throws {
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    var mutable = directory
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try mutable.setResourceValues(values)
    try JSONEncoder().encode(value).write(
      to: file(key), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
  }
  public func hasThreadDraft(_ id: String) -> Bool {
    let target = ChatDraftTarget.thread(id)
    return [target.key, target.pendingKey].contains {
      FileManager.default.fileExists(atPath: file($0).path)
    }
      || voiceDraft(for: target).hasRecording
  }
  public func removeThreadDraft(_ id: String) throws {
    let target = ChatDraftTarget.thread(id)
    for key in [target.key, target.pendingKey] {
      let url = file(key)
      if FileManager.default.fileExists(atPath: url.path) {
        try FileManager.default.removeItem(at: url)
      }
    }
    try voiceDraft(for: target).remove()
  }
  public func voiceDraft(for target: ChatDraftTarget) -> VoiceDraftStorage {
    VoiceDraftStorage(directory: voiceDirectory(target.key))
  }
  private func voiceDirectory(_ key: String) -> URL {
    directory.appendingPathComponent(Self.digest(key + "/voice"), isDirectory: true)
  }
  private func file(_ key: String) -> URL {
    return directory.appendingPathComponent(Self.digest(key) + ".json")
  }
  private static func digest(_ key: String) -> String {
    SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
  }
}
