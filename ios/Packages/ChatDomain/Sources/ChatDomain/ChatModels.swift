import Foundation

public struct ChatThread: Identifiable, Equatable, Sendable {
  public let id: String

  public var projectId: String?
  public var title: String
  public var selectedModel: String?
  public var createdAt: Date
  public var updatedAt: Date
  public var sortAt: Date
  public var pinnedAt: Date?
  public var pinOrder: String?
  public var renamedAt: Date?
  public var modelSettings: [String: ThreadModelSetting] = [:]
  public var serviceTier: String?
  public var computerUseHostId: String?
  public var cloudBrowserEnabled = false
  public var isArchived = false
  public var isHidden = false
  public var indicator: ChatIndicator?
  public var unreadAt: Date?
  public var hasDraft: Bool
  public var isMuted: Bool
  public var isUnread: Bool { unreadAt != nil && !isMuted }

  public init(
    id: String,
    title: String,
    projectId: String? = nil,
    selectedModel: String? = nil,
    createdAt: Date,
    updatedAt: Date,
    sortAt: Date,
    pinnedAt: Date? = nil,
    pinOrder: String? = nil,
    renamedAt: Date? = nil,
    modelSettings: [String: ThreadModelSetting] = [:],
    serviceTier: String? = nil,
    computerUseHostId: String? = nil,
    cloudBrowserEnabled: Bool = false,
    isArchived: Bool = false,
    isHidden: Bool = false,
    indicator: ChatIndicator? = nil,
    unreadAt: Date? = nil,
    isMuted: Bool = false,
    hasDraft: Bool = false
  ) {
    self.id = id
    self.projectId = projectId
    self.title = title
    self.selectedModel = selectedModel
    self.createdAt = createdAt
    self.updatedAt = updatedAt
    self.sortAt = sortAt
    self.pinnedAt = pinnedAt
    self.pinOrder = pinOrder
    self.renamedAt = renamedAt
    self.modelSettings = modelSettings
    self.serviceTier = serviceTier
    self.computerUseHostId = computerUseHostId
    self.cloudBrowserEnabled = cloudBrowserEnabled
    self.isArchived = isArchived
    self.isHidden = isHidden
    self.indicator = indicator
    self.unreadAt = unreadAt
    self.isMuted = isMuted
    self.hasDraft = hasDraft
  }

  public var displayTitle: String { title.isEmpty ? "New chat" : title }
}

public enum ChatIndicator: String, Decodable, Sendable {
  case active, unread
}

/// Durable file identity and display snapshots; temporary download URLs never enter history.
public struct ChatMessageAttachment: Equatable, Identifiable, Sendable {
  public let id: String
  public let filename: String
  public let contentType: String
  public let size: Int?
  public let isVoiceRecording: Bool

  public init(
    id: String, filename: String, contentType: String, size: Int? = nil,
    isVoiceRecording: Bool = false
  ) {
    self.id = id
    self.filename = filename
    self.contentType = contentType
    self.size = size
    self.isVoiceRecording = isVoiceRecording
  }
}

public struct ChatMessage: Identifiable, Equatable, Sendable {
  public enum Role: String, Sendable { case user, assistant, system }

  public let id: String
  public let role: Role
  public let text: String
  public let attachments: [ChatMessageAttachment]
  public let createdAt: Date
  public let runID: String?
  public let isQueued: Bool
  public let isError: Bool
  public let userMessage: ChatUserMessage?
  public let inputError: String?
  public let modelChange: ChatModelChange?
  public var copyText: String { userMessage?.displayText ?? text }
  public let failure: ChatFailure?
  public var isCancelled: Bool { role == .system && !isError && failure == nil }

  public init(
    id: String,
    role: Role,
    text: String,
    attachments: [ChatMessageAttachment] = [],
    createdAt: Date,
    runID: String? = nil,
    isQueued: Bool,
    isError: Bool,
    userMessage: ChatUserMessage? = nil, inputError: String? = nil,
    modelChange: ChatModelChange? = nil,
    failure: ChatFailure? = nil
  ) {
    self.id = id
    self.role = role
    self.text = text
    self.attachments = attachments
    self.createdAt = createdAt
    self.runID = runID
    self.isQueued = isQueued
    self.isError = isError
    self.userMessage = userMessage
    self.inputError = inputError
    self.modelChange = modelChange
    self.failure = failure
  }
}

public enum ChatExecutionState: String, Equatable, Sendable {
  case idle, queued, running, stopping, completed, failed, cancelled

  public var isActive: Bool {
    switch self {
    case .queued, .running, .stopping: true
    case .idle, .completed, .failed, .cancelled: false
    }
  }

  public var label: String {
    switch self {
    case .idle: "Ready"
    case .queued: "Waiting in queue..."
    case .running: "Thinking..."
    case .stopping: "Stopping"
    case .completed: "Completed"
    case .failed: "Failed"
    case .cancelled: "Stopped"
    }
  }
}

/// Delivery of an original chat input, independent of the outcome of a run that consumed it.
public enum ChatInputReceipt: Equatable, Sendable {
  case sent, rejected, revoked
}

public struct ChatHistory: Equatable, Sendable {
  /// The final terminal in event order and the time covered by that prefix.
  public struct ReadBoundary: Equatable, Sendable {
    public let eventID: String
    public let watermark: Date

    init?(terminals: [ChatEvent]) {
      guard let last = terminals.last, let latest = terminals.lazy.map(\.createdAt).max() else {
        return nil
      }
      eventID = last.id
      watermark = latest
    }
  }

  public let messages: [ChatMessage]
  public let workSections: [ChatWorkSection]
  public private(set) var executionState: ChatExecutionState
  public private(set) var activeRunIDs: [String]
  public let latestRunID: String?
  public private(set) var activityRunID: String?
  public private(set) var queuedEventIDs: [String]
  public var persistedEventIDs: Set<String> = []
  public let inputReceipts: [String: ChatInputReceipt]
  public let readBoundary: ReadBoundary?
  public let latestFailureID: String?
  public let retiredFailureIDs: Set<String>
  public let completion: ChatRunCompletion?
  /// The latest visible user input once its run completed: the key of its recommended follow-up.
  public let latestCompletedUserEventID: String?
  public let terminatedRunIDs: Set<String>
  public let runUsageAnchors: [String: String]
  let sharePromptIDsByAnswer: [String: [String]]

  public init(
    messages: [ChatMessage],
    executionState: ChatExecutionState,
    activeRunIDs: [String],
    activityRunID: String? = nil,
    latestRunID: String? = nil,
    queuedEventIDs: [String],
    persistedEventIDs: Set<String> = [],
    inputReceipts: [String: ChatInputReceipt] = [:],
    workSections: [ChatWorkSection] = [],
    readBoundary: ReadBoundary? = nil,
    latestFailureID: String? = nil,
    retiredFailureIDs: Set<String> = [],
    completion: ChatRunCompletion? = nil,
    latestCompletedUserEventID: String? = nil,
    terminatedRunIDs: Set<String> = [],
    runUsageAnchors: [String: String] = [:],
    sharePromptIDsByAnswer: [String: [String]] = [:]
  ) {
    self.messages = messages
    self.workSections = workSections
    self.readBoundary = readBoundary
    self.latestFailureID = latestFailureID
    self.retiredFailureIDs = retiredFailureIDs
    self.completion = completion
    self.latestCompletedUserEventID = latestCompletedUserEventID
    self.terminatedRunIDs = terminatedRunIDs
    self.runUsageAnchors = runUsageAnchors
    self.sharePromptIDsByAnswer = sharePromptIDsByAnswer
    self.executionState = executionState
    self.activeRunIDs = activeRunIDs
    self.activityRunID = activityRunID
    self.latestRunID = latestRunID
    self.queuedEventIDs = queuedEventIDs
    self.persistedEventIDs = persistedEventIDs
    self.inputReceipts = inputReceipts
  }

  public func interrupting(_ runIDs: Set<String>) -> ChatHistory {
    stopping(runs: runIDs, queued: [])
  }

  public func stopping(runs runIDs: Set<String>, queued eventIDs: Set<String>) -> ChatHistory {
    let stopsRuns = activeRunIDs.contains(where: runIDs.contains)
    let stopsQueued = queuedEventIDs.contains(where: eventIDs.contains)
    guard stopsRuns || stopsQueued else { return self }
    var result = self
    result.activeRunIDs.removeAll(where: runIDs.contains)
    result.queuedEventIDs.removeAll(where: eventIDs.contains)
    if result.activeRunIDs.isEmpty {
      result.executionState = result.queuedEventIDs.isEmpty ? .idle : .queued
      result.activityRunID = nil
    } else if let activityRunID, runIDs.contains(activityRunID) {
      result.activityRunID = nil
    }
    return result
  }

  public static let empty = ChatHistory(
    messages: [], executionState: .idle, activeRunIDs: [], queuedEventIDs: [])
  public var canStop: Bool { !activeRunIDs.isEmpty || !queuedEventIDs.isEmpty }
}

/// One contiguous run phase, bounded by user inputs rather than the run's lifetime.
public struct ChatWorkSection: Equatable, Identifiable, Sendable {
  public let id: String
  public let anchorMessageID: String
  public let hiddenMessageIDs: [String]
  public let stepCount: Int
  public let startTime: Date
  public let endTime: Date?

  public var isCollapsible: Bool { stepCount > 0 }
}

public struct SendReceipt: Sendable {
  public let threadID: String
  public let clientEventID: String

  public init(
    threadID: String,
    clientEventID: String
  ) {
    self.threadID = threadID
    self.clientEventID = clientEventID
  }
}

public enum ChatError: LocalizedError, Sendable {
  case composerUnavailable
  case invalidContract(String)
  case settingsChanged
  case operationInProgress
  case sendUncertain(String)

  public var errorDescription: String? {
    switch self {
    case .composerUnavailable:
      "The workspace draft is still loading. Try again in a moment."
    case .invalidContract(let detail):
      "Chat data could not be read. Refresh or update Okou. \(detail)"
    case .settingsChanged:
      "Chat settings changed while preparing your message. Refresh and try again."
    case .operationInProgress:
      "Another chat action is still in progress. Wait for it to finish."
    case .sendUncertain(let detail):
      "The message may have been accepted. Refresh this chat before sending again. \(detail)"
    }
  }
}
