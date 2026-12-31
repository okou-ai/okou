import SwiftUI
import UIKit

/// Keep the same editor and keyboard owner across interactive navigation.
final class WorkspaceChatHostingController: UIViewController {
  let content = UIHostingController(rootView: AnyView(EmptyView()))
  private let presentation: WorkspaceChatPresentation
  private var bottomConstraint: NSLayoutConstraint?
  var hasHorizontalFold = false {
    didSet {
      if hasHorizontalFold != oldValue && isViewLoaded { updateKeyboardAvoidance() }
    }
  }

  init(presentation: WorkspaceChatPresentation) {
    self.presentation = presentation
    super.init(nibName: nil, bundle: nil)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  private var keyboardLayout: (bottom: NSLayoutYAxisAnchor, regions: SafeAreaRegions) {
    #if DEBUG || STAGING
      // The preview already scales the entire canvas above the keyboard.
      if WorkspaceDisplay.isSizePreview { return (view.bottomAnchor, .container) }
    #endif
    // A horizontal fold needs the physical height left below the hinge. Otherwise let
    // SwiftUI animate the composer with the keyboard inside a full-height host.
    if hasHorizontalFold { return (view.keyboardLayoutGuide.topAnchor, .container) }
    return (view.bottomAnchor, .all)
  }

  private func updateKeyboardAvoidance() {
    let layout = keyboardLayout
    bottomConstraint?.isActive = false
    content.safeAreaRegions = layout.regions
    bottomConstraint = content.view.bottomAnchor.constraint(equalTo: layout.bottom)
    bottomConstraint?.isActive = true
  }

  override func viewDidLoad() {
    super.viewDidLoad()
    view.backgroundColor = UIColor(OkouColor.background)
    addChild(content)
    content.view.backgroundColor = view.backgroundColor
    content.view.translatesAutoresizingMaskIntoConstraints = false
    view.addSubview(content.view)
    view.keyboardLayoutGuide.usesBottomSafeArea = false
    NSLayoutConstraint.activate([
      content.view.topAnchor.constraint(equalTo: view.topAnchor),
      content.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      content.view.trailingAnchor.constraint(equalTo: view.trailingAnchor)
    ])
    updateKeyboardAvoidance()
    content.didMove(toParent: self)
  }

  override func viewIsAppearing(_ animated: Bool) {
    super.viewIsAppearing(animated)
    view.layoutIfNeeded()
  }

  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    // Focusing during the push makes UIKit slide in a gray snapshot of the keyboard.
    presentation.appear()
  }

  override func viewDidDisappear(_ animated: Bool) {
    super.viewDidDisappear(animated)
    presentation.disappear()
  }
}
