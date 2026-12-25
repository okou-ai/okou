import UIKit

/// Only the list moves between the navigation stack and the leading column. The detail
/// navigation controller stays attached, including its keyboard, edit selection and sheets.
final class WorkspaceColumnsController: UIViewController {
  let navigation = WorkspaceNavigationController()
  // UIKit can retain the outgoing top view after changing the stack. Give it a
  // permanent page of its own so it never owns the list host that changes parents.
  let listPage = UIViewController()
  var display = WorkspaceDisplay()
  var reconcile: ((SidebarInteraction.Layout) -> Void)?
  private let separator = UIView()
  private weak var leading: UIViewController?
  private var previousLayout: WorkspaceColumns?
  private weak var outgoingList: UIView?

  override func viewDidLoad() {
    super.viewDidLoad()
    navigation.setNavigationBarHidden(true, animated: false)
    addChild(navigation)
    view.addSubview(navigation.view)
    navigation.didMove(toParent: self)
    separator.backgroundColor = .separator
    view.addSubview(separator)
  }

  override func viewDidLayoutSubviews() {
    super.viewDidLayoutSubviews()
    let bounds = view.bounds
    guard !bounds.isEmpty else { return }
    // Do not replace the stack in the middle of a swipe, including a cancelled one.
    // didShow requests another layout once the transition settles.
    guard navigation.popPan.transition == nil else { return }
    let layout = columnLayout
    reconcile?(layout.mode)
    previousLayout = layout
    applyFrames(layout)
  }

  func placeList(_ list: UIViewController, inColumn: Bool) {
    let destination = inColumn ? self : listPage
    guard list.parent !== destination else { return }
    let layout = columnLayout
    // Only a toggle inside the same window slides. Resizes, folds and returning
    // from a pop already have their own layout or navigation transition.
    let slide =
      layout.mode == .columns && previousLayout == layout && view.window != nil
      && navigation.topViewController !== listPage && !UIAccessibility.isReduceMotionEnabled
    let current = (outgoingList ?? leading?.view)?.layer.presentation()?.frame
    outgoingList?.removeFromSuperview()
    // The real list must be available on the stack immediately for a back swipe.
    let snapshot = slide && !inColumn ? list.view.snapshotView(afterScreenUpdates: false) : nil
    if list.parent != nil {
      list.willMove(toParent: nil)
      list.view.removeFromSuperview()
      list.removeFromParent()
    }
    leading = inColumn ? list : nil
    destination.addChild(list)
    list.view.frame = inColumn ? layout.list : destination.view.bounds
    list.view.autoresizingMask = inColumn ? [] : [.flexibleWidth, .flexibleHeight]
    destination.view.addSubview(list.view)
    list.didMove(toParent: destination)

    guard slide else { return }
    if let snapshot {
      snapshot.isUserInteractionEnabled = false
      snapshot.accessibilityElementsHidden = true
      view.addSubview(snapshot)
      outgoingList = snapshot
    }
    let offset = layout.list.minX < layout.detail.minX ? -layout.list.width : layout.list.width
    let hidden = layout.list.offsetBy(dx: offset, dy: 0)
    let start = current ?? (inColumn ? hidden : layout.list)
    (snapshot ?? leading?.view)?.frame = start
    separator.frame = layout.separator.offsetBy(dx: start.minX - layout.list.minX, dy: 0)
    UIView.animate(
      withDuration: OkouMotion.transitionDuration, delay: 0,
      options: [.curveEaseInOut, .beginFromCurrentState, .allowUserInteraction]
    ) {
      snapshot?.frame = hidden
      self.applyFrames(layout)
      self.navigation.view.layoutIfNeeded()
    } completion: { _ in
      snapshot?.removeFromSuperview()
    }
  }

  private func applyFrames(_ layout: WorkspaceColumns) {
    leading?.view.frame = layout.list
    navigation.view.frame = leading == nil ? view.bounds : layout.detail
    separator.isHidden = leading == nil || layout.mode == .book
    separator.frame = layout.separator
  }

  private var columnLayout: WorkspaceColumns {
    WorkspaceColumns(
      bounds: view.bounds, insets: view.safeAreaInsets, division: display.division,
      regular: display.regular,
      accessibility: traitCollection.preferredContentSizeCategory.isAccessibilityCategory,
      rtl: view.effectiveUserInterfaceLayoutDirection == .rightToLeft,
      scale: traitCollection.displayScale)
  }
}

/// Work in the window's coordinates. Keyboard height is deliberately not a column breakpoint.
private struct WorkspaceColumns: Equatable {
  var mode = SidebarInteraction.Layout.stack
  var list = CGRect.zero
  var detail = CGRect.zero
  var separator = CGRect.zero

  init(
    bounds: CGRect, insets: UIEdgeInsets, division: CGRect?, regular: Bool,
    accessibility: Bool, rtl: Bool, scale: CGFloat
  ) {
    if let division {
      guard division.height > division.width else { return }
      let left = bounds.divided(atDistance: division.minX - bounds.minX, from: .minXEdge).slice
      let right = bounds.divided(atDistance: bounds.maxX - division.maxX, from: .maxXEdge).slice
      guard min(left.width, right.width) >= 280 else { return }
      mode = .book
      list = rtl ? right : left
      detail = rtl ? left : right
      return
    }
    let listWidth: CGFloat = 320
    let minimumChatWidth: CGFloat = 420
    let safe = bounds.inset(by: insets)
    // The vertical controls live in the system's side inset, outside the safe width.
    guard regular, !accessibility, safe.width >= listWidth + minimumChatWidth else {
      return
    }
    mode = .columns
    let edge: CGRectEdge = rtl ? .maxXEdge : .minXEdge
    let width = listWidth + (rtl ? insets.right : insets.left)
    let split = bounds.divided(atDistance: width, from: edge)
    list = split.slice
    (separator, detail) = split.remainder.divided(atDistance: 1 / max(1, scale), from: edge)
  }
}
