import ChatData
import ChatDomain
import Foundation

/// Workspace chat references, independent of the sidebar's current filter.
struct ComposerMentionSource: Equatable {
  let threads: [ChatThread]

  func suggestions(for query: String, devices: [ChatRemoteDevice] = [])
    -> [ComposerMentionSuggestion]
  {
    let query = query.lowercased()
    func matches(_ title: String) -> Bool {
      !title.isEmpty && (query.isEmpty || title.lowercased().contains(query))
    }
    // The PWA reducer orders pinned chats first, then activity and ID; it does
    // not apply the sidebar's fractional pin ranking to mention suggestions.
    let chats = ChatThreadReplay.replay(snapshot: threads, events: []).filter {
      matches($0.title)
    }.prefix(25).map { thread in
      ComposerMentionSuggestion(referenceID: thread.id, title: thread.title)
    }
    let computers = devices.filter { device in
      matches(device.displayName) && device.connections.contains { $0.kind == .desktop }
        && !device.connections.contains { $0.hostKind == .android }
    }.map { device in
      ComposerMentionSuggestion(
        referenceID: device.id.uuidString.lowercased(), title: device.displayName, isComputer: true)
    }
    guard !computers.isEmpty else { return chats }
    // Show both sources on the first page without losing the rest of the native chat list.
    var combined = chats
    combined.insert(contentsOf: computers, at: min(3, chats.count))
    guard !query.isEmpty else { return combined }
    return combined.filter { $0.title.lowercased().hasPrefix(query) }
      + combined.filter { !$0.title.lowercased().hasPrefix(query) }
  }
}

struct ComposerMentionSuggestion: Equatable, Identifiable {
  let referenceID: String
  let title: String
  var isComputer = false
  var id: String { (isComputer ? "computer-" : "chat-") + referenceID }
  var part: MessageJSON {
    if isComputer {
      return .object([
        "type": .string("remote_device"), "deviceId": .string(referenceID),
        "nameSnapshot": .string(title)
      ])
    }
    return .object([
      "type": .string("chat_thread"), "threadId": .string(referenceID),
      "titleSnapshot": .string(title)
    ])
  }
}
