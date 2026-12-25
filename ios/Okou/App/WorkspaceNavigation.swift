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
    if let container = controller as? WorkspaceColumnsController {
      container.display = context.environment.workspaceDisplay
      #if DEBUG || STAGING
        if container.additionalSafeAreaInsets != container.display.previewInsets {
          container.additionalSafeAreaInsets = container.display.previewInsets
        }
      #endif
    }
    guard let navigation = coordinator.navigation else { return }
    let onDeck = sidebar.path.last == .forYou
    navigation.popPan.requiresLeadingEdge = onDeck && forYouState == .showingCard
    let atColumnRoot = (sidebar.hasListColumn || coordinator.split != nil) && sidebar.path.count < 2
    navigation.popPan.isEnabled = !atColumnRoot && !(onDeck && forYouState == .busy)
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
    (controller as? WorkspaceColumnsController)?.reconcile = nil
    coordinator.split?.reconcile = nil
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
    private weak var container: WorkspaceColumnsController?
    weak var split: WorkspaceSplitViewController?
    var navigation: WorkspaceNavigationController? { split?.detail ?? container?.navigation }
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
      operation == .pop ? navigation?.popPan.transition : nil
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
      if sidebar.path == pathAtTransitionStart && (split == nil || sidebar.path.count > 1) {
        let stack = navigationController.viewControllers
        let settled: [WorkspacePage] = stack.compactMap { controller in
          if controller === container?.listPage { return nil }
          return controller === forYou ? .forYou : .chat
        }
        if settled != sidebar.visiblePages { sidebar.path = settled }
      }
      pathAtTransitionStart = nil
      presentation.finishTransition(showsChat: viewController === chat)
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
