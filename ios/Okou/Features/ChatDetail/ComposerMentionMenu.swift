import CCStateSwiftUI
import ChatData
import SwiftUI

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
