import CCState
import ChatData
import ChatDomain
import SwiftUI

/// The templates a workspace can use, read once and shared by every composer and chat in it.
/// Signed preview URLs never become part of the message or persisted draft.
@MainActor
final class ComposerTemplateSource {
  struct Access: Equatable {
    var extraImages = false
    var themes = false
  }

  let store: CCState.Store
  let access: Computed<Access>
  let builtin: Computed<Task<[ChatTemplate], Error>>
  let workspace: Computed<Task<[ChatTemplate], Error>>
  private let revision = CCState.State(0)

  init(
    commands: ChatCommands, store: CCState.Store,
    switches: Computed<WorkspaceFeatureSwitches.Confirmed>,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.store = store
    access = Computed { get in
      let enabled = try get(switches).switches?.enabled ?? []
      return Access(
        extraImages: enabled.contains("composerImageCategories"),
        themes: enabled.contains("presentationColorThemes"))
    }
    builtin = Self.catalog(revision: revision, didFail: didFail) {
      try await commands.builtinTemplates()
    }
    workspace = Self.catalog(revision: revision, didFail: didFail) {
      try await commands.workspaceTemplates()
    }
  }

  func retry() {
    do { try store.set(revision, update: { $0 + 1 }) } catch {
      preconditionFailure("Cannot update the template catalog revision: \(error)")
    }
  }

  private static func catalog(
    revision: CCState.State<Int>, didFail: @escaping @MainActor (Error) -> Void,
    read: @escaping @MainActor () async throws -> [ChatTemplate]
  ) -> Computed<Task<[ChatTemplate], Error>> {
    computedTask { get, options in
      _ = try get(revision)
      do {
        let items = try await read()
        try Task.checkCancellation()
        try options.signal.checkCancellation()
        return items
      } catch {
        try Task.checkCancellation()
        try options.signal.checkCancellation()
        if let status = (error as? APIClientError)?.statusCode, status == 401 || status == 426 {
          didFail(error)
        }
        throw error
      }
    }
  }
}

extension EnvironmentValues {
  /// Missing where a composer offers no templates, such as a For you card.
  @Entry var composerTemplates: ComposerTemplateSource?
}
