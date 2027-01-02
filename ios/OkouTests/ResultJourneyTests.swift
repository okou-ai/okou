import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class ResultJourneyTests: XCTestCase {
  private typealias Item = MessageArtifactBody.Media
  private func image(_ serial: Int, ratio: CGFloat = 1) -> Item {
    let file = ChatArtifact(
      source: .reference("image0000\(serial).png", fragment: ""), filename: "Photo.png",
      contentType: "image/png")
    return Item(resource: file, label: "Item \(serial)", ratio: ratio)
  }

  func testGalleryLoadsNeighborsAndTheDistantTargetAndReusesPhotosOnReturn() async throws {
    let session = try await ArtifactReadFixture.make(owner: self)
    let reads = session.viewer.reads
    let album = (1...6).map { image($0, ratio: 2) }
    let selected = album[1]
    let target = album[5]
    let frames = reads.galleryFrames(in: album, selected: selected, target: target.id)
    reads.prefetch(frames.values)
    for frame in frames.values {
      let card = try await reads.store.get(frame.value).value
      XCTAssertNotNil(UIImage(data: try XCTUnwrap(card.thumbnail)))
    }
    XCTAssertEqual(
      session.state.value.withLock { $0.references.sorted() },
      ["image00001.png", "image00002.png", "image00003.png", "image00006.png"])
    XCTAssertEqual(session.state.value.withLock { $0.transfers }, 4)

    for photo in [target, selected] {
      let pages = reads.galleryFrames(in: album, selected: photo, target: nil)
      let page = try XCTUnwrap(pages[photo.id])
      let displayed = try await reads.store.get(page.value).value
      XCTAssertEqual(displayed.artifact.id, photo.id)
      XCTAssertNotNil(UIImage(data: try XCTUnwrap(displayed.thumbnail)))
    }
    XCTAssertEqual(session.state.value.withLock { $0.transfers }, 4)
  }

  func testIllustratedReplySeparatesItsInlineReferenceGridAndCaptionInReadingOrder() async throws {
    let link = try XCTUnwrap(URL(string: "https://app.example.org"))
    let source = """
      See ![original](/artifacts/image00001.png) for context.

      ![Day](/artifacts/image00002.png "image_grid 300x600")
      ![Night](/artifacts/image00003.png "image_grid 1200x600")

      ![Route](/artifacts/image00004.png "image_list") North to south
      """
    let parsed = await MessageMarkdownCache(baseURL: link).content(for: source)
    var paragraphs = [String]()
    var groups = [[Item]]()
    let files = (1...4).map { image($0).resource }
    MessageArtifactBody.forEachReplyPart(
      in: parsed,
      resolve: { value in
        guard let n = (1...4).first(where: { value.hasSuffix("image0000\($0).png") }) else {
          return nil
        }
        return files[n - 1]
      }, markdown: { paragraphs.append(String($0.characters)) },
      card: { card in
        guard let group = card.gallery else { return XCTFail("Unexpected duplicate attachment") }
        groups.append(group)
      })
    XCTAssertEqual(
      paragraphs.joined().trimmingCharacters(in: .whitespacesAndNewlines),
      "See original for context.")
    XCTAssertEqual(groups.map { $0.map(\.label) }, [["Day", "Night"], ["Route"]])
    let grid = try XCTUnwrap(groups.first)
    XCTAssertTrue(grid.allSatisfy(\.grid))
    XCTAssertEqual(MessageArtifactBody.mediaRows(grid).map(\.ratio), [0.5, 2])
    XCTAssertEqual(groups.last?.first?.caption.map { String($0.characters) }, "North to south")
  }

  func testImageListKeepsRichInlineCaptionAndLeavesTrailingImagesInline() async throws {
    let link = try XCTUnwrap(URL(string: "https://app.example.org"))
    let source = """
      ![Collapsed](/artifacts/image00001.png "image_list 1280x900") Shows `1 ...` and [PR #62138](https://example.org/pr/62138).

      ![Mixed](/artifacts/image00002.png "image_list") Compare ![Other](/artifacts/image00003.png).
      """
    let parsed = await MessageMarkdownCache(baseURL: link).content(for: source)
    var paragraphs = [String]()
    var groups = [[Item]]()
    let files = (1...3).map { image($0).resource }
    MessageArtifactBody.forEachReplyPart(
      in: parsed,
      resolve: { value in
        guard let n = (1...3).first(where: { value.hasSuffix("image0000\($0).png") }) else {
          return nil
        }
        return files[n - 1]
      }, markdown: { paragraphs.append(String($0.characters)) },
      card: { card in
        guard let group = card.gallery else { return XCTFail("Unexpected duplicate attachment") }
        groups.append(group)
      })
    XCTAssertEqual(groups.map { $0.map(\.label) }, [["Collapsed"]])
    let caption = try XCTUnwrap(groups.first?.first?.caption)
    XCTAssertEqual(String(caption.characters), "Shows 1 ... and PR #62138.")
    XCTAssertTrue(
      caption.runs.contains {
        String(caption[$0.range].characters) == "1 ..."
          && $0.inlinePresentationIntent?.contains(.code) == true
      })
    XCTAssertTrue(
      caption.runs.contains {
        String(caption[$0.range].characters) == "PR #62138"
          && $0.link?.absoluteString == "https://example.org/pr/62138"
      })
    XCTAssertEqual(
      paragraphs.joined().trimmingCharacters(in: .whitespacesAndNewlines),
      "Mixed Compare Other.")
  }

  func testExpiredSignInPreventsFetchingTheOriginalFile() async throws {
    var alerts = [Int]()
    let session = try await ArtifactReadFixture.make(
      owner: self,
      didFail: { error in
        if let status = (error as? APIClientError)?.statusCode { alerts.append(status) }
      })
    session.state.value.withLock { $0.detailStatus = 401 }
    do {
      _ = try await session.viewer.card(image(1).resource, thumbnail: true)
      XCTFail("Protected photo was shown")
    } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, 401) }
    XCTAssertEqual(alerts, [401])
    XCTAssertTrue(session.state.value.withLock { $0.transfers == 0 && $0.references.isEmpty })
  }

  func testRetryingAFailedImageSharesTheOriginalInsteadOfTheThumbnail() async throws {
    let session = try await ArtifactReadFixture.make(owner: self)
    let viewer = session.viewer
    let first = image(1).resource
    let selected = image(2).resource
    let thumbnail = UIGraphicsImageRenderer(size: CGSize(width: 16, height: 8)).pngData { _ in }
    session.state.value.withLock { $0.transferStatus = 503 }
    viewer.open(selected, images: [first, selected], thumbnail: thumbnail)
    let page = try XCTUnwrap(viewer.preview)
    do {
      _ = try await page.store.get(page.value).value
      XCTFail("A thumbnail cannot satisfy a failed original download")
    } catch APIClientError.downloadFailed(let status) {
      XCTAssertEqual(status, 503)
    }
    XCTAssertNil(viewer.sharing)

    session.state.value.withLock { $0.transferStatus = 200 }
    viewer.retry()
    let recovered = try XCTUnwrap(viewer.preview)
    let content = try await recovered.store.get(recovered.value).value
    XCTAssertEqual(content.artifact.id, selected.id)
    XCTAssertEqual(content.image(-1)?.id, first.id)
    viewer.share(try XCTUnwrap(content.shareableFile), previewID: recovered.id)
    let shared = try XCTUnwrap(viewer.sharing?.file)
    XCTAssertEqual(try Data(contentsOf: shared.url), session.original)
  }

  func testPreviewOnlyImageOpensAtFullSizeWithoutOfferingTheOriginal() async throws {
    let session = try await ArtifactReadFixture.make(owner: self, downloadAllowed: false)
    let viewer = session.viewer
    viewer.open(image(1).resource)
    let page = try XCTUnwrap(viewer.preview)
    let content = try await page.store.get(page.value).value
    let file = try XCTUnwrap(content.previewFile)
    XCTAssertNotNil(UIImage(contentsOfFile: file.url.path))
    XCTAssertFalse(content.downloadAllowed)
    XCTAssertNil(content.shareableFile)
    viewer.downloadForSharing(previewID: page.id)
    do {
      _ = try await page.store.get(page.download).value
      XCTFail("The viewer exported a preview-only image")
    } catch APIClientError.downloadFailed(let status) { XCTAssertEqual(status, 403) }
    XCTAssertNil(viewer.sharing)
  }

  func testAFileFromADismissedViewerCannotOpenTheShareSheet() async throws {
    let session = try await ArtifactReadFixture.make(owner: self)
    let viewer = session.viewer
    viewer.open(image(1).resource)
    let page = try XCTUnwrap(viewer.preview)
    let content = try await page.store.get(page.value).value
    let file = try XCTUnwrap(content.shareableFile)
    viewer.dismiss()
    viewer.share(file, previewID: page.id)
    XCTAssertNil(viewer.sharing)
    XCTAssertNil(viewer.preview)
  }

  func testStaleNavigationCannotReturnANewPreviewToThePreviousGallery() async throws {
    let session = try await ArtifactReadFixture.make(owner: self)
    let viewer = session.viewer
    let a = image(1).resource
    let b = image(2).resource
    viewer.open(a, images: [a, b])
    let original = try XCTUnwrap(viewer.preview)
    let content = try await original.store.get(original.value).value
    viewer.navigateImage(1, content: content, previewID: original.id)
    let next = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(next.artifact.id, b.id)
    XCTAssertEqual(original.galleryID, next.galleryID)
    viewer.open(a)
    let replacement = try XCTUnwrap(viewer.preview)
    viewer.navigateImage(1, content: content, previewID: original.id)
    XCTAssertTrue(viewer.preview === replacement)
    XCTAssertNotEqual(replacement.galleryID, next.galleryID)
  }

  func testQuotedSpreadsheetCellsKeepCommasAndLineBreaksInTheSameColumn() async throws {
    let raw = "City,Comment\r\nShanghai,\"Line one,\r\n\"\"Tuesday\"\"\"\r\n"
    let report = try await ArtifactTextReader.shared.read(data: Data(raw.utf8), kind: .csv)
    XCTAssertEqual(report.rows, [["City", "Comment"], ["Shanghai", "Line one,\n\"Tuesday\""]])
    XCTAssertEqual(report.text, raw)
  }

  func testAnOversizedTableStopsBeforeBuildingAnUnboundedPreview() async throws {
    let rows = String(repeating: "row\n", count: 10001)
    do {
      _ = try await ArtifactTextReader.shared.read(data: Data(rows.utf8), kind: .csv)
      XCTFail("Unbounded grid")
    } catch let error as URLError { XCTAssertEqual(error.code, .dataLengthExceedsMaximum) }
  }

  func testArchiveSearchAndExtractionStayInsideTheSharedFolder() async throws {
    // A stored ZIP containing Reports/May.txt and an out-of-folder entry.
    let encoded =
      "UEsDBBQAAAAAAAAAIQAusImCCAAAAAgAAAAPAAAAUmVwb3J0cy9NYXkudHh0U2FsZXMgMTdQSwMEFAAA"
      + "AAAAAAAhAE34ux0HAAAABwAAAA4AAAAuLi9PdXRzaWRlLnR4dFByaXZhdGVQSwECFAMUAAAAAAAAACEA"
      + "LrCJgggAAAAIAAAADwAAAAAAAAAAAAAAgAEAAAAAUmVwb3J0cy9NYXkudHh0UEsBAhQDFAAAAAAAAAAh"
      + "AE34ux0HAAAABwAAAA4AAAAAAAAAAAAAAIABNQAAAC4uL091dHNpZGUudHh0UEsFBgAAAAACAAIAeQAA"
      + "AGgAAAAAAA=="
    let root = CacheTestDirectory(owner: self)
    let archive = try root.file(
      "reports.zip", contents: try XCTUnwrap(Data(base64Encoded: encoded)))
    let reader = ArtifactZipReader.shared
    let list = try await reader.readArchive(at: archive)
    XCTAssertEqual(list.entries.map(\.path), ["Reports/May.txt"])
    let found = try XCTUnwrap(list.files(matching: "  MAY  ").first)
    let bytes = try await reader.extract(found, from: list)
    XCTAssertEqual(try XCTUnwrap(String(bytes: bytes, encoding: .utf8)), "Sales 17")
  }

  private func render(_ source: String, streaming: Bool) async throws -> [MessageRenderPlan.Unit] {
    let url = try XCTUnwrap(URL(string: "https://app.example.org"))
    let cache = MessageMarkdownCache(baseURL: url)
    let plan = await cache.renderPlan(
      for: source,
      context: .init(
        webURL: url,
        action: .init(threadID: storeThreadID, isStreaming: streaming),
        artifacts: nil))
    func leaves(_ unit: MessageRenderPlan.Unit) -> [MessageRenderPlan.Unit] {
      if case .group(let parts, _) = unit { return parts.flatMap { leaves($0) } }
      return [unit]
    }
    return leaves(try XCTUnwrap(plan).root)
  }

  private var unfinished: String { "~~~html-preview\n<h1>Report</h1>\n" }

  func testPartialHTMLWaitsForTheClosingFenceBeforeItCanRun() async throws {
    let parts = try await render(unfinished, streaming: true)
    guard case .htmlPreview(let html, _, _) = parts.first else {
      return XCTFail("Missing placeholder")
    }
    XCTAssertNil(html)
    let ready = try await render(unfinished + "~~~", streaming: true)
    guard case .htmlPreview(let content, _, _) = ready.first else {
      return XCTFail("Missing preview")
    }
    XCTAssertEqual(content, "<h1>Report</h1>")
  }

  func testInterruptedHTMLIsReadableAsSource() async throws {
    let parts = try await render(unfinished, streaming: false)
    guard case .markdown(let text, _) = parts.first else { return XCTFail("Missing source") }
    XCTAssertTrue(String(text.characters).contains("<h1>Report</h1>"))
  }
}
@MainActor
private struct ArtifactReadFixture {

  let viewer: MessageArtifactStore
  let state: ArtifactReadState
  let original: Data

  func artifact(_ id: String = "image00001.png") -> ChatArtifact {
    ChatArtifact(
      source: .reference(id, fragment: ""), filename: "Message.png", contentType: "image/png")
  }

  static func make(
    owner: XCTestCase,
    downloadAllowed: Bool = true,
    beforeDetail: @escaping @Sendable (String) async -> Void = { _ in },
    beforeResolve: @escaping @Sendable (URLRequest) async -> Void = { _ in },
    didFail: @escaping @MainActor (Error) -> Void = {
      XCTFail("Unexpected workspace failure: \($0)")
    }
  ) async throws -> ArtifactReadFixture {
    let state = ArtifactReadState()
    let contentType = "image/png"
    let name = "From detail.png"
    let size = CGSize(width: 256, height: 128)
    let bytes = UIGraphicsImageRenderer(size: size).pngData { context in
      UIColor.systemIndigo.setFill()
      context.fill(CGRect(origin: .zero, size: size))
    }
    let server = try ChatFileHTTPServer(paths: ["/image"]) { _ in
      let status = state.value.withLock {
        $0.transfers += 1
        return $0.transferStatus
      }
      guard status == 200 else { return .init(status: status) }
      return .init(headers: ["Content-Type": "image/png"], body: bytes)
    }
    owner.addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let targets = [
      "image00001.png": "87000000-0000-4000-8000-000000000001",
      "image00002.png": "87000000-0000-4000-8000-000000000002",
      "image00002": "87000000-0000-4000-8000-000000000002",
      "image00003.png": "87000000-0000-4000-8000-000000000003",
      "image00006.png": "87000000-0000-4000-8000-000000000006"
    ]
    let http = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      if request.url?.path == "/api/artifacts/by-url",
        let link = request.url.flatMap({ URLComponents(url: $0, resolvingAgainstBaseURL: false) })?
          .queryItems?.first(where: { $0.name == "url" })?.value,
        targets.keys.contains(where: { link == "/artifacts/" + $0 })
      {
        let status = state.value.withLock { $0.detailStatus }
        await beforeDetail(link)
        if status != 200 {
          return try ChatHTTPResponse.accessFailure(status, message: "Fixture rejection")
        }
        return ChatHTTPResponse(
          body: """
            {"url":"\(link)","filename":"\(name)","contentType":"\(contentType)","size":\(bytes.count),
             "preview":{"kind":"image","imageUrl":"\(origin)/image"}}
            """)
      }
      guard let host = request.url?.host, let id = request.url?.lastPathComponent,
        let target = targets[id],
        request.url?.path == "/api/artifact-references/\(id)"
      else { throw URLError(.unsupportedURL) }
      state.value.withLock { $0.references.append(id) }
      await beforeResolve(request)
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/image","downloadUrl":"\(origin)/image","filename":"\(name)",
           "downloadAllowed":\(downloadAllowed),
           "contentType":"\(contentType)","expiresAt":"2030-10-21T00:00:00Z",
           "previewImageUrl":"https://\(host)/artifacts/\(id)",
           "target":{"kind":"file","id":"\(target)"}}
          """)
    }
    let commands = ChatCommands(client: http.client, sync: ChatSync(client: http.client))
    let viewer = MessageArtifactStore(
      service: commands.artifacts, webURL: http.baseURL,
      markdown: MessageMarkdownCache(baseURL: http.baseURL), graph: makeTestWorkspaceGraph(),
      didFail: didFail)
    owner.addTeardownBlock { @MainActor in
      viewer.close()
      commands.artifacts.closeFileCache()
      http.session.invalidateAndCancel()
    }
    return ArtifactReadFixture(viewer: viewer, state: state, original: bytes)
  }
}

private final class ArtifactReadState: Sendable {
  struct Value: Sendable {
    var detailStatus = 200
    var transferStatus = 200
    var references: [String] = []
    var transfers = 0
  }
  let value = Mutex(Value())
}
