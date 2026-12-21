import Foundation
import XCTest

@testable import Okou

final class ShareInboxTests: XCTestCase {
  func testOnlyCompleteSharesAreVisibleAndDuplicateNamesStayIndependent() throws {
    let inbox = ShareInbox(
      root: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
    let folder = try inbox.stage()
    defer { try? FileManager.default.removeItem(at: inbox.root) }
    let source = inbox.root.appending(path: "Report #1.pdf")
    for index in 0...1 {
      try Data([UInt8(index)]).write(to: source)
      try ShareInbox.copy(source, to: folder, index: index)
      XCTAssertTrue(try inbox.files().isEmpty)
    }
    try FileManager.default.removeItem(at: source)
    try inbox.publish(folder)
    let files = try inbox.files()
    XCTAssertEqual(files.map(\.lastPathComponent), ["Report #1.pdf", "Report #1.pdf"])
    XCTAssertEqual(try files.map { try Data(contentsOf: $0) }, [Data([0]), Data([1])])
    try inbox.discard(XCTUnwrap(files.first))
    XCTAssertEqual(try inbox.files(), Array(files.dropFirst()))
    XCTAssertTrue(try inbox.files(now: Date().addingTimeInterval(86_401)).isEmpty)
  }

  func testRejectsDirectoriesAndCannotDiscardUnrelatedFiles() throws {
    let inbox = ShareInbox(
      root: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
    let folder = try inbox.stage()
    defer { try? FileManager.default.removeItem(at: inbox.root) }
    XCTAssertThrowsError(try ShareInbox.copy(inbox.root, to: folder, index: 0))
    XCTAssertThrowsError(try inbox.discard(folder))
    XCTAssertTrue(FileManager.default.fileExists(atPath: folder.path))
  }
}
