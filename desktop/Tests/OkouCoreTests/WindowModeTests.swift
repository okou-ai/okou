import AppKit
import OkouCore
import XCTest

final class WindowModeTests: XCTestCase {
  @MainActor
  func testViewShortcutsFollowVisibleTabsAcrossComputersChanges() {
    let menu = NSMenu(title: "View")
    let items = WindowMode.allCases.map { mode in
      (mode, menu.addItem(withTitle: mode.rawValue, action: nil, keyEquivalent: ""))
    }

    func shortcuts(computersAvailable: Bool) -> [String] {
      let modes = WindowMode.visible(computersAvailable: computersAvailable)
      for (mode, item) in items { mode.updateMenuItem(item, in: modes) }
      for item in menu.items where item.isHidden {
        XCTAssertEqual(item.keyEquivalent, "")
      }
      return menu.items.filter { !$0.isHidden }.map { item in
        XCTAssertEqual(item.keyEquivalentModifierMask, .command)
        return "\(item.keyEquivalent) \(item.title)"
      }
    }

    let withComputers = ["1 Status", "2 Computers", "3 Logs", "4 Settings"]
    XCTAssertEqual(shortcuts(computersAvailable: true), withComputers)
    XCTAssertEqual(shortcuts(computersAvailable: false), ["1 Status", "2 Logs", "3 Settings"])
    XCTAssertEqual(shortcuts(computersAvailable: true), withComputers)
  }
}
