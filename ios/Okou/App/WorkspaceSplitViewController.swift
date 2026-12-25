import UIKit

/// UIKit owns tiling, sidebar gestures and the transition to a single column.
final class WorkspaceSplitViewController: UISplitViewController {
  private let primary = UINavigationController()
  private let detail = WorkspaceNavigationController()
  private let compact = WorkspaceNavigationController()
  private var usingCompact = false
  private let sidebar: SidebarInteraction
  private let list: UIViewController
  var reconcile: (() -> Void)?

  var navigation: WorkspaceNavigationController { usingCompact ? compact : detail }

  init(sidebar: SidebarInteraction, list: UIViewController, pages: [UIViewController]) {
    self.sidebar = sidebar
    self.list = list
    super.init(style: .doubleColumn)
    preferredSplitBehavior = .tile
    preferredDisplayMode = .oneBesideSecondary
    preferredPrimaryColumnWidth = 320
    minimumSecondaryColumnWidth = 420
    // The workspace headers already provide the glass buttons on both pages.
    displayModeButtonVisibility = .never
    for controller in [primary, detail, compact] {
      controller.setNavigationBarHidden(true, animated: false)
    }
    primary.setViewControllers([list], animated: false)
    detail.setViewControllers(pages, animated: false)
    setViewController(primary, for: .primary)
    setViewController(detail, for: .secondary)
    setViewController(compact, for: .compact)
    sidebar.splitView = self
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  override func viewDidLayoutSubviews() {
    super.viewDidLayoutSubviews()
    guard view.window != nil, navigation.popPan.transition == nil else { return }
    sidebar.arrange(isCollapsed ? .stack : .split(showingList: displayMode != .secondaryOnly))
    reconcile?()
  }

  func presentSelection(_ pages: [UIViewController]) {
    let moving = usingCompact != isCollapsed
    if moving {
      // The collapsed column has its own navigation stack. Release the hosts from
      // the old stack before installing them in the new one, preserving each visit.
      let previous = navigation
      let delegate = previous.delegate
      previous.delegate = nil
      previous.setViewControllers([], animated: false)
      usingCompact = isCollapsed
      primary.setViewControllers(usingCompact ? [] : [list], animated: false)
      navigation.delegate = delegate
    }
    let stack = usingCompact ? [list] + pages : pages
    guard navigation.viewControllers != stack else { return }
    // Only a source opened from a card goes on top of an expanded detail root.
    let nested = stack.count > 1 || navigation.viewControllers.first === stack.last
    let animate = !moving && (usingCompact || nested) && navigation.topViewController !== stack.last
    navigation.setViewControllers(stack, animated: animate)
  }
}
