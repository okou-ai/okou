import CCStateSwiftUI
import ChatData
import SwiftUI

/// Search artifacts independently of the connected folder. Never display a previous
/// request's rows during a transition, even if its network read just completed.
struct WorkspaceMentionMenu: View {
  let draft: ComposerDraftStore
  let source: ComposerMentionSource
  let devices: RemoteDeviceResources?
  let directory: WorkspaceArtifactDirectory?
  let availableHeight: CGFloat
  @LoadableValue private var artifacts: Loadable<ComposerMentionSearch.ArtifactMatches>
  @LoadableValue private var files: Loadable<ComposerMentionSearch.Matches>

  init(
    draft: ComposerDraftStore, source: ComposerMentionSource, devices: RemoteDeviceResources?,
    directory: WorkspaceArtifactDirectory?, availableHeight: CGFloat
  ) {
    self.draft = draft
    self.source = source
    self.devices = devices
    self.directory = directory
    self.availableHeight = availableHeight
    _artifacts = LoadableValue(task: draft.mentionSearch.artifacts)
    _files = LoadableValue(task: draft.mentionSearch.files)
  }

  var body: some View {
    let keyword = draft.editor.mentionQuery
    let artifactRequest = directory.flatMap { directory in
      keyword.map {
        ComposerMentionSearch.ArtifactRequest(
          keyword: $0, threads: source.threads, directory: directory)
      }
    }
    let request = keyword.flatMap { source.request(for: $0) }
    let menu = ComposerMentionMenu(
      editor: draft.editor, source: source, availableHeight: availableHeight,
      artifacts: artifacts.data?.request == artifactRequest ? artifacts.data?.values ?? [] : [],
      files: files.data?.request == request ? files.data?.values ?? [] : [],
      loading: artifacts.state == .loading || (request != nil && files.state == .loading))
    Group {
      if let devices {
        ComputerMentionMenu(menu: menu, resources: devices)
      } else {
        menu
      }
    }
    .onChange(of: artifactRequest, initial: true) { _, next in
      draft.mentionSearch.updateArtifacts(next)
    }
    .onChange(of: request, initial: true) { _, next in draft.mentionSearch.updateFiles(next) }
    .onDisappear {
      draft.mentionSearch.updateArtifacts(nil)
      draft.mentionSearch.updateFiles(nil)
    }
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
  let artifacts: [ComposerMentionSuggestion]
  let files: [ComposerMentionSuggestion]
  let loading: Bool

  var body: some View { content(directory: .hasData([]), retry: nil) }

  func content(directory: Loadable<[ChatRemoteDevice]>, retry: (() -> Void)?) -> some View {
    let query = editor.mentionQuery ?? ""
    let suggestions = source.suggestions(
      for: query, devices: directory.data ?? [], artifacts: artifacts, files: files)
    return OkouSuggestionPanel(availableHeight: availableHeight) { height in
      VStack(alignment: .leading, spacing: 0) {
        if case .hasError = directory, let retry {
          Button(action: retry) {
            Label(computerText("Couldn’t load computers. Retry"), okouSymbol: "refresh-cw")
              .font(.okou(.footnote))
          }
          .padding(.horizontal, OkouSpace.lg)
          .frame(minHeight: OkouControl.minimumTarget)
          .okouHoverEffect()
        }
        if !suggestions.isEmpty {
          ComposerSuggestionTable(
            items: rows(suggestions),
            selectedIndex: editor.selectedMentionIndex(in: suggestions),
            maximumHeight: min(OkouControl.suggestionListHeight, max(0, height - OkouSpace.sm)),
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
          .padding(.top, OkouSpace.sm)
        } else if loading || directory.state == .loading {
          ProgressView().frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
        } else if case .hasData = directory {
          Text("No results")
            .font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
            .padding(OkouSpace.lg)
        }
      }
    }
    .accessibilityIdentifier("mention-menu")
    .accessibilityAction(.escape, editor.dismissMentions)
  }

  private func rows(_ suggestions: [ComposerMentionSuggestion]) -> [ComposerSuggestionItem] {
    let computers = suggestions.filter { $0.kind == .computer }
    let names = Dictionary(grouping: computers) { $0.title.lowercased() }
    return suggestions.map { suggestion in
      let duplicate =
        suggestion.kind == .computer && (names[suggestion.title.lowercased()]?.count ?? 0) > 1
      let suffix = duplicate ? String(suggestion.referenceID.suffix(6)) : nil
      let label: String
      let hint: String
      switch suggestion.kind {
      case .computer:
        label = computerText("Computer: \(suggestion.title)") + (suffix.map { ", " + $0 } ?? "")
        hint = computerText("Inserts this computer into your message")
      case .chat:
        label = String(localized: "Chat: \(suggestion.title)")
        hint = String(localized: "Inserts this chat into your message")
      case .artifact:
        label = String(localized: "Artifacts") + ", " + suggestion.title
        hint = ""
      case .file:
        label = String(localized: "File") + ", " + suggestion.title
        hint = ""
      case .directory:
        label = computerText("Folder") + ", " + suggestion.title
        hint = ""
      }
      return ComposerSuggestionItem(
        id: "mention-" + suggestion.id, title: suggestion.title, icon: suggestion.kind.icon,
        detail: suggestion.detail, command: suffix,
        accessibilityLabel: [label, suggestion.detail].compactMap { $0 }.joined(separator: ", "),
        accessibilityHint: hint)
    }
  }
}
