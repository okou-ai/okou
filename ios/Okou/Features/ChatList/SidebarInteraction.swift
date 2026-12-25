import Observation
import UIKit

enum WorkspacePage {
  case forYou, chat
}

@MainActor @Observable
final class SidebarInteraction {
  enum Layout {
    case stack, columns, book
  }

  private(set) var layout = Layout.stack
  private var prefersDetailOnly = false

  /// Resizing never selects a row or starts a new feedback visit.
  var hasListColumn: Bool {
    layout == .book || (layout == .columns && (!prefersDetailOnly || isOpen))
  }

  /// On iPad only the conversation moves above the keyboard.
  var followsChatKeyboard: Bool {
    hasListColumn && UIDevice.current.userInterfaceIdiom != .pad
  }

  var visiblePages: [WorkspacePage] {
    hasListColumn && isOpen ? [.chat] : path
  }

  func arrange(_ next: Layout) {
    if layout != next { layout = next }
  }

  func toggleList() {
    switch layout {
    case .stack: setOpen(true)
    case .columns:
      let hide = hasListColumn
      if isOpen { setOpen(false) }
      prefersDetailOnly = hide
    case .book: break
    }
  }

  /// The list is the root of the compact path, even when visible alongside its detail.
  var path: [WorkspacePage] = [] {
    didSet {
      if oldValue != path { beginVisit() }
    }
  }
  /// Returning to the same page starts a new opportunity for feedback.
  private(set) var visit = UUID()

  func beginVisit() { visit = UUID() }

  var isOpen: Bool { path.isEmpty }
  var showsChat: Bool { visiblePages.last == .chat }
  private(set) var isTransitioning = false

  func openForYou() { path = [.forYou] }

  func goBack() {
    _ = path.popLast()
  }

  func setTransitioning(_ transitioning: Bool) {
    isTransitioning = transitioning
  }

  func setOpen(_ open: Bool) {
    path = open ? [] : [.chat]
  }
}
