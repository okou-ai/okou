import UIKit

/// UIKit owns tiling, sidebar gestures and the transition to a single column.
final class WorkspaceSplitViewController: UISplitViewController {
  private let primary = UINavigationController()
  private let secondary = WorkspaceDetailColumn()
  private var detail: WorkspaceNavigationController { secondary.navigation }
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
    // UIKit recognizes a secondary controller whose first child is its navigation stack.
    secondary.loadViewIfNeeded()
    setViewController(secondary, for: .secondary)
    setViewController(compact, for: .compact)
    sidebar.splitView = self
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  func setListVisible(_ visible: Bool) {
    let link = secondary.follow(primary.view, in: self, showing: visible)
    if visible { show(.primary) } else { hide(.primary) }
    guard let link else { return }
    let transition = transitionCoordinator
    let coordinated = transition?.animate(alongsideTransition: nil) { [weak secondary] _ in
      secondary?.finish(link)
    }
    if coordinated != true { secondary.finish(link) }
  }

  override func viewDidLayoutSubviews() {
    super.viewDidLayoutSubviews()
    guard view.window != nil, navigation.popPan.transition == nil else { return }
    respectStatusBar()
    sidebar.arrange(isCollapsed ? .stack : .split(showingList: displayMode != .secondaryOnly))
    reconcile?()
  }

  // After Zoom on iPadOS 26 the expanded split can retain the floating
  // window's zero top inset even though the scene has restored its status bar.
  private func respectStatusBar() {
    guard let scene = view.window?.windowScene, let bar = scene.statusBarManager else { return }
    let frame = view.convert(bar.statusBarFrame, from: scene.coordinateSpace)
    let top = isCollapsed || bar.isStatusBarHidden ? 0 : frame.intersection(view.bounds).height
    let systemInset = max(0, view.safeAreaInsets.top - additionalSafeAreaInsets.top)
    let missing = max(0, top - systemInset)
    if additionalSafeAreaInsets.top != missing {
      additionalSafeAreaInsets.top = missing
    }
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

/// UIKit supplies the sidebar motion. Give the transcript and the SwiftUI composer
/// the same visible width on every frame instead of laying them out at different times.
private final class WorkspaceDetailColumn: UIViewController {
  let navigation = WorkspaceNavigationController()
  private var tracking: UIUpdateLink?

  override func viewDidLoad() {
    super.viewDidLoad()
    addChild(navigation)
    view.addSubview(navigation.view)
    navigation.didMove(toParent: self)
  }

  override func viewDidLayoutSubviews() {
    super.viewDidLayoutSubviews()
    // UIKit can extend the detail under the sidebar and encode the occupied
    // width in its safe area. Keep vertical insets for the header and keyboard.
    if tracking != nil {
      place(width: navigation.view.bounds.width)
    } else if let split = splitViewController, split.displayMode == .oneBesideSecondary {
      let available = split.view.bounds.width - split.primaryColumnWidth
      place(width: min(view.safeAreaLayoutGuide.layoutFrame.width, max(0, available)))
    } else {
      place(width: view.bounds.width)
    }
  }

  private func place(width: CGFloat) {
    let rtl = view.effectiveUserInterfaceLayoutDirection == .rightToLeft
    UIView.performWithoutAnimation {
      navigation.view.frame = CGRect(
        x: rtl ? 0 : view.bounds.width - width, y: 0, width: width, height: view.bounds.height)
    }
  }

  func follow(_ sidebar: UIView, in split: UISplitViewController, showing: Bool) -> UIUpdateLink? {
    guard view.window != nil, !UIAccessibility.isReduceMotionEnabled else { return nil }
    tracking?.isEnabled = false
    view.backgroundColor = navigation.topViewController?.view.backgroundColor
    let link = UIUpdateLink(view: view) { [weak self, weak sidebar, weak split] _, _ in
      guard let self, let split, let root = split.view.layer.presentation(),
        let column = sidebar?.layer.presentation()
      else { return }
      let visible = root.convert(column.bounds, from: column).intersection(root.bounds)
      // On insertion the layer can report its endpoint before the slide starts.
      // The final layout owns that width once the coordinator finishes.
      if showing && visible.width >= split.primaryColumnWidth { return }
      self.place(width: root.bounds.width - visible.width)
    }
    tracking = link
    link.requiresContinuousUpdates = true
    link.isEnabled = true
    return link
  }

  func finish(_ link: UIUpdateLink) {
    link.isEnabled = false
    guard tracking === link else { return }
    tracking = nil
    view.setNeedsLayout()
  }
}
