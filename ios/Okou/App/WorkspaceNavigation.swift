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

  func makeUIViewController(context: Context) -> UIViewController {
    let coordinator = context.coordinator
    updatePages(coordinator, environment: context.environment)
    if UIDevice.current.userInterfaceIdiom == .pad {
      return coordinator.makeSplitView()
    }
    let container = WorkspaceColumnsController()
    coordinator.install(on: container)
    return container
  }

  func updateUIViewController(_ controller: UIViewController, context: Context) {
    let coordinator = context.coordinator
    updatePages(coordinator, environment: context.environment)
    let display = context.environment.workspaceDisplay
    coordinator.container?.display = display
    #if DEBUG || STAGING
      if coordinator.container?.additionalSafeAreaInsets != display.previewInsets {
        coordinator.container?.additionalSafeAreaInsets = display.previewInsets
      }
    #endif
    let onDeck = sidebar.path.last == .forYou
    let edgeOnly = onDeck && forYouState == .showingCard
    let canReturn = !onDeck || forYouState != .busy
    let atColumnRoot = (sidebar.hasListColumn || coordinator.split != nil) && sidebar.path.count < 2
    coordinator.navigation?.popPan.requiresLeadingEdge = edgeOnly
    coordinator.navigation?.popPan.isEnabled = !atColumnRoot && canReturn
    // UIKit pushes the secondary column onto the primary stack when collapsed.
    // Only one stack should handle a swipe, including when a card opens a source.
    coordinator.split?.primary.popPan.requiresLeadingEdge = edgeOnly
    coordinator.split?.primary.popPan.isEnabled =
      sidebar.layout == .stack && sidebar.path.count == 1 && canReturn
    // Reconcile in UIKit's layout lifecycle, outside SwiftUI's update transaction.
    controller.view.setNeedsLayout()
  }

  private func updatePages(_ coordinator: Coordinator, environment: EnvironmentValues) {
    coordinator.list.rootView = AnyView(list().environment(\.self, environment))
    coordinator.forYou.rootView = AnyView(forYou().environment(\.self, environment))
    coordinator.chat.content.rootView = AnyView(
      chat()
        .environment(\.workspaceChatPresentation, coordinator.presentation)
        .environment(\.self, environment))
  }

  static func dismantleUIViewController(
    _ controller: UIViewController, coordinator: Coordinator
  ) {
    coordinator.container?.reconcile = nil
    coordinator.split?.reconcile = nil
    coordinator.split?.primary.delegate = nil
    coordinator.split?.primary.popPan.isEnabled = false
    coordinator.navigation?.delegate = nil
    coordinator.navigation?.popPan.isEnabled = false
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
    weak var container: WorkspaceColumnsController?
    weak var split: WorkspaceSplitViewController?
    var navigation: WorkspaceNavigationController? { split?.detail ?? container?.navigation }
    private weak var transitioningNavigation: UINavigationController?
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
      // A list pushed behind the chat must stay put during interactive navigation.
      list.safeAreaRegions = .container
    }

    func makeSplitView() -> WorkspaceSplitViewController {
      let split = WorkspaceSplitViewController(
        sidebar: sidebar, list: list, pages: sidebar.isOpen ? [chat] : pages)
      self.split = split
      split.primary.delegate = self
      split.detail.delegate = self
      split.reconcile = { [weak self] in
        guard let self, pathAtTransitionStart == nil else { return }
        self.split?.presentSelection(pages)
      }
      return split
    }

    func install(on container: WorkspaceColumnsController) {
      self.container = container
      container.placeList(list, inColumn: false)
      container.navigation.setViewControllers([container.listPage] + pages, animated: false)
      container.navigation.delegate = self
      container.reconcile = { [weak self] layout in self?.applySelection(layout) }
    }

    func navigationController(
      _ navigationController: UINavigationController,
      animationControllerFor operation: UINavigationController.Operation,
      from fromVC: UIViewController, to toVC: UIViewController
    ) -> (any UIViewControllerAnimatedTransitioning)? {
      operation == .pop
        ? (navigationController as? WorkspaceNavigationController)?.popPan.transition : nil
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

    private func applySelection(_ layout: SidebarInteraction.Layout) {
      guard let container, pathAtTransitionStart == nil else { return }
      let navigation = container.navigation
      sidebar.arrange(layout)
      let paired = sidebar.hasListColumn
      let movingList = paired != (list.parent === container)
      if movingList {
        list.safeAreaRegions = sidebar.followsChatKeyboard ? .all : .container
        container.placeList(list, inColumn: paired)
      }
      let stack = paired ? pages : [container.listPage] + pages
      if navigation.viewControllers != stack {
        let animate = !movingList && navigation.topViewController !== stack.last
        navigation.setViewControllers(stack, animated: animate)
      }
    }

    func navigationController(
      _ navigationController: UINavigationController, willShow viewController: UIViewController,
      animated: Bool
    ) {
      if navigationController === split?.primary && split?.primary.popPan.transition == nil {
        return
      }
      transitioningNavigation = navigationController
      pathAtTransitionStart = sidebar.path
      sidebar.setTransitioning(true)
      presentation.beginTransition(showsChat: viewController === chat)
    }

    func navigationController(
      _ navigationController: UINavigationController, didShow viewController: UIViewController,
      animated: Bool
    ) {
      // Commit a gesture only after UIKit settles. A cancelled swipe keeps the same visit,
      // and a newer notification or deep link still gets its turn in the next layout.
      guard navigationController === transitioningNavigation else { return }
      let isPrimary = navigationController === split?.primary
      if isPrimary {
        if viewController === list && sidebar.path == pathAtTransitionStart {
          sidebar.setOpen(true)
        }
      } else if sidebar.path == pathAtTransitionStart && (split == nil || sidebar.path.count > 1) {
        let stack = navigationController.viewControllers
        let settled: [WorkspacePage] = stack.compactMap { controller in
          if controller === container?.listPage { return nil }
          return controller === forYou ? .forYou : .chat
        }
        if settled != sidebar.visiblePages { sidebar.path = settled }
      }
      transitioningNavigation = nil
      pathAtTransitionStart = nil
      presentation.finishTransition(
        showsChat: isPrimary ? sidebar.showsChat : viewController === chat)
      sidebar.setTransitioning(false)
      split?.view.setNeedsLayout()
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
