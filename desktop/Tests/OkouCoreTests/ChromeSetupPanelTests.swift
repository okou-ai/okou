import AppKit
import OkouCore
import XCTest

@testable import ChromeSetupUI

@MainActor
final class ChromeSetupPanelTests: XCTestCase {
  func testGuideCopiesAddressAndWaitsForACompatibleProfile() throws {
    _ = NSApplication.shared
    let board = NSPasteboard(name: NSPasteboard.Name("ai.okou.test.\(UUID().uuidString)"))
    defer { board.releaseGlobally() }
    let panel = ChromeSetupPanel(profiles: [], pasteboard: board) {}
    panel.present()
    defer { panel.close() }
    XCTAssertTrue(panel.isVisible)
    XCTAssertEqual(panel.level, .floating)
    XCTAssertFalse(panel.hidesOnDeactivate)

    try checkPage("Open the Extensions page", in: panel)
    try click("Copy address", in: panel)
    XCTAssertEqual(board.string(forType: .string), "chrome://extensions")
    try click("Next", in: panel)
    try checkPage("Turn on Developer mode", in: panel)
    try click("Next", in: panel)
    try checkPage("Click Load unpacked", in: panel)
    try click("Back", in: panel)
    try checkPage("Turn on Developer mode", in: panel)
    try click("Next", in: panel)
    try click("Show in Finder", in: panel)
    try checkPage("Select the folder", in: panel)
    panel.update(profiles: [try profile("Personal", compatible: false)])
    try click("Having trouble?", in: panel)
    try checkPage("Still waiting for Chrome", in: panel)
    try click("Check again", in: panel)
    try checkPage("Select the folder", in: panel)
    let personal = try profile("Personal")
    panel.update(profiles: [personal])
    try checkPage("Personal connected", in: panel)

    try click("Add another profile", in: panel)
    try click("Next", in: panel)
    try click("Next", in: panel)
    try click("Show in Finder", in: panel)
    panel.update(profiles: [])
    panel.update(profiles: [personal])
    try checkPage("Select the folder", in: panel)
    panel.update(profiles: [personal, try profile("Work")])
    try checkPage("Work connected", in: panel)
    try click("Done", in: panel)
    XCTAssertFalse(panel.isVisible)
  }

  func testRevealFailureCanBeRetriedWithoutCountingAnExistingConnection() throws {
    _ = NSApplication.shared
    var folderAvailable = false
    let panel = ChromeSetupPanel(profiles: []) {
      if !folderAvailable {
        throw DesktopFailure("missing_extension", "Extension folder unavailable")
      }
    }
    panel.present()
    defer { panel.close() }
    try click("Next", in: panel)
    let personal = try profile("Personal")
    panel.update(profiles: [personal])
    try click("Next", in: panel)
    try click("Show in Finder", in: panel)
    try checkPage("Extension folder unavailable", in: panel)
    folderAvailable = true
    try click("Show in Finder", in: panel)
    panel.update(profiles: [personal])
    try click("Having trouble?", in: panel)
    panel.update(profiles: [personal, try profile("Work")])
    try checkPage("Work connected", in: panel)
    panel.update(profiles: [personal])
    try checkPage("Select the folder", in: panel)
    panel.cancelOperation(nil)
    XCTAssertFalse(panel.isVisible)
  }

  private func profile(_ name: String, compatible: Bool = true) throws -> ChromeProfile {
    try JSONDecoder().decode(
      ChromeProfile.self,
      from: JSONSerialization.data(withJSONObject: [
        "profileId": name, "name": name, "version": "0.3.1", "active": 0, "compatible": compatible,
      ]))
  }

  private func checkPage(
    _ text: String, in panel: NSPanel, file: StaticString = #filePath, line: UInt = #line
  ) throws {
    let content = try XCTUnwrap(panel.contentView)
    content.layoutSubtreeIfNeeded()
    let labels = visibleControls(in: content).compactMap { $0 as? NSTextField }.map(\.stringValue)
    XCTAssertTrue(
      labels.contains(text), "Expected \(text), found \(labels)", file: file, line: line)
    let pictures = visibleControls(in: content).compactMap { $0 as? NSImageView }
    XCTAssertTrue(pictures.contains { $0.image?.isValid == true }, file: file, line: line)
  }

  private func click(
    _ title: String, in panel: NSPanel, file: StaticString = #filePath, line: UInt = #line
  ) throws {
    let content = try XCTUnwrap(panel.contentView)
    content.layoutSubtreeIfNeeded()
    let buttons = visibleControls(in: content).compactMap { $0 as? NSButton }
    let button = try XCTUnwrap(
      buttons.first { $0.title == title && $0.isEnabled },
      "Expected \(title), found \(buttons.map(\.title))", file: file, line: line)
    button.performClick(nil)
  }

  private func visibleControls(in view: NSView) -> [NSView] {
    if view.isHidden { return [] }
    return [view] + view.subviews.flatMap { visibleControls(in: $0) }
  }
}
