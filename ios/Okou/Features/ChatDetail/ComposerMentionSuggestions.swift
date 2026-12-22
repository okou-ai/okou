import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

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

/// Mount the shared directory read only while a mention menu is open. No host probes or
/// access mutations are needed to name a computer.
struct ComputerMentionMenu: View {
  let menu: ComposerMentionMenu
  let resources: RemoteDeviceResources
  @LoadableValue private var directory: Loadable<[ChatRemoteDevice]>

  init(menu: ComposerMentionMenu, resources: RemoteDeviceResources) {
    self.menu = menu
    self.resources = resources
    _directory = LoadableValue(task: resources.directory)
  }

  var body: some View {
    menu.content(directory: directory, retry: resources.refresh)
  }
}

struct ComposerMentionMenu: View {
  let editor: ComposerEditor
  let source: ComposerMentionSource
  let availableHeight: CGFloat

  var body: some View { content(directory: .hasData([]), retry: nil) }

  func content(directory: Loadable<[ChatRemoteDevice]>, retry: (() -> Void)?) -> some View {
    let query = editor.mentionQuery ?? ""
    let suggestions = source.suggestions(for: query, devices: directory.data ?? [])
    let mixed = suggestions.contains(where: \.isComputer)
    let title: LocalizedStringKey =
      mixed
      ? "\(computerText("Chats and computers"))" : (query.isEmpty ? "Search chats…" : "Chats")
    return OkouSuggestionPanel(
      title: title, availableHeight: availableHeight,
      dismissLabel: "\(computerText("Dismiss suggestions"))", dismissIdentifier: "dismiss-mentions",
      dismiss: editor.dismissMentions
    ) { height in
      VStack(alignment: .leading, spacing: 0) {
        if case .hasError = directory, let retry {
          Button(action: retry) {
            Label(computerText("Couldn’t load computers. Retry"), okouSymbol: "refresh-cw")
              .font(.okou(.footnote))
          }
          .padding(.horizontal, OkouSpace.lg)
          .frame(minHeight: OkouControl.minimumTarget)
        }
        if !suggestions.isEmpty {
          ComposerSuggestionTable(
            items: rows(suggestions, mixed: mixed),
            selectedIndex: editor.selectedMentionIndex,
            maximumHeight: min(OkouControl.suggestionListHeight, height),
            accessibilityIdentifier: "mention-suggestions",
            activate: { id in
              guard let suggestion = suggestions.first(where: { "mention-" + $0.id == id }) else {
                return
              }
              editor.insertMention(suggestion)
            },
            didDisplay: { owner in
              editor.registerMentions(owner, query: query, suggestions: suggestions)
            },
            didDismantle: editor.unregisterMentions
          )
          .id(query)
        } else if case .loading = directory {
          ProgressView().frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
        } else if case .hasData = directory {
          Text(
            retry == nil
              ? String(localized: "No matching chats")
              : computerText("No matching chats or computers")
          )
          .font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
          .padding(OkouSpace.lg)
        }
      }
    }
    .accessibilityIdentifier("mention-menu")
  }

  private func rows(_ suggestions: [ComposerMentionSuggestion], mixed: Bool)
    -> [ComposerSuggestionItem]
  {
    let names = Dictionary(grouping: suggestions.filter(\.isComputer)) { $0.title.lowercased() }
    return suggestions.map { suggestion in
      let computer = suggestion.isComputer
      let duplicate = computer && (names[suggestion.title.lowercased()]?.count ?? 0) > 1
      let suffix = duplicate ? String(suggestion.referenceID.suffix(6)) : nil
      return ComposerSuggestionItem(
        id: "mention-" + suggestion.id, title: suggestion.title,
        icon: mixed ? (computer ? "monitor" : "message-circle") : nil,
        command: suffix,
        accessibilityLabel: computer
          ? computerText("Computer: \(suggestion.title)") + (suffix.map { ", " + $0 } ?? "")
          : String(localized: "Chat: \(suggestion.title)"),
        accessibilityHint: computer
          ? computerText("Inserts this computer into your message")
          : String(localized: "Inserts this chat into your message"))
    }
  }
}
