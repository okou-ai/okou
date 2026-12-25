import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import ChatData

@MainActor
final class VideoUploadLifetimeTests: XCTestCase {
  func testLargeVideoSurvivesDraftRemovalUntilReplacedOrClosed() async throws {
    let fixture = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let commands = fixture.commands
    defer { commands.closeFileCache() }
    let size = 256 * 1024 * 1024 + 1
    func finishVideo(_ id: String) throws -> ChatArtifact {
      // Exercise the post-upload file lifetime without transferring hundreds of MiB in CI.
      let source = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
      try Data("movie".utf8).write(to: source)
      defer { try? FileManager.default.removeItem(at: source) }
      let handle = try FileHandle(forWritingTo: source)
      defer { try? handle.close() }
      try handle.truncate(atOffset: UInt64(size))
      let upload = ChatAttachment(
        id: id, filename: "Serve.mov", contentType: "video/quicktime", size: size)
      let retained = try ChatAttachmentFile.retaining(
        source, filename: upload.filename, attachmentID: id)
      commands.artifacts.retainUpload(retained, attachment: upload)
      return ChatArtifact(
        source: .file(id), filename: upload.filename, contentType: upload.contentType)
    }

    let first = try finishVideo("first")
    let firstURL = try XCTUnwrap(commands.artifacts.uploadedFile(first)?.url)
    let sizeOnDisk = try firstURL.resourceValues(forKeys: [.fileSizeKey]).fileSize
    XCTAssertEqual(sizeOnDisk, size)
    let next = try finishVideo("next")
    let nextURL = try XCTUnwrap(commands.artifacts.uploadedFile(next)?.url)
    XCTAssertFalse(FileManager.default.fileExists(atPath: firstURL.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: nextURL.path))
    commands.closeFileCache()
    XCTAssertFalse(FileManager.default.fileExists(atPath: nextURL.path))
  }
}
