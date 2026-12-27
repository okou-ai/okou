import SwiftUI
import UIKit

/// The shared chat filters, with Chats as the native default label.
extension ChatListFilter {
  var title: String {
    switch self {
    case .recent: String(localized: "Chats")
    case .unread: String(localized: "Unread")
    case .archived: String(localized: "Archived")
    case .muted: String(localized: "Muted")
    }
  }

  var icon: String {
    switch self {
    case .recent: "message-circle"
    case .unread: "mail"
    case .archived: "archive"
    case .muted: "bell-off"
    }
  }
}

/// UIKit owns menu activation and presentation. The header supplies the glass and pointer outline.
struct ChatListFilterMenu: UIViewRepresentable {
  let store: WorkspaceStore
  @Binding var selection: ChatListFilter
  /// Whether a chat is unread: one the read-state snapshot marks, or a chat that is not muted in
  /// the list, from the values the sidebar resolves.
  let hasUnreadChats: Bool
  /// Whether Mark all as read is in flight, so a changed state rebuilds the menu.
  let markingAllRead: Bool
  /// Whether a chat write is in flight, so one that starts or ends rebuilds the menu.
  let updatingChats: Bool
  /// Whether the workspace requires an update, so a changed requirement rebuilds the menu.
  let needsUpgrade: Bool
  /// Names a new Project; the sidebar owns its name dialog.
  let newProject: () -> Void

  func makeUIView(context: Context) -> UIButton {
    let button = UIButton(type: .system)
    button.showsMenuAsPrimaryAction = true
    button.accessibilityIdentifier = "chat-list-filter"
    button.accessibilityLabel = String(localized: "Chat list")
    return button
  }

  func updateUIView(_ button: UIButton, context: Context) {
    let filter = selection
    // The header supplies the glass around the icon or the wider named filter.
    var configuration = UIButton.Configuration.plain()
    configuration.image = OkouIcon.uiImage("list-filter")
    configuration.contentInsets = NSDirectionalEdgeInsets(
      top: 0, leading: filter == .recent ? 0 : OkouSpace.lg,
      bottom: 0, trailing: filter == .recent ? 0 : OkouSpace.lg)
    if filter != .recent {
      configuration.title = filter.title
      configuration.imagePadding = OkouSpace.six
      let titleAttributes = UIConfigurationTextAttributesTransformer { attributes in
        var attributes = attributes
        attributes.font = OkouTypography.font(
          ofSize: UIFont.preferredFont(forTextStyle: .callout).pointSize, weight: .medium)
        return attributes
      }
      configuration.titleTextAttributesTransformer = titleAttributes
    }
    button.configuration = configuration
    button.tintColor = UIColor(OkouColor.foreground)
    button.accessibilityValue = filter.title

    let selection = $selection
    let filters = ChatListFilter.allCases.map { option in
      UIAction(
        title: option.title, image: OkouIcon.uiImage(option.icon),
        state: option == filter ? .on : .off
      ) { _ in selection.wrappedValue = option }
    }
    var groups: [UIMenuElement] = [
      UIMenu(options: [.displayInline, .singleSelection], children: filters)
    ]
    let list = store.list
    let enabled = !markingAllRead && !updatingChats && hasUnreadChats
    groups.append(
      UIMenu(
        options: .displayInline,
        children: [
          UIAction(
            title: String(localized: "Mark all as read"), image: OkouIcon.uiImage("check-check"),
            attributes: enabled ? [] : .disabled
          ) { _ in Task { await list.markAllRead() } }
        ]))
    let newProject = newProject
    groups.append(
      UIMenu(
        options: .displayInline,
        children: [
          UIAction(
            title: String(localized: "New project"), image: OkouIcon.uiImage("folder-plus"),
            attributes: needsUpgrade ? .disabled : []
          ) { _ in newProject() }
        ]))
    let menu = UIMenu(children: groups)
    button.menu = menu
    button.contextMenuInteraction?.updateVisibleMenu { _ in menu }
  }

  func sizeThatFits(_ proposal: ProposedViewSize, uiView: UIButton, context: Context) -> CGSize? {
    CGSize(
      width: max(OkouControl.minimumTarget, uiView.intrinsicContentSize.width),
      height: OkouControl.minimumTarget)
  }

  static func dismantleUIView(_ button: UIButton, coordinator: ()) {
    button.contextMenuInteraction?.dismissMenu()
  }
}
