import CCState

/// Dismissals follow the affected reads across the sidebar and chat. Only a confirmed network
/// result ends a dismissal. Loading, restored snapshots and unrelated reads do not.
@MainActor
final class WorkspaceSyncFeedback {
  enum Source: Hashable {
    case list
    case indicators
    case history
  }

  struct Presentation: Equatable {
    fileprivate var dismissed: Set<Source> = []

    func notice(
      listFailed: Bool, indicatorsFailed: Bool,
      history: ConversationPresentation.SyncStatus?,
      hasInlineRecovery: Bool
    ) -> Set<Source>? {
      guard !hasInlineRecovery else { return nil }
      var failures: Set<Source> = []
      if listFailed { failures.insert(.list) }
      if indicatorsFailed { failures.insert(.indicators) }
      // Automatic read receipts recover independently of the visible history.
      if history?.historyError != nil { failures.insert(.history) }
      guard !failures.isEmpty, dismissed.isDisjoint(with: failures) else { return nil }
      return failures
    }
  }

  private let graph: CCState.Store
  private let state = CCState.State(Presentation())
  let presentation: Computed<Presentation>

  init(graph: CCState.Store) {
    self.graph = graph
    let state = state
    presentation = Computed { try $0(state) }
  }

  var current: Presentation {
    do { return try graph.get(presentation) } catch {
      preconditionFailure("Cannot read sync feedback: \(error)")
    }
  }

  func dismiss(_ sources: Set<Source>) { replace(current.dismissed.union(sources)) }

  func recovered(_ source: Source) {
    let dismissed = current.dismissed
    guard dismissed.contains(source) else { return }
    replace(dismissed.subtracting([source]))
  }

  private func replace(_ sources: Set<Source>) {
    do { try graph.set(state, Presentation(dismissed: sources)) } catch {
      preconditionFailure("Cannot update sync feedback: \(error)")
    }
  }
}

extension WorkspaceStore {
  /// Closing the draft notice also closes the general warning it replaced. A later failure
  /// without a corresponding failure at dismissal time must remain actionable.
  func dismissCoveredChatWarning(listFailed: Bool) {
    guard !isClosed,
      let covered = syncFeedback.current.notice(
        listFailed: listFailed, indicatorsFailed: list.status.syncError != nil,
        history: selectedConversation?.currentSyncStatus, hasInlineRecovery: false)
    else { return }
    syncFeedback.dismiss(covered)
  }
}
