import AppKit
import SwiftUI
import XCTest

@testable import ComputerSessionUI
@testable import OkouCore

@MainActor
final class ViewerToolbarTests: XCTestCase {
  func testDisconnectedDesktopMatchesTerminalAndKeepsNavigationAtTheTop() async throws {
    _ = NSApplication.shared
    let window = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1024, height: 700), styleMask: [.titled, .resizable],
      backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    defer { window.close() }

    func show(desktop: Bool, standalone: Bool, fullScreen: Bool = false) async throws -> NSView {
      let view = DisconnectedViewer(
        name: "Studio Mac", error: ComputerFailure.unavailable.localizedDescription,
        isStandalone: standalone,
        navigation: desktop ? Button("Computer information") {} : nil,
        exitFullScreen: fullScreen ? Button("Exit full screen") {} : nil,
        disconnect: {}, reconnect: {})
      let host = NSHostingView(rootView: view.environment(\.accessibilityEnabled, true))
      host.sizingOptions = []
      window.contentView = host
      window.orderFront(nil)
      try await checkVisible(["Dashboard", "Reconnect"], in: host)
      return host
    }

    func distanceFromTop(_ title: String, in host: NSView) throws -> CGFloat {
      let frame = try XCTUnwrap(button(title, in: host).accessibilityFrame?(), title)
      let bounds = window.convertToScreen(host.convert(host.bounds, to: nil))
      XCTAssertTrue(bounds.contains(frame), title)
      return bounds.maxY - frame.midY
    }

    for size in [NSSize(width: 1024, height: 700), NSSize(width: 720, height: 460)] {
      window.setContentSize(size)
      let terminal = try await show(desktop: false, standalone: true)
      let baseline = try distanceFromTop("Reconnect", in: terminal)
      let desktop = try await show(desktop: true, standalone: true)
      XCTAssertEqual(try distanceFromTop("Reconnect", in: desktop), baseline, accuracy: 1)
    }

    let embedded = try await show(desktop: true, standalone: false)
    XCTAssertLessThan(try distanceFromTop("Computer information", in: embedded), 56)
    let fullScreen = try await show(desktop: true, standalone: true, fullScreen: true)
    XCTAssertLessThan(try distanceFromTop("Exit full screen", in: fullScreen), 56)
  }

  func testToolsStayVisibleAcrossControlAndWindowChanges() async throws {
    _ = NSApplication.shared
    let input = ComputerInput(
      format: DesktopFormat(
        width: 1920, height: 1080, codec: 1, pixelScroll: true, localCursor: false),
      control: false, write: { _ in }, disconnected: { XCTFail("Unexpected disconnect") })
    input.present()
    defer { input.close() }
    let host = NSHostingView(
      rootView: ToolbarHost(input: input).environment(\.accessibilityEnabled, true))
    host.sizingOptions = []
    let window = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1100, height: 120), styleMask: [.titled, .resizable],
      backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.contentView = host
    window.orderFront(nil)
    defer { window.close() }

    let common = ["Shortcuts", "Clipboard", "Display", "Disconnect"]
    let tools = common + ["Full screen"]
    try await checkVisible(tools + ["Take control"], in: host)
    try press("Take control", in: host)
    try await checkVisible(tools + ["Pan", "Stop control"], in: host)
    XCTAssertTrue(input.controlling)
    // The smallest Computers window leaves 595 points beside the sidebar.
    for width in [595, 780, 1100] {
      window.setContentSize(NSSize(width: width, height: 120))
      XCTAssertEqual(host.bounds.width, CGFloat(width), accuracy: 1)
      try await checkVisible(tools + ["Pan", "Stop control"], in: host)
    }
    try press("Pan", in: host)
    try await checkVisible(tools + ["Resume", "Stop control"], in: host)
    try press("Full screen", in: host)
    try await checkVisible(common + ["Exit full screen", "Resume", "Stop control"], in: host)
    try press("Exit full screen", in: host)
    try await checkVisible(tools + ["Resume", "Stop control"], in: host)
    try press("Resume", in: host)
    try await checkVisible(tools + ["Pan", "Stop control"], in: host)
    try press("Stop control", in: host)
    try await checkVisible(tools + ["Take control"], in: host)
    XCTAssertFalse(input.controlling)
    XCTAssertTrue(input.hasVideo)
  }

  private func press(_ title: String, in host: NSView) throws {
    XCTAssertTrue(try button(title, in: host).accessibilityPerformPress?() == true, title)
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

private struct ToolbarHost: View {
  let input: ComputerInput
  @State private var fullScreen = false
  @State private var hand = false

  var body: some View {
    ViewerToolbar(
      input: input, paused: hand, fullScreen: fullScreen, canPan: true, hand: $hand,
      focus: {}, toggleFullScreen: { fullScreen.toggle() }, disconnect: {},
      navigation: { Text("Studio Mac / Desktop").fixedSize() }, panel: { _ in EmptyView() })
  }
}
