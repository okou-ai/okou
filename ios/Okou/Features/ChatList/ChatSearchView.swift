import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Workspace search in the app's native sheet, with the field focused on opening. Under the
/// field the web's filter row (`ThreeColumnSearchDialog`): All, Chats, Messages,
/// Workflows and Artifacts. A chat or message opens its chat; a workflow starts a chat with `/name` in the draft; an artifact opens in the app's preview.
struct ChatSearchView: View {
  let workspace: WorkspaceStore
  var showsArchived = false
  let didOpen: () -> Void
  let openWorkflow: (ChatSearchWorkflow) -> Void

  var body: some View {
    StoreProvider(workspace.search.stateStore) {
      ChatSearchContent(
        workspace: workspace, showsArchived: showsArchived, didOpen: didOpen,
        openWorkflow: openWorkflow
      )
      .id(ObjectIdentifier(workspace.search))
    }
  }
}

extension ChatSearchResult {
  /// Color emoji ignore bold weight. Tint only matched graphemes, leaving adjacent text and
  /// unmatched emoji in the same excerpt alone.
  @MainActor var displaySnippet: AttributedString {
    var result = snippet
    for run in snippet.runs where run.inlinePresentationIntent == .stronglyEmphasized {
      let characters = snippet[run.range].characters
      for index in characters.indices {
        let scalars = characters[index].unicodeScalars
        guard
          scalars.contains(where: {
            $0.properties.isEmojiPresentation || $0 == "\u{FE0F}" || $0 == "\u{20E3}"
          })
        else { continue }
        result[index..<characters.index(after: index)].backgroundColor = OkouColor.brandSubtle
      }
    }
    return result
  }
}

/// List status observes the workspace's original list read, not a search copy.
private struct ChatSearchListReadStatus: View {
  let list: ThreadListStore

  var body: some View {
    StoreProvider(list.stateStore) {
      ChatSearchListReadStatusContent(list: list)
        .id(ObjectIdentifier(list))
    }
  }
}

private struct ChatSearchListReadStatusContent: View {
  let list: ThreadListStore
  @LoadableValue private var read: Loadable<Void>
  @ResolvedValue private var threads: [ChatThread]?
  @ResolvedValue private var status: ThreadListStore.Status?
  @ResolvedValue private var mutations: ThreadListMutations.Activity?

  init(list: ThreadListStore) {
    self.list = list
    _read = LoadableValue(task: list.listValue)
    _threads = ResolvedValue(list.threadsValue)
    _status = ResolvedValue(list.statusValue)
    _mutations = ResolvedValue(list.mutationsValue)
  }

  var body: some View {
    if read.state == .loading && (threads ?? list.threads).isEmpty {
      OkouLoadingRow("Loading chats…")
    } else if let error = read.error?.localizedDescription
      ?? (mutations ?? list.mutations).actionError ?? (status ?? list.status).syncError
    {
      OkouLoadErrorRow(message: error, actionTitle: "Reload chats") {
        await list.refresh()
      }
    }
  }
}

private struct ChatSearchContent: View {
  @Environment(\.workflowAsSkills) private var confirmedAsSkills
  @LoadableValue private var switches: Loadable<SidebarFeatureSwitches>
  private var asSkills: Bool { switches.data?.workflowAsSkills ?? confirmedAsSkills }

  enum Scope: CaseIterable, Hashable {
    case all, chats, messages, workflows, artifacts

    func title(asSkills: Bool) -> LocalizedStringKey {
      switch self {
      case .all: "All"
      case .chats: "Chats"
      case .messages: "Messages"
      case .workflows:
        asSkills ? "\(String(localized: "Skills", table: "ComposerSkills"))" : "Workflows"
      case .artifacts: "Artifacts"
      }
    }
  }

  let workspace: WorkspaceStore
  var showsArchived = false
  let didOpen: () -> Void
  let openWorkflow: (ChatSearchWorkflow) -> Void
  @LoadableValue private var messageResults: Loadable<[ChatSearchResult]>
  @LoadableValue private var workflowResults: Loadable<[ChatSearchWorkflow]>
  @LoadableValue private var artifactResults: Loadable<[ChatSearchArtifact]>
  /// The field's text, its keyword and the opening error, kept in the workspace session's Store.
  @ResolvedValue private var resolvedField: ChatSearchStore.Field?
  /// The chats displayed in the sidebar, including pending reads.
  @ResolvedValue private var resolvedThreads: [ChatThread]?

  init(
    workspace: WorkspaceStore, showsArchived: Bool, didOpen: @escaping () -> Void,
    openWorkflow: @escaping (ChatSearchWorkflow) -> Void
  ) {
    self.workspace = workspace
    self.showsArchived = showsArchived
    self.didOpen = didOpen
    self.openWorkflow = openWorkflow
    _switches = LoadableValue(task: workspace.search.featureSwitches)
    _messageResults = LoadableValue(task: workspace.search.messagesValue)
    _workflowResults = LoadableValue(task: workspace.search.workflowsValue)
    _artifactResults = LoadableValue(task: workspace.search.artifactsValue)
    _resolvedField = ResolvedValue(workspace.search.field)
    _resolvedThreads = ResolvedValue(workspace.list.displayedThreadsValue)
  }

  @Environment(\.openURL) private var openURL
  @State private var openingID: String?
  @State private var scope = Scope.all
  private var search: ChatSearchStore { workspace.search }
  /// This render's search input, with the synchronous value for a first render.
  private var field: ChatSearchStore.Field { resolvedField ?? search.currentField }
  private var threads: [ChatThread] { resolvedThreads ?? workspace.list.displayedThreads }

  private var messages: [ChatSearchResult] { messageResults.data ?? [] }
  private var workflows: [ChatSearchWorkflow] { workflowResults.data ?? [] }
  private var artifacts: [ChatSearchArtifact] { artifactResults.data ?? [] }
  private var isLoadingMessages: Bool { messageResults.state == .loading }
  private var isLoadingWorkflows: Bool { workflowResults.state == .loading }
  private var isLoadingArtifacts: Bool { artifactResults.state == .loading }
  private var messageError: String? { messageResults.error?.localizedDescription }
  private var workflowsError: String? { workflowResults.error?.localizedDescription }
  private var artifactsError: String? { artifactResults.error?.localizedDescription }

  private var titleThreads: [ChatThread] {
    field.keyword.isEmpty
      ? ThreadListStore.threads(
        threads, archived: showsArchived, onlyUnread: workspace.sidebar.filter == .unread)
      : threads
  }

  private func shows(_ section: Scope) -> Bool { scope == .all || scope == section }

  var body: some View {
    let titles = ChatSearchStore.titleResults(in: titleThreads, keyword: field.keyword)
    NavigationStack {
      OkouSearchPage(
        text: Binding(get: { field.query }, set: { search.updateQuery($0) }),
        prompt: "Search", close: { search.dismiss() },
        filters: {
          // On the search field's and the rows' leading edge.
          OkouChipRail(inset: OkouSpace.lg) {
            ForEach(Scope.allCases, id: \.self) { item in
              OkouChip(title: Text(item.title(asSkills: asSkills)), isSelected: scope == item) {
                scope = item
              }
            }
          }
        },
        results: {
          results(titles: titles)
        },
        empty: {
          emptyState(hasTitles: !titles.isEmpty)
        }
      )
      .messageArtifactPreview(
        viewer: workspace.searchArtifacts, markdown: workspace.messageMarkdown)
    }
  }

  @ViewBuilder
  private func results(titles: [ChatThread]) -> some View {
    ChatSearchListReadStatus(list: workspace.list)
    if let error = field.openingError {
      Text(error).foregroundStyle(OkouColor.mutedForeground)
    }
    if shows(.chats), !titles.isEmpty {
      Section {
        sectionTitle {
          Text(field.keyword.isEmpty ? LocalizedStringKey("Recent chats") : "Chats")
            .okouSectionHeader()
        }
        ForEach(titles) { thread in
          resultButton(threadID: thread.id) {
            Text(thread.displayTitle).lineLimit(1)
          }
        }
      }
    }
    if shows(.messages), !field.keyword.isEmpty { messagesSection }
    if shows(.workflows) { workflowsSection }
    if shows(.artifacts) { artifactsSection }
  }

  /// Only when there is something to show: a match, the search running, or its error. No
  /// matches anywhere is one empty state for the page (`emptyState`), not an empty section.
  @ViewBuilder
  private var messagesSection: some View {
    if !messages.isEmpty || isLoadingMessages || messageError != nil {
      Section {
        sectionTitle { Text("Messages").okouSectionHeader() }
        // One row per chat: several matches in the same chat are counted, not repeated.
        ForEach(messageGroups, id: \.result.chatThreadId) { group in
          resultButton(threadID: group.result.chatThreadId) {
            VStack(alignment: .leading, spacing: OkouSpace.xs) {
              Text(
                threads.first { $0.id == group.result.chatThreadId }?
                  .displayTitle ?? String(localized: "New Chat")
              )
              .lineLimit(1)
              Text(group.result.displaySnippet).font(.okou(.subheadline)).foregroundStyle(
                OkouColor.mutedForeground
              ).lineLimit(2)
              HStack(spacing: OkouSpace.xs) {
                Text(group.result.matchedMessage.createdAt, style: .date)
                if group.count > 1 {
                  Text(verbatim: "·")
                  Text("\(group.count) matches")
                }
              }
              .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
            }
          }
          .accessibilityIdentifier("search-message-\(group.result.id)")
        }
        if isLoadingMessages {
          OkouLoadingRow("Searching messages…")
        } else if let error = messageError {
          OkouLoadErrorRow(message: error) { search.retry() }
        }
      }
    }
  }

  /// Every workflow without a query when Workflows is chosen; under All only the matches.
  @ViewBuilder
  private var workflowsSection: some View {
    let workflows = self.workflows
    let showsAll = scope == .workflows
    if (showsAll || !field.keyword.isEmpty) && !workflows.isEmpty {
      Section {
        sectionTitle { Text(Scope.workflows.title(asSkills: asSkills)).okouSectionHeader() }
        ForEach(workflows) { workflow in
          Button {
            openWorkflow(workflow)
          } label: {
            HStack(alignment: .firstTextBaseline, spacing: OkouSpace.md) {
              OkouLineIcon("workflow", font: .okou(.body))
                .foregroundStyle(OkouColor.mutedForeground)
              VStack(alignment: .leading, spacing: OkouSpace.xs) {
                Text(workflow.title).lineLimit(1)
                if let description = workflow.description {
                  Text(description)
                    .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
                    .lineLimit(1)
                }
              }
              .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
              Spacer(minLength: 0)
            }
            .contentShape(Rectangle())
          }
          .okouPlainButtonStyle()
          .accessibilityIdentifier("search-workflow-\(workflow.id)")
        }
      }
    } else if showsAll, isLoadingWorkflows {
      OkouLoadingRow(
        asSkills
          ? "\(String(localized: "Loading skills…", table: "ComposerSkills"))"
          : "Loading workflows…")
    } else if showsAll, let error = workflowsError {
      OkouLoadErrorRow(message: error) { search.retryWorkflows() }
    }
  }

  /// The local directory supplies titles and stars. Opening a result still checks live access.
  @ViewBuilder
  private var artifactsSection: some View {
    if !field.keyword.isEmpty {
      if !artifacts.isEmpty {
        Section {
          sectionTitle { Text("Artifacts").okouSectionHeader() }
          ForEach(artifacts) { item in
            Button {
              open(item)
            } label: {
              HStack(alignment: .firstTextBaseline, spacing: OkouSpace.md) {
                OkouLineIcon(Self.symbol(for: item), font: .okou(.body))
                  .foregroundStyle(OkouColor.mutedForeground)
                Text(item.title).lineLimit(1)
                  .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
                Spacer(minLength: 0)
                if item.favoritedAt != nil {
                  OkouLineIcon("star", font: .okou(.body))
                    .foregroundStyle(OkouColor.mutedForeground)
                }
              }
              .contentShape(Rectangle())
            }
            .okouPlainButtonStyle()
            .accessibilityValue(item.favoritedAt == nil ? Text("") : Text("Favorited"))
            .accessibilityIdentifier("search-artifact-\(item.id)")
          }
        }
      } else if scope == .artifacts {
        if isLoadingArtifacts {
          OkouLoadingRow("Searching artifacts…")
        } else if let error = artifactsError {
          OkouLoadErrorRow(message: error) { search.retry() }
        }
      }
    }
  }

  /// The kind's glyph, and for a file the glyph of its format, as its result card shows it.
  private static func symbol(for item: ChatSearchArtifact) -> String {
    switch item.kind {
    case "hosted-site": "globe"
    case "presentation": "presentation"
    case "image", "avatar": "image"
    default: ChatArtifact(source: .file(item.id), filename: item.title).symbol
    }
  }

  /// The result in the app's own preview, named as the catalog names it. A site opens at its
  /// public alias: its `sourceUrl` is the internal deployment host (`dpl-….sites.vm0.io`),
  /// which does not resolve outside. An address the app cannot read opens the web's Artifacts
  /// page instead.
  private func open(_ item: ChatSearchArtifact) {
    let viewer = workspace.searchArtifacts
    guard let address = item.aliasUrl ?? item.sourceUrl, let parsed = viewer.resource(address)
    else {
      var page = URLComponents(
        url: workspace.webURL.appending(path: "artifacts"), resolvingAgainstBaseURL: false)
      page?.queryItems = [URLQueryItem(name: "artifact", value: item.id)]
      if let url = page?.url { openURL(url) }
      return
    }
    // A file keeps its format in its name, so the preview knows what it is; a site's name
    // comes from its host and has none.
    var name = item.title
    let format = (parsed.filename as NSString).pathExtension
    if item.kind != "hosted-site", !format.isEmpty, (name as NSString).pathExtension.isEmpty {
      name += "." + format
    }
    viewer.open(
      ChatArtifact(
        source: parsed.source, filename: name, contentType: parsed.contentType,
        artifactKind: item.kind == "presentation" ? "presentation-html" : nil))
  }

  /// The page's empty state where a scope has nothing to show yet.
  @ViewBuilder
  private func emptyState(hasTitles: Bool) -> some View {
    let keyword = field.keyword
    if keyword.isEmpty && scope == .messages {
      pageState(
        "Search messages", icon: "messages-square",
        description: "Find a message by any word in it.")
    } else if keyword.isEmpty && scope == .artifacts {
      pageState(
        "Search artifacts", icon: "layers",
        description: "Find a file, site or deck by its name.")
    } else if !keyword.isEmpty && !isLoadingMessages && messageError == nil {
      switch scope {
      case .all
      where !hasTitles && messages.isEmpty && workflows.isEmpty
        && artifacts.isEmpty && !isLoadingArtifacts:
        noResults(messages: true)
      case .messages where messages.isEmpty:
        noResults(messages: true)
      case .chats where !hasTitles:
        noResults(messages: false)
      case .workflows where workflows.isEmpty && !isLoadingWorkflows:
        noResults(messages: false)
      case .artifacts
      where artifacts.isEmpty && !isLoadingArtifacts && artifactsError == nil:
        noResults(messages: false)
      default:
        EmptyView()
      }
    }
  }

  /// A section's title as its first row, so it scrolls away with the section: a plain list's
  /// `header:` stays pinned over the rows scrolling beneath it.
  private func sectionTitle<Title: View>(@ViewBuilder _ title: () -> Title) -> some View {
    title()
      .padding(.top, OkouSpace.sm)
      .listRowSeparator(.hidden)
      .accessibilityAddTraits(.isHeader)
  }

  /// Nothing matched. Where messages are searched it says why a recent one may be missing;
  /// elsewhere it suggests another search.
  private func noResults(messages: Bool) -> some View {
    pageState(
      "No results", icon: "search",
      description: messages
        ? "Recent messages may take time to appear in search." : "Try another search.")
  }

  /// The page's one empty state, from the design system: a scope that only searches before
  /// anything is typed, or nothing matched.
  private func pageState(
    _ title: LocalizedStringKey, icon: String, description: LocalizedStringKey
  ) -> some View {
    OkouEmptyState(title, icon: icon, description: Text(description))
  }

  private var messageGroups: [(result: ChatSearchResult, count: Int)] {
    var order: [String] = []
    var groups: [String: (result: ChatSearchResult, count: Int)] = [:]
    for result in messages {
      if let existing = groups[result.chatThreadId] {
        groups[result.chatThreadId] = (existing.result, existing.count + 1)
      } else {
        order.append(result.chatThreadId)
        groups[result.chatThreadId] = (result, 1)
      }
    }
    return order.compactMap { groups[$0] }
  }

  private func resultButton<Content: View>(threadID: String, @ViewBuilder label: () -> Content)
    -> some View
  {
    Button {
      openingID = threadID
      Task {
        defer { openingID = nil }
        if await workspace.openSearchResult(threadID) { didOpen() }
      }
    } label: {
      HStack {
        label().frame(maxWidth: .infinity, alignment: .leading)
        if openingID == threadID { ProgressView().controlSize(.small) }
      }
      .contentShape(Rectangle())
    }
    .okouPlainButtonStyle()
    .disabled(openingID != nil)
  }
}
