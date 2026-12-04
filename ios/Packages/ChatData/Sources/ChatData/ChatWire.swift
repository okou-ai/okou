import ChatDomain
import Foundation

// Current contracts: turbo/packages/api-contracts/src/contracts/chat-threads.ts.
// These are the fields this client consumes; unrelated server fields are ignored.
enum ThreadSnapshot: Decodable, Sendable {
  case inline([ThreadProjection], latestEventId: String?, latestSeqId: Int?)
  case remote(URL, latestEventId: String?, latestSeqId: Int?)

  private enum CodingKeys: String, CodingKey { case chatThreads, url, latestEventId, latestSeqId }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    let latestEventId = try container.decodeIfPresent(String.self, forKey: .latestEventId)
    let latestSeqId = try container.decodeIfPresent(Int.self, forKey: .latestSeqId)
    if container.contains(.url) {
      guard !container.contains(.chatThreads) else {
        throw DecodingError.dataCorruptedError(
          forKey: .url, in: container, debugDescription: "Ambiguous chat thread snapshot")
      }
      self = .remote(
        try container.decode(URL.self, forKey: .url), latestEventId: latestEventId,
        latestSeqId: latestSeqId)
    } else {
      self = .inline(
        try container.decode([ThreadProjection].self, forKey: .chatThreads),
        latestEventId: latestEventId, latestSeqId: latestSeqId)
    }
  }
}

struct ThreadSnapshotArchive: Codable, Sendable {
  let chatThreads: [ThreadProjection]
}

struct ThreadProjection: Codable, Sendable {
  let id: String

  let projectId: String?
  let title: String?
  let selectedModel: String?
  let createdAt: Date
  let updatedAt: Date
  let sortAt: Date
  let pinnedAt: Date?
  let pinOrder: String?
  let archived: Bool?
  let hidden: Bool?
  let muted: Bool?
  let renamedAt: Date?
  let modelSettings: [String: ThreadModelSetting]?
  let serviceTier: String?
  let computerUseHostId: String?
  let cloudBrowserEnabled: Bool?

  var thread: ChatThread {
    ChatThread(
      id: id, title: title ?? "", projectId: projectId,
      selectedModel: selectedModel,
      createdAt: createdAt, updatedAt: updatedAt, sortAt: sortAt,
      pinnedAt: pinnedAt, pinOrder: pinOrder, renamedAt: renamedAt,
      modelSettings: modelSettings ?? [:], serviceTier: serviceTier,
      computerUseHostId: computerUseHostId, cloudBrowserEnabled: cloudBrowserEnabled ?? false,
      isArchived: archived ?? false, isHidden: hidden ?? false, indicator: nil,
      isMuted: muted ?? false)
  }
}

struct ThreadEventsPage: Decodable, Sendable {
  let events: [ThreadEvent]
  let hasMore: Bool
}

struct ThreadEvent: Codable, Sendable {
  let id: String
  let seqId: Int
  let kind: ChatThreadChange.Kind
  let chatThreadId: String

  let projectId: String?
  let title: String?
  let selectedModel: String?
  let pinOrder: String?
  let hidden: Bool?
  let muted: Bool?
  let modelSettings: [String: ThreadModelSetting]?
  let modelSettingsPatch: ThreadModelSettingsPatch?
  let serviceTier: String?
  let computerUseHostId: String?
  let cloudBrowserEnabled: Bool?
  let createdAt: Date
  var change: ChatThreadChange {
    ChatThreadChange(
      kind: kind,
      chatThreadId: chatThreadId,
      projectId: projectId, title: title,
      selectedModel: selectedModel,
      pinOrder: pinOrder, hidden: hidden, muted: muted, modelSettings: modelSettings,
      modelSettingsPatch: modelSettingsPatch,
      serviceTier: serviceTier, computerUseHostId: computerUseHostId,
      cloudBrowserEnabled: cloudBrowserEnabled, createdAt: createdAt)
  }

}

struct ThreadMetadata: Decodable, Sendable {
  let id: String

  let title: String?
  let selectedModel: String?
  let computerUseHostId: String?
  let cloudBrowserEnabled: Bool
  let modelSettings: [String: ThreadModelSetting]?
  let serviceTier: String?
}

struct ThreadDetail: Decodable, Sendable {
  let cancellationRecoveryPending: Bool
}

public struct Indicators: Decodable, Sendable {
  public let threads: [String: ChatIndicator]
  public let unreadAt: [String: Date]

}

struct ThreadReadState: Decodable, Sendable {
  let lastReadAt: Date?
}

struct EventCursor: Decodable, Equatable, Sendable {
  let lastEventId: String?
  let lastSeqId: Int
  static let start = EventCursor(lastEventId: nil, lastSeqId: 0)

  var isValid: Bool { lastSeqId == 0 ? lastEventId == nil : lastSeqId > 0 && lastEventId != nil }
}

struct EventSnapshot: Decodable, Sendable {
  let url: URL
  let lastEventId: String?
  let lastSeqId: Int
  var cursor: EventCursor { EventCursor(lastEventId: lastEventId, lastSeqId: lastSeqId) }
}

struct EventRowsPage: Decodable, Sendable {
  let rows: [ChatEventRow]
  let cursor: EventCursor
  let hasMore: Bool
}

struct EventCatchUpResponse: Decodable, Sendable {
  let events: [String: [ChatEventRow]]
  let notFoundThreads: [String]
}

struct ChatEventRow: Decodable, Sendable {
  let id: String
  let chatThreadId: String
  let runId: String?
  let revokesEventId: String?
  let seqId: Int
  let createdAt: Date
  let eventType: ChatEventType
  let failureReason: String?
  let payload: ChatEvent.Payload?
  private let inputError: String?
  private let outputError: String?

  private enum CodingKeys: String, CodingKey {
    case id, chatThreadId, runId, revokesEventId, seqId, createdAt, eventType
    case failureReason, payload
  }
  private enum PayloadKeys: String, CodingKey { case error }

  init(from decoder: Decoder) throws {
    let values = try decoder.container(keyedBy: CodingKeys.self)
    id = try values.decode(String.self, forKey: .id)
    chatThreadId = try values.decode(String.self, forKey: .chatThreadId)
    runId = try values.decodeIfPresent(String.self, forKey: .runId)
    revokesEventId = try values.decodeIfPresent(String.self, forKey: .revokesEventId)
    seqId = try values.decode(Int.self, forKey: .seqId)
    createdAt = try values.decode(Date.self, forKey: .createdAt)
    eventType = try values.decode(ChatEventType.self, forKey: .eventType)
    failureReason = try values.decodeIfPresent(String.self, forKey: .failureReason)
    if eventType.isTerminal {
      payload = nil
    } else {
      payload = try values.decodeIfPresent(ChatEvent.Payload.self, forKey: .payload)
    }
    if eventType == .inputRejected || eventType == .outputError, payload != nil {
      let fields = try values.nestedContainer(keyedBy: PayloadKeys.self, forKey: .payload)
      let error = try fields.decodeIfPresent(String.self, forKey: .error)
      inputError = eventType == .inputRejected ? error : nil
      outputError = eventType == .outputError ? error : nil
    } else {
      inputError = nil
      outputError = nil
    }
  }

  var event: ChatEvent {
    ChatEvent(
      id: id, runId: runId, revokesEventId: revokesEventId,
      createdAt: createdAt, eventType: eventType, failureReason: failureReason, payload: payload,
      inputError: inputError, outputError: outputError)
  }
}

public struct SidebarFeatureSwitches: Codable, Sendable {
  public let enabled: Set<String>

  public init(enabled: Set<String> = []) {
    self.enabled = enabled
  }

  public func isEnabled(_ key: String) -> Bool {
    enabled.contains(key)
  }

  public var effectiveSwitches: [String: Bool] {
    Dictionary(uniqueKeysWithValues: enabled.map { ($0, true) })
  }

  public var stacksChatImages: Bool { enabled.contains("iosChatImageStacks") }
  public var canLinkSubscriptions: Bool { enabled.contains("subscriptionLinkingEntry") }
  public var usesRemoteDevices: Bool { enabled.contains("remoteDevices") }
  public var followsTasksInLiveActivity: Bool { enabled.contains("iosLiveActivities") }

  private enum CodingKeys: String, CodingKey {
    case enabled
    case effectiveSwitches
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    if let enabled = try container.decodeIfPresent([String].self, forKey: .enabled) {
      self.enabled = Set(enabled)
    } else {
      // Preserve cached SQLite snapshots written before migrating to /api/feature-switches/enabled.
      let legacy = try container.decode([String: Bool].self, forKey: .effectiveSwitches)
      self.enabled = Set(legacy.compactMap { $0.value ? $0.key : nil })
    }
  }

  public func encode(to encoder: Encoder) throws {
    var container = encoder.container(keyedBy: CodingKeys.self)
    try container.encode(enabled.sorted(), forKey: .enabled)
  }
}

struct CreatedThread: Decodable, Sendable {
  let id: String
  let title: String?
  let createdAt: Date
  let selectedModel: String?
}

struct ConnectorSelections: Decodable, Sendable {
  let selections: [Selection]
  struct Selection: Decodable, Sendable {
    let target: Target
  }
  enum Target: Codable, Sendable {
    case builtin(String)
    case custom(String)
    private enum CodingKeys: String, CodingKey { case kind, connectorSlug, customConnectorId }

    init(from decoder: Decoder) throws {
      let container = try decoder.container(keyedBy: CodingKeys.self)
      switch try container.decode(String.self, forKey: .kind) {
      case "builtin": self = .builtin(try container.decode(String.self, forKey: .connectorSlug))
      case "custom": self = .custom(try container.decode(String.self, forKey: .customConnectorId))
      default:
        throw DecodingError.dataCorruptedError(
          forKey: .kind, in: container, debugDescription: "Unknown connector target")
      }
    }

    func encode(to encoder: Encoder) throws {
      var container = encoder.container(keyedBy: CodingKeys.self)
      switch self {
      case .builtin(let slug):
        try container.encode("builtin", forKey: .kind)
        try container.encode(slug, forKey: .connectorSlug)
      case .custom(let id):
        try container.encode("custom", forKey: .kind)
        try container.encode(id, forKey: .customConnectorId)
      }
    }
  }
}

/// The send route never returns a run: the input is queued and its run (or
/// `input.rejected`) arrives later through the thread's event rows.
struct ChatSendResponse: Decodable, Sendable {
  let threadId: String
}
