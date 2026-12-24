import ChatData
import ChatDomain
import Foundation

/// Match Web's workspace-wide sources and restrict project contents to the active composer.
struct ComposerMentionSource: Equatable {
  struct Request: Equatable, Sendable {
    let project: ChatProject
    let threadID: String?
    let query: String
  }

  let threads: [ChatThread]
  var projects: [ChatProject] = []
  var projectID: String?
  var threadID: String?

  private var activeProject: ChatProject? {
    let activeID: String?
    if let threadID {
      activeID = threads.first { $0.id == threadID && !$0.isHidden }?.projectId
    } else {
      activeID = projectID
    }
    return projects.first { $0.id == activeID }
  }

  var skillProjectID: String? {
    guard let project = activeProject, project.connectionId != nil, project.path != nil,
      threadID != nil || !project.isArchived
    else { return nil }
    return project.id
  }

  func request(for query: String) -> Request? {
    guard let project = activeProject else { return nil }
    let anchor = threadID ?? threads.first { $0.projectId == project.id && !$0.isHidden }?.id
    return .init(project: project, threadID: anchor, query: query)
  }

  func suggestions(
    for query: String, devices: [ChatRemoteDevice] = [],
    artifacts: [ComposerMentionSuggestion] = [], files: [ComposerMentionSuggestion] = []
  ) -> [ComposerMentionSuggestion] {
    let needle = query.lowercased()
    // Keep input order within each rank. Prefix matches win even across source boundaries.
    func ranked(_ rows: some Sequence<ComposerMentionSuggestion>, limit: Int = 3)
      -> [ComposerMentionSuggestion]
    {
      var prefix: [ComposerMentionSuggestion] = []
      var other: [ComposerMentionSuggestion] = []
      for row in rows where !row.title.isEmpty {
        let title = row.title.lowercased()
        if needle.isEmpty || title.hasPrefix(needle) {
          prefix.append(row)
          if prefix.count == limit { break }
        } else if other.count < limit, title.contains(needle) {
          other.append(row)
        }
      }
      return prefix + other.prefix(limit - prefix.count)
    }

    let projectRows = ranked(
      projects.lazy.map {
        ComposerMentionSuggestion(referenceID: $0.id, title: $0.name, kind: .project)
      })
    let chats = ranked(
      ChatThreadReplay.replay(snapshot: threads, events: []).lazy.map {
        ComposerMentionSuggestion(referenceID: $0.id, title: $0.title, kind: .chat)
      }
    ).map { row in
      var row = row
      if let id = threads.first(where: { $0.id == row.referenceID })?.projectId {
        row.detail = projects.first { $0.id == id }?.name
      }
      return row
    }
    let computers = ranked(
      devices.lazy.filter { device in
        !device.connections.isEmpty
          && !device.connections.contains { $0.resolvedKind == .android }
      }.map { device in
        ComposerMentionSuggestion(
          referenceID: device.id.uuidString.lowercased(), title: device.displayName, kind: .computer
        )
      })
    let matches = ranked(projectRows + chats + computers + ranked(artifacts), limit: 9)
    return Array((files.prefix(8) + matches).prefix(9))
  }
}

struct ComposerMentionSuggestion: Equatable, Identifiable, Sendable {
  enum Kind: String, Sendable {
    case project, chat, computer, artifact, file, directory

    var icon: String {
      switch self {
      case .project, .directory: "folder"
      case .chat: "message-circle"
      case .computer: "monitor"
      case .artifact: "package"
      case .file: "file-text"
      }
    }
  }

  let referenceID: String
  let title: String
  let kind: Kind
  var detail: String?
  var id: String {
    let key = kind.rawValue + "-" + referenceID
    return kind == .file || kind == .directory ? key + ":" + title : key
  }

  var part: MessageJSON {
    switch kind {
    case .project:
      .object([
        "type": .string("project"), "projectId": .string(referenceID),
        "nameSnapshot": .string(title)
      ])
    case .chat:
      .object([
        "type": .string("chat_thread"), "threadId": .string(referenceID),
        "titleSnapshot": .string(title)
      ])
    case .computer:
      .object([
        "type": .string("remote_device"), "deviceId": .string(referenceID),
        "nameSnapshot": .string(title)
      ])
    case .artifact:
      .object([
        "type": .string("artifact"), "artifactId": .string(referenceID),
        "titleSnapshot": .string(title)
      ])
    case .file, .directory:
      .object([
        "type": .string("workspace_file"), "workspaceId": .string(referenceID),
        "path": .string(title), "entryKind": .string(kind.rawValue)
      ])
    }
  }
}
