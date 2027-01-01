import CCStateSwiftUI
import ChatData
import SwiftUI

/// The chat's feedback above its bottom controls: the latest finished action, or a sync problem, in
/// the design system's `ChatFeedbackSurface`.
struct ChatFeedbackBanner: View {
  let store: WorkspaceStore
  let hasInlineRecovery: Bool
  let listRead: Loadable<Void>
  /// The selected chat's owner, kept in the workspace session's Store.
  @ResolvedValue private var selected: ConversationStore??

  init(store: WorkspaceStore, listRead: Loadable<Void>, hasInlineRecovery: Bool) {
    self.store = store
    self.hasInlineRecovery = hasInlineRecovery
    self.listRead = listRead
    _selected = ResolvedValue(store.selectedConversationValue, equals: { $0 === $1 })
  }

  var body: some View {
    StoreProvider(store.list.stateStore) {
      // Passing the selected chat re-binds its sync status when the selection changes.
      ChatFeedbackBannerContent(
        store: store, selected: selected ?? store.selectedConversation,
        listRead: listRead, hasInlineRecovery: hasInlineRecovery
      )
      .id(ObjectIdentifier(store))
    }
  }
}

private struct ChatFeedbackBannerContent: View {
  let store: WorkspaceStore
  let selected: ConversationStore?
  let hasInlineRecovery: Bool
  @ResolvedValue private var syncFeedback: WorkspaceSyncFeedback.Presentation?
  @ResolvedValue private var notices: ChatActionNotices?
  let listRead: Loadable<Void>
  /// The selected chat's synchronization and the chat list's status, kept in the workspace
  /// session's Store.
  @ResolvedValue private var selectedSync: ConversationPresentation.SyncStatus?
  @ResolvedValue private var listStatus: ThreadListStore.Status?

  init(
    store: WorkspaceStore, selected: ConversationStore?, listRead: Loadable<Void>,
    hasInlineRecovery: Bool
  ) {
    self.store = store
    self.selected = selected
    self.hasInlineRecovery = hasInlineRecovery
    self.listRead = listRead
    _syncFeedback = ResolvedValue(store.syncFeedback.presentation)
    _notices = ResolvedValue(store.navigationActions.noticesValue)
    _selectedSync = ResolvedValue(selected?.syncStatus ?? ConversationPresentation.idleSync)
    _listStatus = ResolvedValue(store.list.statusValue)
  }

  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  var body: some View {
    let failures = (syncFeedback ?? store.syncFeedback.current).notice(
      listFailed: listRead.error != nil,
      indicatorsFailed: (listStatus ?? store.list.status).syncError != nil,
      history: selectedSync ?? selected?.currentSyncStatus,
      hasInlineRecovery: hasInlineRecovery)
    let feedback = (notices ?? store.navigationActions.notices).visible(
      in: store.sidebarInteraction)
    ZStack(alignment: .bottom) {
      if let feedback {
        ChatThreadFeedbackView(store: store, feedback: feedback)
          .id(feedback.id)
          .transition(.opacity)
          .zIndex(1)
      } else if let failures, !store.isClosed {
        let updating = listRead.state == .loading || selectedSync?.isRefreshing == true
        ChatSyncStatusView(
          state: updating ? .updating : .updateFailed,
          dismiss: { store.syncFeedback.dismiss(failures) },
          retry: store.retrySynchronization)
      }
    }
    .padding(.horizontal, OkouSpace.lg)
    .animation(reduceMotion ? nil : OkouMotion.press, value: feedback?.id)
  }
}

/// Announce once at the workspace root, even while two feedback surfaces are mounted.
struct WorkspaceFeedbackAnnouncement: ViewModifier {
  let store: WorkspaceStore
  @ResolvedValue private var notices: ChatActionNotices?

  init(store: WorkspaceStore) {
    self.store = store
    _notices = ResolvedValue(store.navigationActions.noticesValue)
  }

  func body(content: Content) -> some View {
    let feedback = (notices ?? store.navigationActions.notices).visible(
      in: store.sidebarInteraction)
    return content.task(id: feedback?.id) {
      guard let feedback else { return }
      UIAccessibility.post(notification: .announcement, argument: feedback.message)
    }
  }
}

private struct ChatFeedbackAnchor: PreferenceKey {
  struct Placement {
    var bar: Anchor<CGRect>?
    var hasInlineRecovery = false
    var controls: [Anchor<CGRect>] = []
  }

  static var defaultValue: Placement { Placement() }

  static func reduce(value: inout Placement, nextValue: () -> Placement) {
    let next = nextValue()
    value.bar = next.bar ?? value.bar
    value.hasInlineRecovery = value.hasInlineRecovery || next.hasInlineRecovery
    value.controls.append(contentsOf: next.controls)
  }
}

extension EnvironmentValues {
  @Entry var chatFeedbackClearance: CGFloat = 0
  @Entry var dismissCoveredChatWarning: (@MainActor () -> Void)?
}

extension View {
  /// Keep the layout boundary separate from controls whose hidden rows still reserve space.
  func chatFeedbackAnchor() -> some View {
    transformAnchorPreference(key: ChatFeedbackAnchor.self, value: .bounds) { placement, bounds in
      placement.bar = bounds
    }
  }

  func chatFeedbackContentAnchor(isPresented: Bool = true) -> some View {
    transformAnchorPreference(key: ChatFeedbackAnchor.self, value: .bounds) { placement, bounds in
      if isPresented { placement.controls.append(bounds) }
    }
  }

  /// Give the visible pane's specific recovery action priority over a general sync warning.
  func chatInlineRecovery(_ active: Bool) -> some View {
    transformPreference(ChatFeedbackAnchor.self) { placement in
      if active { placement.hasInlineRecovery = true }
    }
  }

  func chatFeedbackOverlay(store: WorkspaceStore, isPresented: Bool) -> some View {
    modifier(ChatFeedbackOverlay(store: store, isPresented: isPresented))
  }
}

private struct ChatFeedbackOverlay: ViewModifier {
  let store: WorkspaceStore
  let isPresented: Bool
  @State private var feedbackClearance: CGFloat = 0
  @LoadableValue private var listRead: Loadable<Void>

  init(store: WorkspaceStore, isPresented: Bool) {
    self.store = store
    self.isPresented = isPresented
    _listRead = LoadableValue(task: store.list.listValue)
  }

  func body(content: Content) -> some View {
    let listFailed = listRead.error != nil
    content
      .environment(
        \.dismissCoveredChatWarning,
        { [store] in
          store.dismissCoveredChatWarning(listFailed: listFailed)
        }
      )
      .environment(\.chatFeedbackClearance, feedbackClearance)
      .overlayPreferenceValue(ChatFeedbackAnchor.self) { anchors in
        GeometryReader { geometry in
          if isPresented, let bar = anchors.bar {
            let barTop = geometry[bar].minY
            let visibleTop =
              anchors.controls.map { geometry[$0] }
              .filter { !$0.isEmpty }.map(\.minY).min() ?? barTop
            let hiddenTopSpace = max(0, visibleTop - barTop)
            ChatFeedbackBanner(
              store: store, listRead: listRead, hasInlineRecovery: anchors.hasInlineRecovery
            )
            .onGeometryChange(for: CGFloat.self) {
              max(0, $0.size.height - hiddenTopSpace)
            } action: {
              feedbackClearance = $0
            }
            .frame(maxHeight: .infinity, alignment: .bottom)
            .padding(.bottom, max(0, geometry.size.height - visibleTop))
            .onDisappear { feedbackClearance = 0 }
          }
        }
      }
  }
}
