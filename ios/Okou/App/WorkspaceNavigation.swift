import SwiftUI
import UIKit

/// Keep one host per page across pushes, interactive pops and changes in window geometry.
struct WorkspaceNavigation<Sidebar: View, ForYou: View, Chat: View>: UIViewControllerRepresentable {
  let sidebar: SidebarInteraction
  let forYouState: ForYouStore.NavigationState
  @ViewBuilder let list: () -> Sidebar
  @ViewBuilder let forYou: () -> ForYou
  @ViewBuilder let chat: () -> Chat

  func makeCoordinator() -> Coordinator { Coordinator(sidebar: sidebar) }

  func makeUIViewController(context: Context) -> WorkspaceColumnsController {
    let coordinator = context.coordinator
    let container = WorkspaceColumnsController()
    updatePages(coordinator, environment: context.environment)
    coordinator.install(on: container)
    return container
  }

  func updateUIViewController(_ container: WorkspaceColumnsController, context: Context) {
    let navigation = container.navigation
    container.display = context.environment.workspaceDisplay
    let coordinator = context.coordinator
    updatePages(coordinator, environment: context.environment)
    let onDeck = sidebar.path.last == .forYou
    navigation.popPan.requiresLeadingEdge = onDeck && forYouState == .showingCard
    let atColumnRoot = sidebar.hasListColumn && sidebar.path.count < 2
    navigation.popPan.isEnabled = !atColumnRoot && !(onDeck && forYouState == .busy)
    // Reconcile in UIKit's layout lifecycle, outside SwiftUI's update transaction.
    container.view.setNeedsLayout()
  }

  private func updatePages(_ coordinator: Coordinator, environment: EnvironmentValues) {
    coordinator.list.rootView = AnyView(
      list().environment(\.chatRowTitleLines, sidebar.hasListColumn ? 2 : 1)
        .environment(\.self, environment))
    coordinator.forYou.rootView = AnyView(forYou().environment(\.self, environment))
    coordinator.chat.rootView = AnyView(
      chat()
        .environment(\.workspaceChatPresentation, coordinator.presentation)
        .environment(\.chatReadingHeight, environment.workspaceDisplay.readingHeight)
        .environment(\.self, environment))
  }

  static func dismantleUIViewController(
    _ container: WorkspaceColumnsController, coordinator: Coordinator
  ) {
    let navigation = container.navigation
    container.reconcile = nil
    navigation.delegate = nil
    navigation.popPan.isEnabled = false
    coordinator.sidebar.setTransitioning(false)
  }

  @MainActor
  final class Coordinator: NSObject, UINavigationControllerDelegate {
    let sidebar: SidebarInteraction
    // Returning to a page restores its host, including the card or draft the user left.
    let list = UIHostingController(rootView: AnyView(EmptyView()))
    let forYou = UIHostingController(rootView: AnyView(EmptyView()))
    let presentation: WorkspaceChatPresentation
    let chat: WorkspaceChatHostingController
    private weak var container: WorkspaceColumnsController?
    private var pathAtTransitionStart: [WorkspacePage]?

    init(sidebar: SidebarInteraction) {
      let presentation = WorkspaceChatPresentation()
      self.sidebar = sidebar
      self.presentation = presentation
      presentation.didBeginEditing = { [weak sidebar] in
        if let sidebar, sidebar.hasListColumn && sidebar.isOpen { sidebar.setOpen(false) }
      }
      chat = WorkspaceChatHostingController(presentation: presentation)
      forYou.view.backgroundColor = UIColor(ForYouCover.ground)
      // The chat's keyboard must not move the sidebar's list or footer during navigation.
      list.safeAreaRegions = .container
    }

    func install(on container: WorkspaceColumnsController) {
      self.container = container
      container.navigation.setViewControllers([list] + pages, animated: false)
      container.navigation.delegate = self
      container.reconcile = { [weak self] layout in self?.applySelection(layout) }
    }

    func navigationController(
      _ navigationController: UINavigationController,
      animationControllerFor operation: UINavigationController.Operation,
      from fromVC: UIViewController, to toVC: UIViewController
    ) -> (any UIViewControllerAnimatedTransitioning)? {
      operation == .pop ? container?.navigation.popPan.transition : nil
    }

    func navigationController(
      _ navigationController: UINavigationController,
      interactionControllerFor animationController: any UIViewControllerAnimatedTransitioning
    ) -> (any UIViewControllerInteractiveTransitioning)? {
      animationController as? WorkspacePopTransition
    }

    private var pages: [UIViewController] {
      sidebar.visiblePages.map { page in
        switch page {
        case .forYou: forYou
        case .chat: chat
        }
      }
    }

    private func applySelection(_ layout: SidebarInteraction.Layout) -> UIViewController? {
      guard let container else { return nil }
      let navigation = container.navigation
      guard pathAtTransitionStart == nil else { return list.parent === container ? list : nil }
      sidebar.arrange(layout)
      let paired = sidebar.hasListColumn
      let movingList = paired != (list.parent === container)
      if !paired { container.detachList() }
      let stack = paired ? pages : [list] + pages
      if navigation.viewControllers != stack {
        let animate = !movingList && navigation.topViewController !== stack.last
        navigation.setViewControllers(stack, animated: animate)
      }
      return paired ? list : nil
    }

    func navigationController(
      _ navigationController: UINavigationController, willShow viewController: UIViewController,
      animated: Bool
    ) {
      pathAtTransitionStart = sidebar.path
      sidebar.setTransitioning(true)
      let showsChat = viewController === chat
      presentation.beginTransition(showsChat: showsChat)
      let transition = navigationController.transitionCoordinator
      transition?.notifyWhenInteractionChanges { [weak self] context in
        if !showsChat && context.isCancelled { self?.presentation.cancelDeparture() }
      }
    }

    func navigationController(
      _ navigationController: UINavigationController, didShow viewController: UIViewController,
      animated: Bool
    ) {
      // Commit a gesture only after UIKit settles. A cancelled swipe keeps the same visit,
      // and a newer notification or deep link still gets its turn in the next layout.
      if sidebar.path == pathAtTransitionStart {
        let stack = navigationController.viewControllers
        let settled: [WorkspacePage] = stack.compactMap { controller in
          if controller === list { return nil }
          return controller === forYou ? .forYou : .chat
        }
        if settled != sidebar.visiblePages { sidebar.path = settled }
      }
      pathAtTransitionStart = nil
      presentation.finishTransition(showsChat: viewController === chat)
      sidebar.setTransitioning(false)
      container?.view.setNeedsLayout()
    }
  }
}

final class WorkspaceNavigationController: UINavigationController {
  private(set) lazy var popPan = WorkspacePopPanGestureRecognizer(navigation: self)

  override func viewDidLoad() {
    super.viewDidLoad()
    interactivePopGestureRecognizer?.isEnabled = false
    interactiveContentPopGestureRecognizer?.isEnabled = false
    view.addGestureRecognizer(popPan)
  }
}
