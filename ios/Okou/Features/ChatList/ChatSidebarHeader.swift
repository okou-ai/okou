import SwiftUI

struct ChatSidebarHeader: View {
  @Namespace private var controls
  let store: WorkspaceStore
  @Environment(\.accountWorkspaces) private var memberships
  let authentication: AuthenticationService
  let workspaceID: String
  let headerHeight: CGFloat
  let isScrolled: Bool
  @Binding var accountError: String?
  let threadFilter: Binding<ChatListFilter>
  /// Whether a chat is unread, for Mark all as read.
  let hasUnreadChats: Bool
  /// Whether Mark all as read is in flight, from the list status the sidebar resolves.
  let markingAllRead: Bool
  /// Whether a chat write is in flight, from the row mutations the sidebar resolves.
  let updatingChats: Bool
  /// Whether the workspace requires an update, from the workspace state the sidebar resolves.
  let needsUpgrade: Bool
  let newProject: () -> Void

  private var workspaceName: String {
    authentication.workspacePresentation(workspaceID, in: memberships)?.name ?? "Workspace"
  }

  /// The workspace name fades as rows scroll under the bar. The glass controls stay visible.
  var body: some View {
    let sidebar = store.sidebarInteraction
    let canCollapse = sidebar.hasListColumn && sidebar.layout != .book
    HStack(spacing: OkouSpace.md) {
      workspaceSwitcher
      // A named filter and the collapse button leave too little room for a readable title.
      if canCollapse && threadFilter.wrappedValue != .recent {
        Spacer(minLength: 0)
      } else {
        workspaceTitle
      }
      GlassEffectContainer(spacing: 0) {
        HStack(spacing: 0) {
          ChatListFilterMenu(
            store: store, selection: threadFilter, hasUnreadChats: hasUnreadChats,
            markingAllRead: markingAllRead, updatingChats: updatingChats,
            needsUpgrade: needsUpgrade,
            newProject: newProject
          )
          .fixedSize(horizontal: true, vertical: false)
          .okouHoverEffect(.capsule)
          .modifier(OkouGlassControl(shape: .capsule))
          .glassEffectUnion(id: "list-actions", namespace: controls)
          if canCollapse {
            Button(action: sidebar.toggleList) {
              OkouToolbarIcon("panel-left-close")
                .flipsForRightToLeftLayoutDirection(true)
                .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
                .contentShape(Rectangle())
            }
            .okouPlainButtonStyle(.capsule)
            .modifier(OkouGlassControl(shape: .capsule))
            .glassEffectUnion(id: "list-actions", namespace: controls)
            .accessibilityLabel("Hide sidebar")
            .accessibilityIdentifier("hide-sidebar")
          }
        }
      }
    }
    .frame(minHeight: headerHeight)
  }

  private var workspaceTitle: some View {
    Text(workspaceName)
      .redacted(
        reason: authentication.workspacePresentation(workspaceID, in: memberships) == nil
          ? .placeholder : []
      )
      .font(.okou(.headline))
      .lineLimit(1)
      .frame(maxWidth: .infinity, alignment: .leading)
      .opacity(isScrolled ? 0 : 1)
      .animation(OkouMotion.transition, value: isScrolled)
      // The switcher's label already names the workspace.
      .accessibilityHidden(true)
  }

  private var workspaceSwitcher: some View {
    Menu {
      // A picker draws the system's check beside the current workspace, and every row
      // carries its logo, as the web's switcher does.
      Picker("Workspace", selection: workspaceSelection) {
        ForEach((memberships ?? [])) { workspace in
          Label {
            Text(workspace.name)
          } icon: {
            OkouWorkspaceMenuLogos.image(
              workspaceID: workspace.id, hasImage: workspace.hasImage,
              cachedImage: authentication.presentation?.image("workspace:" + workspace.id))
          }
          .tag(workspace.id)
        }
      }
      .pickerStyle(.inline)
      .labelsHidden()
    } label: {
      let workspace = authentication.workspacePresentation(workspaceID, in: memberships)
      OkouWorkspaceGlassLogo(
        workspaceID: workspaceID, name: workspaceName,
        imageURL: workspace?.imageURL, hasImage: workspace?.hasImage ?? false,
        cachedImage: authentication.presentation?.image("workspace:" + workspaceID),
        usesSharedImage: true, metadataKnown: workspace != nil
      )
      .accessibilityHidden(true)
    }
    // Give the menu trigger its own highlight instead of relying on a Button style.
    .buttonStyle(.plain)
    .okouHoverEffect(.circle)
    .disabled(authentication.isSwitchingWorkspace || (memberships ?? []).isEmpty)
    .accessibilityLabel("Workspace: \(workspaceName)")
  }

  private var workspaceSelection: Binding<String> {
    Binding {
      workspaceID
    } set: { id in
      Task {
        do { try await authentication.switchWorkspace(id) } catch {
          accountError = error.localizedDescription
        }
      }
    }
  }
}
