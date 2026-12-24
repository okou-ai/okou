import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ArtifactZipPreviewTests: XCTestCase {
  func testGenericFilePreviewFindsAndReadsTheLastFileAtTheArchiveLimit() async throws {
    let viewer = try await openArchive(storedArchive(count: 2_000))
    let content = try await artifactPreviewTask(viewer).value
    let archive = try XCTUnwrap(content.zipArchive)
    let matches = archive.files(matching: "release/NOTES")
    XCTAssertEqual(matches.map(\.path), ["Release/Notes.txt"])
    let file = try XCTUnwrap(archive.files(matching: "notes.txt").first)
    let data = try await ArtifactZipReader.shared.extract(file, from: archive)
    XCTAssertEqual(data, Data("ok".utf8))
    XCTAssertTrue(archive.files(matching: "missing").isEmpty)
    XCTAssertEqual(archive.files(matching: "").count, 2_000)
  }

  func testTooManyRecordsRejectsThePreviewButKeepsTheOriginalDownload() async throws {
    let bytes = storedArchive(count: 2_001)
    let viewer = try await openArchive(bytes)
    let content = try await artifactPreviewTask(viewer).value
    XCTAssertEqual(content.zipLimit, .tooManyEntries)
    XCTAssertNil(content.zipArchive)
    XCTAssertTrue(content.downloadAllowed)
    let preview = try XCTUnwrap(viewer.preview)
    viewer.downloadForSharing(previewID: preview.id)
    let download = try await preview.store.get(preview.download).value
    let file = try XCTUnwrap(download)
    XCTAssertEqual(try Data(contentsOf: file.url), bytes)
  }

  func testOversizedArchiveIsRejectedBeforeFetchingFileContents() async throws {
    let viewer = try await openArchive(nil, downloadAllowed: false)
    let content = try await artifactPreviewTask(viewer).value
    XCTAssertEqual(content.zipLimit, .archiveTooLarge)
    XCTAssertNil(content.zipArchive)
    XCTAssertFalse(content.downloadAllowed)
  }

  func testPreviewOnlyArchiveOpensWithoutProvidingAShareableFile() async throws {
    let viewer = try await openArchive(storedArchive(count: 400), downloadAllowed: false)
    let content = try await artifactPreviewTask(viewer).value
    XCTAssertFalse(content.downloadAllowed)
    XCTAssertNil(content.file)
    let archive = try XCTUnwrap(content.zipArchive)
    XCTAssertEqual(archive.entries.count, 400)
    let file = try XCTUnwrap(archive.files(matching: "RELEASE/").first)
    let data = try await ArtifactZipReader.shared.extract(file, from: archive)
    XCTAssertEqual(data, Data("ok".utf8))
    let preview = try XCTUnwrap(viewer.preview)
    viewer.downloadForSharing(previewID: preview.id)
    let result = try await preview.store.get(preview.download).result
    XCTAssertThrowsError(try result.get()) { error in
      guard case .downloadFailed(status: 403) = error as? APIClientError else {
        return XCTFail("Expected the preview grant to deny downloads, got \(error)")
      }
    }
  }

  private func openArchive(_ bytes: Data?, downloadAllowed: Bool = true) async throws
    -> MessageArtifactStore
  {
    let server = try ChatFileHTTPServer(paths: ["/bundle"]) { _ in
      guard let bytes else {
        XCTFail("An oversized archive should not be fetched for preview")
        return .init(status: 400)
      }
      return .init(headers: ["Content-Type": "application/zip"], body: bytes)
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let downloadPath = downloadAllowed ? "bundle" : "restricted"
    let size = bytes?.count ?? (32 * 1024 * 1024 + 1)
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(
        request, method: "GET", path: "/api/artifacts/by-url",
        query: ["url": "/artifacts/zipfiles01.zip"])
      {
        return ChatHTTPResponse(
          body: """
            {"filename":"bundle.zip","contentType":"application/zip","size":\(size),
             "preview":{"kind":"file","fileUrl":"\(origin)/bundle"}}
            """)
      }
      guard
        matchesChatRequest(request, method: "GET", path: "/api/artifact-references/zipfiles01.zip")
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/bundle","downloadUrl":"\(origin)/\(downloadPath)","downloadAllowed":\(downloadAllowed),
           "filename":"bundle.zip",
           "contentType":"application/zip","target":{"kind":"file","id":"87000000-0000-4000-8000-000000000001"}}
          """)
    }
    let client = http.client
    let commands = ChatCommands(client: client, sync: ChatSync(client: client))
    let viewer = MessageArtifactStore(
      service: commands.artifacts, webURL: http.baseURL,
      markdown: MessageMarkdownCache(baseURL: http.baseURL), graph: makeTestWorkspaceGraph(),
      didFail: { error in XCTFail("Unexpected access failure: \(error)") })
    addTeardownBlock { @MainActor in
      viewer.close()
      commands.artifacts.closeFileCache()
      http.session.invalidateAndCancel()
    }
    viewer.open(try XCTUnwrap(viewer.resource("/artifacts/zipfiles01.zip")))
    return viewer
  }

  // A stored ZIP with empty files followed by one distinct, readable document.
  private func storedArchive(count: Int) -> Data {
    func words(_ values: UInt16...) -> Data {
      values.withUnsafeBytes { Data($0) }
    }
    func number(_ value: Int) -> Data {
      withUnsafeBytes(of: UInt32(value).littleEndian) { Data($0) }
    }
    var body = Data()
    var directory = Data()
    for index in 1...count {
      let last = index == count
      let name = Data((last ? "Release/Notes.txt" : "Docs/\(index).txt").utf8)
      let payload = last ? Data("ok".utf8) : Data()
      let crc = number(last ? 0x79dc_dd47 : 0)
      let size = number(payload.count)
      let header = words(20, 0, 0, 0, 33) + crc + size + size + words(UInt16(name.count), 0)
      let offset = number(body.count)
      body += number(0x0403_4b50) + header + name + payload
      directory += number(0x0201_4b50) + words(20) + header + Data(count: 10) + offset + name
    }
    let counts = words(0, 0, UInt16(count), UInt16(count))
    let end = number(0x0605_4b50) + counts + number(directory.count) + number(body.count) + words(0)
    return body + directory + end
  }
}
