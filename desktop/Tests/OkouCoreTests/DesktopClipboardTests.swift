import AppKit
import XCTest

@testable import ScreenClipboard

@MainActor
final class DesktopClipboardTests: XCTestCase {
  func testExportsOnlyNewUnmarkedCopiesWhileUnlocked() throws {
    let board = NSPasteboard.withUniqueName()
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
    let board = NSPasteboard.withUniqueName()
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
