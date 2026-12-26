import SwiftUI
import UIKit

/// Let the page, which persists through interactive navigation, own keyboard avoidance.
/// On a cancelled pop the keyboard can stay up without another keyboard-show notification.
final class WorkspaceChatHostingController: UIViewController {
  let content = UIHostingController(rootView: AnyView(EmptyView()))
  private let presentation: WorkspaceChatPresentation

  init(presentation: WorkspaceChatPresentation) {
    self.presentation = presentation
    super.init(nibName: nil, bundle: nil)
    content.safeAreaRegions = .container
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  private var editorBottom: NSLayoutYAxisAnchor {
    #if DEBUG || STAGING
      // The preview scales the entire canvas into the space above the keyboard.
      // The device keyboard guide uses unscaled coordinates inside that canvas.
      if WorkspaceDisplay.isSizePreview { return view.bottomAnchor }
    #endif
    return view.keyboardLayoutGuide.topAnchor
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
      content.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      content.view.bottomAnchor.constraint(equalTo: editorBottom)
    ])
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
