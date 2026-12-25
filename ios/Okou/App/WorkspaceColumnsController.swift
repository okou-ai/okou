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
    leading?.view.frame = layout.list
    navigation.view.frame = leading == nil ? bounds : layout.detail
    separator.isHidden = leading == nil || layout.mode == .book
    separator.frame = layout.separator
  }

  func placeList(_ list: UIViewController, inColumn: Bool) {
    let destination = inColumn ? self : listPage
    guard list.parent !== destination else { return }
    if list.parent != nil {
      list.willMove(toParent: nil)
      list.view.removeFromSuperview()
      list.removeFromParent()
    }
    leading = inColumn ? list : nil
    destination.addChild(list)
    list.view.frame = inColumn ? columnLayout.list : destination.view.bounds
    list.view.autoresizingMask = inColumn ? [] : [.flexibleWidth, .flexibleHeight]
    destination.view.addSubview(list.view)
    list.didMove(toParent: destination)
  }

  private var columnLayout: WorkspaceColumns {
    WorkspaceColumns(
      bounds: view.bounds, insets: view.safeAreaInsets, division: display.division,
      regular: display.regular,
      accessibility: traitCollection.preferredContentSizeCategory.isAccessibilityCategory,
      verticalBar: display.barEdge != nil,
      rtl: view.effectiveUserInterfaceLayoutDirection == .rightToLeft,
      scale: traitCollection.displayScale)
  }
}

/// Work in the window's coordinates. Keyboard height is deliberately not a column breakpoint.
private struct WorkspaceColumns {
  var mode = SidebarInteraction.Layout.stack
  var list = CGRect.zero
  var detail = CGRect.zero
  var separator = CGRect.zero

  init(
    bounds: CGRect, insets: UIEdgeInsets, division: CGRect?, regular: Bool,
    accessibility: Bool, verticalBar: Bool, rtl: Bool, scale: CGFloat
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
    let barWidth = verticalBar ? OkouControl.minimumTarget + 2 * OkouSpace.lg : 0
    guard regular, !accessibility, safe.width - barWidth >= listWidth + minimumChatWidth else {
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
