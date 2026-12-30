import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Everything about the draft's task and template that needs more room than the composer: all
/// templates or the task's settings. A template opens full screen over it. Choices change the
/// draft at once, so closing the sheet never loses one.
struct ComposerTemplateSheet: View {
  enum Start: Identifiable {
    case library(ChatCreationOptions.Mode)
    case settings
    var id: String { String(describing: self) }
  }

  private struct Opened: Identifiable {
    let id: ChatTemplate.ID
  }

  let start: Start
  let draft: ComposerDraftStore
  let source: ComposerTemplateSource
  let close: () -> Void
  /// The library, once the settings lead to it.
  @State private var path: [ChatCreationOptions.Mode] = []
  @State private var opened: Opened?
  @State private var detent: PresentationDetent
  @Namespace private var covers

  private static let settingsDetent = PresentationDetent.medium

  init(
    start: Start, draft: ComposerDraftStore, source: ComposerTemplateSource,
    close: @escaping () -> Void
  ) {
    self.start = start
    self.draft = draft
    self.source = source
    self.close = close
    if case .settings = start {
      _detent = State(initialValue: Self.settingsDetent)
    } else {
      _detent = State(initialValue: .large)
    }
  }

  private var startsWithSettings: Bool {
    if case .settings = start { return true }
    return false
  }

  var body: some View {
    StoreProvider(source.store) {
      ComposerDraftReader(draft) { content in
        ComposerTemplateReader(source) { catalog in
          NavigationStack(path: $path) {
            root(catalog, content)
              .navigationDestination(for: ChatCreationOptions.Mode.self) {
                library(catalog, content, $0)
              }
          }
          .onChange(of: content.closed) { _, closed in if closed { close() } }
          .sensoryFeedback(.selection, trigger: content.document.templates)
        }
      }
    }
    .presentationDetents(
      startsWithSettings ? [Self.settingsDetent, .large] : [.large], selection: $detent
    )
    .presentationDragIndicator(.visible)
    .okouSheetBackground(startsWithSettings ? OkouGroupedColor.background : OkouColor.background)
    // Covers and pages need the height; the settings under them do not.
    .onChange(of: path) { _, path in
      if startsWithSettings { detent = path.isEmpty ? Self.settingsDetent : .large }
    }
    .fullScreenCover(item: $opened) { template in
      ComposerTemplatePreview(
        id: template.id, draft: draft, source: source, used: finish, change: showLibrary
      )
      .navigationTransition(.zoom(sourceID: template.id, in: covers))
    }
  }

  @ViewBuilder
  private func root(
    _ catalog: ComposerTemplateCatalog, _ content: ComposerDraftSignals.Content
  ) -> some View {
    switch start {
    case .library(let mode): library(catalog, content, mode)
    case .settings:
      ComposerTaskSettings(
        creation: content.creation, part: content.document.templates.first, catalog: catalog,
        draft: draft, showLibrary: { path.append($0) }, close: close)
    }
  }

  private func library(
    _ catalog: ComposerTemplateCatalog, _ content: ComposerDraftSignals.Content,
    _ mode: ChatCreationOptions.Mode
  ) -> some View {
    TemplateLibrary(
      catalog: catalog, chosen: content.document.templates.first, covers: covers,
      startsWith: mode, retry: source.retry, open: { opened = Opened(id: $0.id) },
      describe: describe, close: close)
  }

  /// Back to the settings the template was changed from, or to the message, which takes the
  /// sheet and the template over it away together.
  private func finish() {
    if startsWithSettings {
      path = []
      opened = nil
    } else {
      close()
    }
  }

  /// The library is right under the template.
  private func showLibrary(_ mode: ChatCreationOptions.Mode) { opened = nil }

  private func describe(_ mode: ChatCreationOptions.Mode) {
    draft.choose(mode)
    if let block = draft.editorBlocks.last { draft.requestEditorFocus(block.id) }
    close()
  }
}

/// One template over the whole screen, from the library or from the message that follows it.
struct ComposerTemplatePreview: View {
  /// Nil shows the template the draft follows.
  var id: ChatTemplate.ID?
  let draft: ComposerDraftStore
  let source: ComposerTemplateSource
  let used: () -> Void
  /// Leaves for the other templates of its kind.
  let change: (ChatCreationOptions.Mode) -> Void
  @Environment(\.dismiss) private var dismiss

  var body: some View {
    StoreProvider(source.store) {
      ComposerDraftReader(draft) { content in
        ComposerTemplateReader(source) { catalog in
          let followed = content.document.templates.first
          NavigationStack {
            if let item = id.flatMap(catalog.template(id:)) ?? followed.flatMap(catalog.template) {
              let part = content.document.templates.first(where: item.matches)
              TemplatePreview(
                template: item, chosen: part, allowsThemes: catalog.access.themes,
                use: { themeID in
                  draft.choose(item, format: nil, themeID: themeID)
                  used()
                },
                changeTheme: { themeID in
                  let format = part?["template"]?["selection"]?["outputFormat"]?.string
                  draft.choose(
                    item, format: format.flatMap(ChatTemplate.Format.init), themeID: themeID)
                },
                change: { change(item.mode ?? .presentation) }, close: { dismiss() })
            } else {
              OkouEmptyState("No longer available", icon: "layout-grid")
                .background(OkouColor.background)
                .toolbar { OkouCloseToolbarItem { dismiss() } }
            }
          }
          .onChange(of: content.closed) { _, closed in if closed { dismiss() } }
        }
      }
    }
  }
}

/// The draft as the sheet shows it, so a choice made here is drawn from the draft itself.
private struct ComposerDraftReader<Content: View>: View {
  let draft: ComposerDraftStore
  let content: (ComposerDraftSignals.Content) -> Content
  @ResolvedValue private var value: ComposerDraftSignals.Content?

  init(
    _ draft: ComposerDraftStore,
    @ViewBuilder content: @escaping (ComposerDraftSignals.Content) -> Content
  ) {
    self.draft = draft
    self.content = content
    _value = ResolvedValue(draft.signals.value)
  }

  var body: some View { content(value ?? draft.signals.snapshot) }
}
