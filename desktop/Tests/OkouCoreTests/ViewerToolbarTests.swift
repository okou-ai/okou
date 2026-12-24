import AppKit
import SwiftUI
import XCTest

@testable import ComputerSessionUI
@testable import OkouCore

@MainActor
final class ViewerToolbarTests: XCTestCase {
  func testToolsStayVisibleAcrossControlAndWindowChanges() async throws {
    _ = NSApplication.shared
    let input = ComputerInput(
      format: DesktopFormat(
        width: 1920, height: 1080, codec: 1, pixelScroll: true, localCursor: false),
      control: false, write: { _ in }, disconnected: { XCTFail("Unexpected disconnect") })
    input.present()
    defer { input.close() }
    let toolbar = ViewerToolbar(
      input: input, paused: false, fullScreen: false, canPan: true, hand: .constant(false),
      focus: {}, toggleFullScreen: {}, disconnect: {},
      navigation: { Text("Studio Mac / Desktop").fixedSize() }, panel: { _ in EmptyView() })
    let host = NSHostingView(rootView: toolbar)
    host.sizingOptions = []
    let window = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1100, height: 120), styleMask: [.titled, .resizable],
      backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = host
    window.orderFront(nil)
    defer { window.close() }

    let tools = ["Shortcuts", "Clipboard", "Display", "Full screen", "Disconnect"]
    try checkVisible(tools + ["Take control"], in: host)
    XCTAssertTrue(try button("Take control", in: host).accessibilityPerformPress())
    await Task.yield()
    XCTAssertTrue(input.controlling)
    // The smallest Computers window leaves 595 points beside the sidebar.
    for width in [595, 780, 1100] {
      window.setContentSize(NSSize(width: width, height: 120))
      XCTAssertEqual(host.bounds.width, CGFloat(width), accuracy: 1)
      try checkVisible(tools + ["Pan", "Stop control"], in: host)
    }
    XCTAssertTrue(try button("Stop control", in: host).accessibilityPerformPress())
    await Task.yield()
    XCTAssertFalse(input.controlling)
    XCTAssertTrue(input.hasVideo)
    try checkVisible(tools + ["Take control"], in: host)
  }

  private func checkVisible(_ titles: [String], in host: NSView) throws {
    host.layoutSubtreeIfNeeded()
    host.displayIfNeeded()
    let bounds = host.accessibilityFrame().insetBy(dx: -1, dy: -1)
    var frames: [CGRect] = []
    for title in titles {
      let frame = try button(title, in: host).accessibilityFrame()
      XCTAssertFalse(frame.isEmpty, title)
      XCTAssertTrue(bounds.contains(frame), "\(title) \(frame) outside \(bounds)")
      XCTAssertFalse(frames.contains { $0.intersects(frame) }, "Overlapping button: \(title)")
      frames.append(frame)
    }
  }

  private func button(_ title: String, in host: NSView) throws -> any NSAccessibilityProtocol {
    func find(_ element: any NSAccessibilityProtocol) -> (any NSAccessibilityProtocol)? {
      if element.accessibilityRole() == .button,
        element.accessibilityLabel() == title || element.accessibilityTitle() == title
      {
        return element
      }
      for case let child as any NSAccessibilityProtocol in element.accessibilityChildren() ?? [] {
        if let button = find(child) { return button }
      }
      return nil
    }
    return try XCTUnwrap(find(host), "Missing toolbar button: \(title)")
  }
}
