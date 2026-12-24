import AppKit
import XCTest

@testable import OkouCore
@testable import ScreenClipboard

@MainActor
final class DesktopClipboardTests: XCTestCase {
  private func isolatedPasteboard() -> NSPasteboard {
    NSPasteboard(name: NSPasteboard.Name("ai.okou.test.\(UUID().uuidString)"))
  }

  func testViewerPreviewsOnlyNewCopiesAndDetectsChangesBeforeSend() throws {
    let board = isolatedPasteboard()
    defer { board.releaseGlobally() }
    board.setString("before control", forType: .string)
    var unlocked = true
    let viewer = ViewerPasteboard(board: board, canAccess: { unlocked })
    XCTAssertNil(viewer.preview())
    board.clearContents()
    board.setString("private", forType: .string)
    board.setData(Data([1]), forType: NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType"))
    XCTAssertNil(viewer.preview())
    board.clearContents()
    board.setString("猫", forType: .string)
    let preview = try XCTUnwrap(viewer.preview())
    XCTAssertEqual(preview.item, .text("猫"))
    XCTAssertTrue(viewer.isCurrent(preview))
    XCTAssertTrue(viewer.copy(.text("remote")))
    XCTAssertFalse(viewer.isCurrent(preview))
    XCTAssertEqual(board.string(forType: .string), "remote")
    unlocked = false
    XCTAssertNil(viewer.preview())
    XCTAssertFalse(viewer.copy(.text("blocked")))
    XCTAssertEqual(board.string(forType: .string), "remote")
  }

  func testViewerCopiesPNGAndRejectsMalformedImagesWithoutClearingBoard() throws {
    let board = isolatedPasteboard()
    defer { board.releaseGlobally() }
    let viewer = ViewerPasteboard(board: board, canAccess: { true })
    let bitmap = try XCTUnwrap(
      NSBitmapImageRep(
        bitmapDataPlanes: nil, pixelsWide: 2, pixelsHigh: 2, bitsPerSample: 8, samplesPerPixel: 4,
        hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 8,
        bitsPerPixel: 32))
    let png = try XCTUnwrap(bitmap.representation(using: .png, properties: [:]))
    XCTAssertTrue(viewer.copy(.image(png)))
    XCTAssertEqual(viewer.preview()?.item, .image(png))
    XCTAssertFalse(viewer.copy(.image(Data([1, 2, 3]))))
    XCTAssertEqual(board.data(forType: .png), png)
  }

  func testExportsOnlyNewUnmarkedCopiesWhileUnlocked() throws {
    let board = isolatedPasteboard()
    defer { board.releaseGlobally() }
    let pipe = Pipe()
    var unlocked = true
    let helper = DesktopClipboard(
      staging: FileManager.default.temporaryDirectory, board: board,
      output: pipe.fileHandleForWriting, canAccess: { unlocked })
    board.clearContents()
    board.setString("before control", forType: .string)
    try helper.observe()
    for mark in ["org.nspasteboard.ConcealedType", "com.apple.is-remote-clipboard"] {
      board.clearContents()
      board.setString("private", forType: .string)
      board.setData(Data([1]), forType: NSPasteboard.PasteboardType(mark))
      try helper.observe()
    }
    board.clearContents()
    board.setString("abc", forType: .string)
    try helper.observe()
    unlocked = false
    try helper.observe()
    try helper.receive(1, Data("must not replace".utf8))
    XCTAssertEqual(board.string(forType: .string), "abc")
    try pipe.fileHandleForWriting.close()
    let frames: [UInt8] = [
      9, 0, 0, 0, 0,
      8, 0, 0, 0, 0, 8, 0, 0, 0, 0, 8, 0, 0, 0, 0,
      1, 0, 0, 0, 3, 97, 98, 99,
      10, 0, 0, 0, 0, 7, 0, 0, 0, 0,
    ]
    XCTAssertEqual(pipe.fileHandleForReading.readDataToEndOfFile(), Data(frames))
  }

  func testPasteCommitIsNotEchoedAndCannotBeReusedAfterAnotherCopy() throws {
    let board = isolatedPasteboard()
    defer { board.releaseGlobally() }
    let pipe = Pipe()
    let helper = DesktopClipboard(
      staging: FileManager.default.temporaryDirectory, board: board,
      output: pipe.fileHandleForWriting, canAccess: { true })
    try helper.observe()
    try helper.receive(1, Data("你好".utf8))
    XCTAssertEqual(board.string(forType: .string), "你好")
    try helper.observe()
    var generation = UInt32(truncatingIfNeeded: board.changeCount).bigEndian
    let stamp = withUnsafeBytes(of: &generation) { Data($0) }
    board.clearContents()
    board.setString("changed", forType: .string)
    try helper.receive(13, stamp)
    try pipe.fileHandleForWriting.close()
    let records = Data([9, 0, 0, 0, 0, 6, 0, 0, 0, 4]) + stamp + Data([7, 0, 0, 0, 0])
    XCTAssertEqual(pipe.fileHandleForReading.readDataToEndOfFile(), records)
  }
}
