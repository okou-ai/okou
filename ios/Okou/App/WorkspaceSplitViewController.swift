import UIKit

/// UIKit owns both columns, including resizing, sidebar gestures and the compact transition.
/// Keep the same navigation controllers installed when a window changes size.
final class WorkspaceSplitViewController: UISplitViewController, UISplitViewControllerDelegate {
  let detail = WorkspaceNavigationController()
  var reconcile: (() -> Void)?
  private let sidebar: SidebarInteraction
  private var presentedPath: [WorkspacePage]

  init(sidebar: SidebarInteraction, list: UIViewController, pages: [UIViewController]) {
    self.sidebar = sidebar
    presentedPath = sidebar.path
    super.init(style: .doubleColumn)
    delegate = self
    preferredSplitBehavior = .tile
    preferredDisplayMode = .oneBesideSecondary
    preferredPrimaryColumnWidth = 320
    minimumSecondaryColumnWidth = 420
    // The workspace headers already provide the glass buttons on both pages.
    displayModeButtonVisibility = .never
    let primary = UINavigationController(rootViewController: list)
    primary.setNavigationBarHidden(true, animated: false)
    detail.setNavigationBarHidden(true, animated: false)
    detail.setViewControllers(pages, animated: false)
    setViewController(primary, for: .primary)
    setViewController(detail, for: .secondary)
    sidebar.splitView = self
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  override func viewDidLayoutSubviews() {
    super.viewDidLayoutSubviews()
    guard view.window != nil, detail.popPan.transition == nil else { return }
    sidebar.arrange(isCollapsed ? .stack : .split(showingList: displayMode != .secondaryOnly))
    reconcile?()
  }

  func presentSelection(_ pages: [UIViewController]) {
    let previous = presentedPath
    let path = sidebar.path
    presentedPath = path
    // A sidebar choice replaces the detail root. Only a source opened from a card
    // goes on top of that root and has a real Back destination in the detail.
    if !pages.isEmpty && detail.viewControllers != pages {
      let nested = path.count > 1 || (previous.count > 1 && path == [.forYou])
      detail.setViewControllers(pages, animated: nested)
    }
    guard path != previous else { return }
    if path.isEmpty {
      show(.primary)
    } else if (isCollapsed && previous.isEmpty) || displayMode == .oneOverSecondary {
      show(.secondary)
    }
  }

  func splitViewController(
    _ svc: UISplitViewController,
    topColumnForCollapsingToProposedTopColumn proposedTopColumn: UISplitViewController.Column
  ) -> UISplitViewController.Column {
    sidebar.isOpen ? .primary : .secondary
  }

  func splitViewController(
    _ svc: UISplitViewController, didShow column: UISplitViewController.Column
  ) {
    // A system swipe back to the list in a compact window also changes the selection.
    if isCollapsed && column == .primary && presentedPath == sidebar.path && !sidebar.isOpen {
      sidebar.setOpen(true)
    }
  }
}
