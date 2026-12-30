import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// What is known about the templates right now, for one render.
struct ComposerTemplateCatalog {
  let builtin: Loadable<[ChatTemplate]>
  let workspace: Loadable<[ChatTemplate]>
  let access: ComposerTemplateSource.Access

  /// The workspace's own templates can still be missing when the built-in ones are ready.
  /// Waiting for both keeps the covers from moving under a finger.
  var isLoading: Bool { builtin.state == .loading || workspace.state == .loading }
  var hasFailed: Bool { builtin.error != nil }

  func own(_ mode: ChatCreationOptions.Mode) -> [ChatTemplate] {
    (workspace.data ?? []).filter { $0.mode == mode }
  }

  func official(_ mode: ChatCreationOptions.Mode) -> [ChatTemplate] {
    (builtin.data ?? []).filter {
      $0.mode == mode && (!$0.requiresImageCategories || access.extraImages)
    }
  }

  func template(for part: MessageJSON) -> ChatTemplate? {
    (builtin.data ?? []).first { $0.matches(part) }
      ?? (workspace.data ?? []).first { $0.matches(part) }
  }

  func template(id: String) -> ChatTemplate? {
    (workspace.data ?? []).first { $0.id == id } ?? (builtin.data ?? []).first { $0.id == id }
  }

  /// A template is gone only when its own list was read and does not have it. A failed read
  /// says nothing about it.
  func isUnavailable(_ part: MessageJSON) -> Bool {
    let isOwn = part["template"]?["type"]?.string == "custom"
    guard let items = isOwn ? workspace.data : builtin.data else { return false }
    return !items.contains { $0.matches(part) }
  }
}

/// Subscribes its content to the workspace's templates; the first one on screen reads them.
struct ComposerTemplateReader<Content: View>: View {
  private let source: ComposerTemplateSource
  private let content: (ComposerTemplateCatalog) -> Content

  init(
    _ source: ComposerTemplateSource,
    @ViewBuilder content: @escaping (ComposerTemplateCatalog) -> Content
  ) {
    self.source = source
    self.content = content
  }

  var body: some View {
    // Transcript rows are hosted apart from the workspace's provider.
    StoreProvider(source.store) { Reader(source: source, content: content) }
  }

  private struct Reader: View {
    let content: (ComposerTemplateCatalog) -> Content
    @LoadableValue private var builtin: Loadable<[ChatTemplate]>
    @LoadableValue private var workspace: Loadable<[ChatTemplate]>
    @ResolvedValue private var access: ComposerTemplateSource.Access?

    init(
      source: ComposerTemplateSource, content: @escaping (ComposerTemplateCatalog) -> Content
    ) {
      self.content = content
      _builtin = LoadableValue(task: source.builtin)
      _workspace = LoadableValue(task: source.workspace)
      _access = ResolvedValue(source.access)
    }

    var body: some View {
      content(
        ComposerTemplateCatalog(
          builtin: builtin, workspace: workspace,
          access: access ?? ComposerTemplateSource.Access()))
    }
  }
}
