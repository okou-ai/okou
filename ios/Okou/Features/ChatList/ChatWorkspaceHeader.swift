import CCStateSwiftUI
import ChatDomain
import SwiftUI

/// Keep the same glass controls and native menu on both axes. Selection mode needs
/// a horizontal bar for its count, including when the system prefers a vertical bar.
struct ChatWorkspaceHeader: View {
  let store: WorkspaceStore
  let height: CGFloat
  let vertical: Bool

  var body: some View {
    StoreProvider(store.sidebar.stateStore) {
      ChatWorkspaceHeaderContent(store: store, height: height, vertical: vertical)
        .id(ObjectIdentifier(store))
    }
  }
}

private struct ChatWorkspaceHeaderContent: View {
  let store: WorkspaceStore
  let height: CGFloat
  let vertical: Bool
  /// The selected chat and its resident owner, kept in the workspace session's Store.
  @ResolvedValue private var selection: String??
  @ResolvedValue private var selectedConversation: ConversationStore??

  init(store: WorkspaceStore, height: CGFloat, vertical: Bool) {
    self.vertical = vertical
    self.store = store
    self.height = height
    _selection = ResolvedValue(store.selectedThreadValue)
    _selectedConversation = ResolvedValue(store.selectedConversationValue, equals: { $0 === $1 })
  }

  var body: some View {
    let sidebar = store.sidebarInteraction
    let layout =
      vertical
      ? AnyLayout(VStackLayout(spacing: OkouSpace.md))
      : AnyLayout(HStackLayout(spacing: OkouSpace.sm))
    return layout {
      if let sharing = (selectedConversation ?? store.selectedConversation)?.sharing,
        sharing.isSelecting
      {
        Text("\(sharing.selectedCount) selected").font(.okou(.headline))
          .accessibilityIdentifier("chat-sharing-count")
        Spacer()
        Button {
          sharing.cancel()
        } label: {
          OkouToolbarIcon("x").modifier(OkouGlassControl(shape: .circle))
        }
        .accessibilityLabel("Cancel selection")
        .accessibilityIdentifier("chat-sharing-cancel")
      } else {
        if sidebar.path.contains(.forYou) {
          Button(action: sidebar.goBack) {
            OkouToolbarIcon("chevron-left").modifier(OkouGlassControl(shape: .circle))
          }
          .accessibilityLabel("Back")
          .accessibilityIdentifier("chat-back-to-for-you")
        } else if !sidebar.hasListColumn {
          OpenSidebarButton(store: store)
        }
        if !vertical { Spacer(minLength: OkouSpace.sm) }
        if let threadID = selection ?? store.selectedThreadID {
          ChatThreadMoreButton(store: store, threadID: threadID)
        }
      }
    }
    .okouPlainButtonStyle(.circle)
    .padding(.horizontal, vertical ? OkouControl.pageInset : OkouSpace.lg)
    .frame(height: vertical ? nil : height)
  }
}

struct OpenSidebarButton: View {
  let sidebar: SidebarInteraction
  @LoadableValue private var unreadThreads: Loadable<Bool>

  init(store: WorkspaceStore) {
    sidebar = store.sidebarInteraction
    _unreadThreads = LoadableValue(store.sidebar.hasUnreadThreads)
  }

  private var hasUnread: Bool {
    if case .hasData(true) = unreadThreads { return true }
    return false
  }

  var body: some View {
    Button(action: sidebar.toggleList) {
      OkouToolbarIcon("menu")
        .modifier(OkouUnreadBadge(isVisible: hasUnread))
        .modifier(OkouGlassControl(shape: .circle))
    }
    .accessibilityLabel("Open sidebar")
    .accessibilityValue(hasUnread ? Text("Unread") : Text(verbatim: ""))
    .accessibilityIdentifier("open-sidebar")
    .okouPlainButtonStyle(.circle)
  }
}
