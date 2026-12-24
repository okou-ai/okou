import AppKit
import SwiftUI
import XCTest

@testable import ComputerSessionUI
@testable import OkouCore

@MainActor
final class ViewerToolbarTests: XCTestCase {
  func testToolsStayVisibleAcrossControlAndWindowChanges() async throws {
    let app = NSApplication.shared
    // Tell this process an accessibility client is inspecting the hosted SwiftUI tree.
    let enhanced = NSAccessibility.Attribute(rawValue: "AXEnhancedUserInterface")
    let previous = app.accessibilityAttributeValue(enhanced) as? Bool ?? false
    app.accessibilitySetValue(true, forAttribute: enhanced)
    defer { app.accessibilitySetValue(previous, forAttribute: enhanced) }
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
    let host = NSHostingView(rootView: toolbar.environment(\.accessibilityEnabled, true))
    host.sizingOptions = []
    let window = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1100, height: 120), styleMask: [.titled, .resizable],
      backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = host
    window.orderFront(nil)
    defer { window.close() }

    let tools = ["Shortcuts", "Clipboard", "Display", "Full screen", "Disconnect"]
    try await checkVisible(tools + ["Take control"], in: host)
    XCTAssertTrue(try button("Take control", in: host).accessibilityPerformPress?() == true)
    try await checkVisible(tools + ["Pan", "Stop control"], in: host)
    XCTAssertTrue(input.controlling)
    // The smallest Computers window leaves 595 points beside the sidebar.
    for width in [595, 780, 1100] {
      window.setContentSize(NSSize(width: width, height: 120))
      XCTAssertEqual(host.bounds.width, CGFloat(width), accuracy: 1)
      try await checkVisible(tools + ["Pan", "Stop control"], in: host)
    }
    XCTAssertTrue(try button("Stop control", in: host).accessibilityPerformPress?() == true)
    try await checkVisible(tools + ["Take control"], in: host)
    XCTAssertFalse(input.controlling)
    XCTAssertTrue(input.hasVideo)
  }

  private func checkVisible(_ titles: [String], in host: NSView) async throws {
    // Finish the AppKit event that scheduled the SwiftUI update before reading frames.
    await withCheckedContinuation { continuation in
      RunLoop.main.perform(inModes: [.common]) { continuation.resume() }
    }
    host.layoutSubtreeIfNeeded()
    host.displayIfNeeded()
    let window = try XCTUnwrap(host.window)
    let bounds = window.convertToScreen(host.convert(host.bounds, to: nil)).insetBy(dx: -1, dy: -1)
    var frames: [CGRect] = []
    for title in titles {
      let frame = try XCTUnwrap(button(title, in: host).accessibilityFrame?(), title)
      XCTAssertFalse(frame.isEmpty, title)
      XCTAssertTrue(bounds.contains(frame), "\(title) \(frame) outside \(bounds)")
      XCTAssertFalse(frames.contains { $0.intersects(frame) }, "Overlapping button: \(title)")
      frames.append(frame)
    }
  }

  private func button(_ title: String, in host: NSView) throws -> AnyObject {
    // SwiftUI can expose child objects implementing AX selectors without declaring
    // conformance to the entire NSAccessibilityProtocol.
    var labels: [String] = []
    func find(_ element: AnyObject) -> AnyObject? {
      let label = element.accessibilityLabel?()
      let name = element.accessibilityTitle?()
      if element.accessibilityRole?() == .button {
        if title == label || title == name { return element }
        labels.append(label ?? name ?? "<unnamed>")
      }
      for child in element.accessibilityChildren?() ?? [] {
        if let button = find(child as AnyObject) { return button }
      }
      return nil
    }
    let result = find(host)
    return try XCTUnwrap(result, "Missing \(title). Found \(labels)")
  }
}
