import Observation
import SwiftUI
import UIKit

/// Navigation owns when a retained chat editor may acquire focus, not its window attachment.
@MainActor @Observable
final class WorkspaceChatPresentation {
  private(set) var allowsFocus = false
  private(set) var isTransitioning = false
  private(set) var keepsComposerExpanded = false
  @ObservationIgnored var didBeginEditing: (() -> Void)?
  @ObservationIgnored private weak var focusedInput: ComposerTextView?
  @ObservationIgnored private weak var deferredInput: ComposerTextView?
  @ObservationIgnored private weak var departingInput: ComposerTextView?

  func deferFocus(_ input: ComposerTextView) {
    deferredInput = input
  }

  func didFocus(_ input: ComposerTextView) {
    focusedInput = input
    // Editing a detail first shown alongside the list should keep it in front on collapse.
    didBeginEditing?()
  }

  func beginTransition(showsChat: Bool) {
    isTransitioning = true
    if !showsChat {
      departingInput = focusedInput?.isFirstResponder == true ? focusedInput : nil
      keepsComposerExpanded = departingInput != nil
      deferredInput = nil
      allowsFocus = false
    }
  }

  func appear() {
    allowsFocus = true
    let input = deferredInput
    deferredInput = nil
    input?.resumeFocus()
  }

  func finishTransition(showsChat: Bool) {
    allowsFocus = showsChat
    if showsChat {
      cancelDeparture()
    } else {
      focusedInput?.setFocused(false)
      deferredInput = nil
    }
    departingInput = nil
    keepsComposerExpanded = false
    isTransitioning = false
  }

  func cancelDeparture() {
    // Restore focus as UIKit starts the interactive rollback, keeping the native selection.
    allowsFocus = true
    departingInput?.setFocused(true)
  }

  func disappear() {
    allowsFocus = false
  }
}

extension EnvironmentValues {
  @Entry var workspaceChatPresentation: WorkspaceChatPresentation?
}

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
      content.view.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor)
    ])
    content.didMove(toParent: self)
  }

  override func viewIsAppearing(_ animated: Bool) {
    super.viewIsAppearing(animated)
    // The incoming page has its final geometry, before UIKit starts its transition.
    view.layoutIfNeeded()
    presentation.appear()
  }

  override func viewDidDisappear(_ animated: Bool) {
    super.viewDidDisappear(animated)
    presentation.disappear()
  }
}
