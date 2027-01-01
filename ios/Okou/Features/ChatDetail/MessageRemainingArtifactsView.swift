import ChatData
import ChatDomain
import SwiftUI

/// Collects artifacts produced in collapsed intermediate steps that are not already
/// surfaced in the final answer, preserving reading order and deduplicating by resource identity.
enum MessageRemainingArtifacts {
  struct Entry: Equatable, Hashable, Identifiable, Sendable {
    let resource: ChatArtifact
    let label: String
    let destination: URL?

    var id: ChatArtifact.Source { resource.id }

    var displayTitle: String {
      let trimmed = label.trimmingCharacters(in: .whitespacesAndNewlines)
      if trimmed.isEmpty || trimmed == "\u{fffc}" || URL(string: trimmed)?.scheme != nil {
        return resource.filename
      }
      return trimmed
    }

    var detail: String {
      resource.subtitle(showsAddress: displayTitle != resource.filename)
    }
  }

  static func extract(
    hiddenContents: [AttributedString], finalContent: AttributedString,
    resolve: (String) -> ChatArtifact?
  ) -> [Entry] {
    var seen = Set(MessageArtifactBody.resources(finalContent, resolve: resolve).map(\.id))
    var entries: [Entry] = []
    for content in hiddenContents {
      let blocks = MessageArtifactBody.blocks(content, resolve: resolve)
      var inlineImages = Set<ChatArtifact.Source>()
      for block in blocks {
        if case .artifact(let item, _) = block { inlineImages.insert(item.id) }
      }
      for block in blocks {
        switch block {
        case .markdown(let fragment):
          for link in MessageArtifactBody.links(fragment, resolve: resolve)
          where !inlineImages.contains(link.resource.id) && seen.insert(link.resource.id).inserted {
            entries.append(Entry(resource: link.resource, label: link.label, destination: nil))
          }
        case .artifact(let item, let destination):
          if seen.insert(item.id).inserted {
            entries.append(
              Entry(resource: item.resource, label: item.label, destination: destination))
          }
        }
      }
    }
    return entries
  }

  /// Collapsed work that leaves no deliverable draws nothing beneath the answer, so its row
  /// measures and renders exactly like one without collapsed work. A source the Markdown
  /// worker has not parsed yet counts as a possible deliverable.
  @MainActor
  static func addsNothing(
    hiddenSources: [String], finalSource: String, markdown: MessageMarkdownCache,
    origin: MessageRenderPlan.Context.ArtifactOrigin?
  ) -> Bool {
    guard !hiddenSources.isEmpty else { return true }
    guard let origin, let finalContent = markdown.cached(finalSource) else { return false }
    var hiddenContents: [AttributedString] = []
    for source in hiddenSources {
      guard let content = markdown.cached(source) else { return false }
      hiddenContents.append(content)
    }
    return extract(
      hiddenContents: hiddenContents, finalContent: finalContent, resolve: origin.resource
    ).isEmpty
  }
}

extension ConversationCollectionView {
  /// Whether an answer's collapsed work adds no deliverable rail or card beneath it.
  @MainActor
  func addsNoDeliverables(_ sources: [String], below message: ChatMessage) -> Bool {
    MessageRemainingArtifacts.addsNothing(
      hiddenSources: sources, finalSource: message.text, markdown: markdown,
      origin: renderContext(message).artifacts)
  }
}

/// Hybrid presentation for deliverables produced in collapsed work history:
/// 0 -> hidden, 1 -> existing inline result card, 2+ -> compact horizontal rail + native sheet.
struct MessageRemainingArtifactsView: View, Equatable {
  let hiddenSources: [String]
  let finalSource: String
  let markdown: MessageMarkdownCache
  let viewer: MessageArtifactStore
  let artifactGroup: MessageArtifactGroup?
  let loadsContent: Bool

  private struct Request: Hashable {
    let hiddenSources: [String]
    let finalSource: String
    let webURL: URL
    let apiURL: URL
  }

  private let request: Request
  private let cached: [MessageRemainingArtifacts.Entry]?
  @State private var resolved: (request: Request, entries: [MessageRemainingArtifacts.Entry])?
  @State private var showsAllSheet = false
  /// The deliverable selected from the "View all" sheet; opened once the sheet finishes dismissing.
  @State private var pendingEntry: MessageRemainingArtifacts.Entry?
  @Environment(\.openURL) private var openURL

  init?(
    hiddenSources: [String], finalSource: String, markdown: MessageMarkdownCache,
    viewer: MessageArtifactStore, artifactGroup: MessageArtifactGroup? = nil,
    loadsContent: Bool = false
  ) {
    self.hiddenSources = hiddenSources
    self.finalSource = finalSource
    self.markdown = markdown
    self.viewer = viewer
    self.artifactGroup = artifactGroup
    self.loadsContent = loadsContent
    let request = Request(
      hiddenSources: hiddenSources, finalSource: finalSource,
      webURL: viewer.webURL, apiURL: viewer.apiURL)
    self.request = request
    let cached = Self.cachedEntries(
      for: request, markdown: markdown,
      resolve: { ChatArtifactReference.parse($0, webURL: request.webURL, apiURL: request.apiURL) })
    guard cached?.isEmpty != true else { return nil }
    self.cached = cached
    _resolved = State(initialValue: cached.map { (request, $0) })
  }

  nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.hiddenSources == rhs.hiddenSources && lhs.finalSource == rhs.finalSource
      && lhs.markdown === rhs.markdown && lhs.viewer === rhs.viewer
      && lhs.artifactGroup == rhs.artifactGroup && lhs.loadsContent == rhs.loadsContent
      && (lhs.cached != nil) == (rhs.cached != nil)
  }

  private var currentEntries: [MessageRemainingArtifacts.Entry] {
    cached ?? (resolved?.request == request ? resolved?.entries : nil) ?? []
  }

  var body: some View {
    let entries = currentEntries
    Group {
      if entries.count == 1, let entry = entries.first {
        MessageArtifactCard(
          resource: entry.resource, label: entry.label, destination: entry.destination,
          images: [entry.resource], group: artifactGroup, viewer: viewer,
          loadsContent: loadsContent)
      } else if entries.count > 1 {
        VStack(alignment: .leading, spacing: OkouSpace.sm) {
          HStack(spacing: OkouSpace.sm) {
            Text("Deliverables (\(entries.count))")
              .font(.okou(.footnote).weight(.medium))
              .foregroundStyle(OkouColor.mutedForeground)
            Spacer(minLength: OkouSpace.sm)
            Button("View all") { showsAllSheet = true }
              .okouPlainButtonStyle()
              .font(.okou(.footnote).weight(.medium))
              .foregroundStyle(OkouColor.mutedForeground)
              .accessibilityIdentifier("remaining-artifacts-view-all")
          }
          if let first = entries.first,
            entries.allSatisfy({ $0.destination == nil && $0.resource.kind == .image })
          {
            MessageArtifactCard(
              resource: first.resource, label: first.label, destination: nil,
              images: entries.map(\.resource), group: .imageStack, viewer: viewer,
              loadsContent: loadsContent)
          } else {
            ScrollView(.horizontal, showsIndicators: false) {
              HStack(spacing: OkouSpace.sm) {
                ForEach(entries) { entry in
                  compactCard(entry, all: entries)
                }
              }
            }
          }
        }
        .accessibilityIdentifier("remaining-artifacts-rail")
        .sheet(isPresented: $showsAllSheet, onDismiss: openPendingEntry) {
          MessageRemainingArtifactsSheet(
            entries: entries, select: selectFromSheet, dismiss: dismissSheet
          )
          .presentationDetents([.medium, .large])
          .presentationDragIndicator(.visible)
          .okouSheetBackground()
        }
      } else if cached == nil && resolved?.request != request {
        // Give the task a mounted child even before the number of deliverables is known.
        Color.clear.frame(height: 0).preference(key: MessagePreparationPending.self, value: true)
      }
    }
    .padding(.top, entries.isEmpty ? 0 : OkouSpace.sm)
    .task(id: request) {
      guard cached == nil, resolved?.request != request else { return }
      var hiddenContents: [AttributedString] = []
      for source in request.hiddenSources {
        let parsed = await markdown.content(for: source)
        guard !Task.isCancelled else { return }
        hiddenContents.append(parsed)
      }
      let finalContent = await markdown.content(for: request.finalSource)
      guard !Task.isCancelled else { return }
      let entries = MessageRemainingArtifacts.extract(
        hiddenContents: hiddenContents, finalContent: finalContent
      ) { ChatArtifactReference.parse($0, webURL: request.webURL, apiURL: request.apiURL) }
      resolved = (request, entries)
    }
  }

  private func compactCard(
    _ entry: MessageRemainingArtifacts.Entry, all: [MessageRemainingArtifacts.Entry]
  ) -> some View {
    Button {
      openEntry(entry, all: all)
    } label: {
      ChatCardHeader(title: entry.displayTitle, icon: entry.resource.symbol, titleLineLimit: 1) {
        Text(entry.detail).lineLimit(1)
      }
      .padding(.horizontal, OkouSpace.md)
      .padding(.vertical, OkouSpace.ten)
      .frame(width: 220, alignment: .leading)
      .modifier(ChatCardSurface())
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityLabel("Preview \(entry.displayTitle)")
    .accessibilityHint(entry.detail)
  }

  private func openEntry(
    _ entry: MessageRemainingArtifacts.Entry, all: [MessageRemainingArtifacts.Entry]
  ) {
    if let destination = entry.destination {
      openURL(destination)
    } else {
      viewer.open(entry.resource, images: all.map(\.resource), group: artifactGroup)
    }
  }

  private func selectFromSheet(_ entry: MessageRemainingArtifacts.Entry) {
    pendingEntry = entry
    showsAllSheet = false
  }

  private func dismissSheet() {
    showsAllSheet = false
  }

  private func openPendingEntry() {
    guard let entry = pendingEntry else { return }
    pendingEntry = nil
    openEntry(entry, all: currentEntries)
  }

  private static func cachedEntries(
    for request: Request, markdown: MessageMarkdownCache, resolve: (String) -> ChatArtifact?
  ) -> [MessageRemainingArtifacts.Entry]? {
    guard let finalContent = markdown.cached(request.finalSource) else { return nil }
    var hiddenContents: [AttributedString] = []
    for source in request.hiddenSources {
      guard let parsed = markdown.cached(source) else { return nil }
      hiddenContents.append(parsed)
    }
    return MessageRemainingArtifacts.extract(
      hiddenContents: hiddenContents, finalContent: finalContent, resolve: resolve)
  }
}

private struct MessageRemainingArtifactsSheet: View {
  let entries: [MessageRemainingArtifacts.Entry]
  let select: (MessageRemainingArtifacts.Entry) -> Void
  let dismiss: () -> Void

  var body: some View {
    NavigationStack {
      List(entries) { entry in
        Button {
          select(entry)
        } label: {
          HStack(spacing: OkouSpace.md) {
            OkouIcon(entry.resource.symbol, size: OkouIconSize.inline)
              .foregroundStyle(OkouColor.mutedForeground)
              .frame(width: OkouControl.rowLeadingSlot)
              .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: OkouSpace.two) {
              Text(entry.displayTitle)
                .font(.okou(.callout).weight(.medium))
                .foregroundStyle(OkouColor.foreground)
                .lineLimit(1)
              Text(entry.detail)
                .font(.okou(.subheadline))
                .foregroundStyle(OkouColor.mutedForeground)
                .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            OkouIcon("chevron-right", size: OkouIconSize.accessory)
              .foregroundStyle(OkouColor.mutedForeground)
              .accessibilityHidden(true)
          }
          .frame(minHeight: OkouControl.groupedRow)
          .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
        .accessibilityLabel("Preview \(entry.displayTitle)")
        .accessibilityHint(entry.detail)
      }
      .listStyle(.insetGrouped)
      .okouGroupedBackground()
      .navigationTitle("Deliverables")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar { OkouCloseToolbarItem(action: dismiss) }
    }
  }
}
