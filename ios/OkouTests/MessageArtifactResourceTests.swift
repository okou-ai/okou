import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import SwiftUI
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class MessageArtifactResourceTests: XCTestCase {
  func testGallerySplitsConsecutiveRatiosWithoutChangingImageOrder() {
    var items = (1...9).map { index in
      MessageArtifactBody.Media(
        resource: ChatArtifact(source: .file(String(index)), filename: "\(index).png"),
        label: String(index), ratio: 1)
    }
    XCTAssertEqual(MessageArtifactBody.mediaRows(items).count, 1)
    items[0].ratio = 2.5
    let rows = MessageArtifactBody.mediaRows(items)
    XCTAssertEqual(rows.map { $0.items.count }, [1, 8])
    XCTAssertEqual(rows.flatMap { $0.items.map(\.id) }, items.map(\.id))
    items[2].ratio = 1.1
    items[3].ratio = 1.16
    let mixed = MessageArtifactBody.mediaRows(items)
    XCTAssertEqual(mixed.map { $0.items.count }, [1, 2, 1, 5])
    XCTAssertEqual(mixed[1].ratio, 1.1)
  }

  func testLongPagePreviewRetainsWidthForTheTopCrop() {
    let page = ChatArtifacts.ThumbnailSize.frame(for: 1080.0 / 15040)
    XCTAssertEqual(page.maximumWidth, 588)
    XCTAssertEqual(page.maximumPixelSize, 8192)
    XCTAssertEqual(ChatArtifacts.ThumbnailSize.frame(for: 9.0 / 16), .galleryFrame)
  }

  private func galleryRows(_ text: String) async throws -> [MessageArtifactBody.MediaRow] {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let viewer = fixture.viewer
    let cache = MessageMarkdownCache(baseURL: viewer.webURL)
    let content = await cache.content(for: text)
    var rows: [MessageArtifactBody.MediaRow] = []
    MessageArtifactBody.forEachReplyPart(
      in: content,
      resolve: { ChatArtifactReference.parse($0, webURL: viewer.webURL, apiURL: viewer.apiURL) },
      galleryEnabled: true, markdown: { _ in },
      card: { card in
        if let gallery = card.gallery {
          rows.append(contentsOf: MessageArtifactBody.mediaRows(gallery))
        }
      })
    return rows
  }

  func testExplicitImageLayoutsKeepTitlesAndOnlyConsumePlainDescriptions() async throws {
    let rows = try await galleryRows(
      """
      ![Train](</artifacts/image00001.png> "image_list 640x640") An express service.

      ![Lake](</artifacts/image00002.png> "image_grid")

      ![Letter](</artifacts/image00003.png> "image_grid")

      ![Report](/artifacts/image00004.png "image_list") See [details](https://example.org).

      ![Last](/artifacts/image00005.png "image_grid_bad")
      """)
    XCTAssertEqual(rows.map { $0.items.map(\.label) }, [["Train"], ["Lake", "Letter"], ["Last"]])
    XCTAssertEqual(rows.first?.items.first?.caption, "An express service.")
    XCTAssertEqual(rows.first?.items.first?.ratio, 1)
    XCTAssertEqual(rows.flatMap { $0.items.map(\.grid) }, [false, true, true, false])
  }

  func testGalleryUsesPreviewDimensionsBeforeLoadingAnyImage() async throws {
    let rows = try await galleryRows(
      """
      ![Train](</artifacts/image00001.png> "1600x900")

      ![Lake](</artifacts/image00002.png> "800x450")

      ![Letter](</artifacts/image00003.png> "900x1200")

      ![Phone](</artifacts/image00004.png> "1179x2556")
      ![Story](</artifacts/image00005.png> "1080x1920")

      ![Long](</artifacts/image00006.png> "1080x15040")
      """)
    XCTAssertEqual(rows.map { $0.items.count }, [2, 1, 1, 1, 1])
    let expectedRatios: [CGFloat] = [16.0 / 9, 0.75, 1179.0 / 2556, 9.0 / 16, 9.0 / 20]
    XCTAssertEqual(rows.map(\.ratio), expectedRatios)
  }

  func testUnsizedPreviewsKeepTheirOwnFrameEvenBesideAMatchingWideImage() async throws {
    let rows = try await galleryRows(
      """
      ![Single](/artifacts/image00001.png)

      Compare these options.

      ![Wide](/artifacts/image00002.png)

      ![Square](/artifacts/image00003.png)

      ![Sized](</artifacts/image00004.png> "1600x900")
      ![Last](/artifacts/image00005.png)
      """)
    XCTAssertEqual(
      rows.map { $0.items.map(\.label) }, [["Single"], ["Wide", "Square"], ["Sized"], ["Last"]])
    XCTAssertEqual(rows.map(\.ratio), Array(repeating: 16.0 / 9, count: 4))
  }

  func testOnlySizedImagesDetermineTheTenPercentGalleryBoundary() async throws {
    let rows = try await galleryRows(
      """
      `![Code](</artifacts/image00001.png> "100x100")`

      ![First](</artifacts/image00001.png> "480x700")
      ![Second](</artifacts/image00004.png> "480x770")
      ![Third](</artifacts/image00005.png> "480x771")
      ![Plain](/artifacts/image00002.png "300x0")

      [Link](/artifacts/image00003.png "100x100")
      """)
    XCTAssertEqual(
      rows.map { $0.items.map(\.label) }, [["First", "Second"], ["Third"], ["Plain"]])
    XCTAssertEqual(rows.map(\.ratio), [480.0 / 700, 480.0 / 771, 16.0 / 9])
  }

  func testMediaLinksKeepTheirPositionAndNeverAppendAnExtraGallery() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let viewer = fixture.viewer
    let cache = MessageMarkdownCache(baseURL: viewer.webURL)
    let text = """
      Before [01](/artifacts/image00001.png) · **[02](/artifacts/image00002.png)**

      [Film](/artifacts/video00003.mp4) after

      ![Poster](/artifacts/image00004.jpg)
      """
    let content = await cache.content(for: text)
    func parts(enabled: Bool) -> [String] {
      var result: [String] = []
      MessageArtifactBody.forEachReplyPart(
        in: content,
        resolve: { ChatArtifactReference.parse($0, webURL: viewer.webURL, apiURL: viewer.apiURL) },
        galleryEnabled: enabled,
        markdown: {
          result.append(String($0.characters).trimmingCharacters(in: .whitespacesAndNewlines))
        },
        card: { card in
          let labels = card.gallery?.map(\.label).joined(separator: ",")
          result.append(labels ?? "card")
        })
      return result
    }
    let enabled = parts(enabled: true)
    XCTAssertEqual(enabled.count, 2)
    XCTAssertTrue(enabled.first?.contains("Before 01 · 02") == true)
    XCTAssertTrue(enabled.first?.contains("Film after") == true)
    XCTAssertEqual(enabled.last, "Poster")
    let legacy = parts(enabled: false)
    XCTAssertTrue(legacy.first?.contains("01") == true)
    XCTAssertTrue(legacy.contains("card"))
  }

  func testOnlyIndependentPreviewsJoinTheGallery() async throws {
    let links = (1...9).map { "[\($0)](/artifacts/image0000\($0).png)" }.joined(separator: " · ")
    let rows = try await galleryRows(
      """
      - \(links)
      - ![Web](/artifacts/image00001.png), verified.

      ![First](/artifacts/image00002.png)

      Here is ![Example](/artifacts/image00003.png).

      ![Last](/artifacts/image00004.png)
      """)
    XCTAssertEqual(rows.map { $0.items.map(\.label) }, [["First"], ["Last"]])
  }

  func testGalleryStripKeepsItsHeightInATallContainer() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let first = MessageArtifactBody.Media(resource: fixture.artifact(), label: "First")
    let next = MessageArtifactBody.Media(
      resource: fixture.artifact("image00002.png"), label: "Next")
    let card = MessageArtifactBody.Card(
      resource: first.resource, label: first.label, destination: nil, gallery: [first, next])
    let host = UIHostingController(
      rootView: card.view(
        viewer: fixture.viewer, images: [first.resource, next.resource], group: nil,
        loadsContent: false))
    let size = host.sizeThatFits(in: CGSize(width: 320, height: 720))
    let stripHeight = OkouControl.largeHeight + 2 * OkouSpace.xs
    XCTAssertEqual(
      size.height, 320 / OkouControl.coverAspect + OkouSpace.sm + stripHeight, accuracy: 1)
  }

  func testGalleryPreparesTheNextImageAndSharesItsTransferAcrossSelection() async throws {
    let started = expectation(description: "Next preview requested before paging")
    let gate = HTTPResponseGate()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { request in
        guard request.url?.lastPathComponent == "image00002.png" else { return }
        started.fulfill()
        await gate.wait()
      })
    defer { gate.open() }
    let reads = fixture.viewer.reads
    let first = MessageArtifactBody.Media(resource: fixture.artifact(), label: "First")
    let next = MessageArtifactBody.Media(
      resource: fixture.artifact("image00002.png"), label: "Next")
    let film = MessageArtifactBody.Media(
      resource: ChatArtifact(source: .file("film"), filename: "clip.mp4"), label: "Movie")
    let items = [first, next, film]
    let frames = reads.galleryFrames(in: items, selected: first, target: nil)
    reads.prefetch(frames.values)
    await fulfillment(of: [started], timeout: 3)
    let visible = try XCTUnwrap(frames[first.id])
    let firstCard = try await reads.store.get(visible.value).value
    XCTAssertNotNil(firstCard.thumbnail)
    let switched = reads.galleryFrames(in: items, selected: next, target: next.id)
    reads.prefetch(switched.values)
    gate.open()
    let second = try XCTUnwrap(switched[next.id])
    let nextCard = try await reads.store.get(second.value).value
    XCTAssertEqual(nextCard.artifact.id, next.id)
    XCTAssertNotNil(nextCard.thumbnail)
    let back = try XCTUnwrap(switched[first.id])
    let previous = try await reads.store.get(back.value).value
    XCTAssertEqual(previous.thumbnail, firstCard.thumbnail)
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 2)
  }

  func testGalleryKeepsAnExtensionlessImageWhenMemoryPressureInterruptsLookup() async throws {
    let entered = expectation(description: "Reading the next image's metadata")
    let firstLookup = Mutex(true)
    let gate = HTTPResponseGate()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeDetail: { link in
        guard link == "/artifacts/image00002" else { return }
        // Navigating after eviction can legitimately fetch the detail again.
        let isFirst = firstLookup.withLock { first in
          defer { first = false }
          return first
        }
        if isFirst { entered.fulfill() }
        await gate.wait()
      })
    defer { gate.open() }
    let viewer = fixture.viewer
    let source = "[First](/artifacts/image00001.png) [Next](/artifacts/image00002)"
    viewer.open(fixture.artifact(), group: .transcript(id: "gallery", sources: [source]))
    let preview = try XCTUnwrap(viewer.preview)
    XCTAssertNil(preview.pendingImageStack)
    await fulfillment(of: [entered], timeout: 3)
    viewer.reads.reduceMemory()
    gate.open()
    let content = try await artifactPreviewTask(viewer).value
    viewer.navigateImage(1, content: content, previewID: preview.id)
    let selected = try XCTUnwrap(viewer.preview)
    XCTAssertEqual(selected.galleryID, preview.galleryID)
    let pending = try XCTUnwrap(selected.pendingImageStack)
    XCTAssertEqual(pending.artifact.source, .reference("image00002", fragment: ""))
    XCTAssertEqual(pending.image(-1)?.source, preview.artifact.source)
    let next = try await artifactPreviewTask(viewer).value
    XCTAssertEqual(next.artifact.source, .reference("image00002", fragment: ""))
    XCTAssertNotNil(next.file)
  }

  func testGallerySharesOnlyThePendingLookupAndKeepsBothRenditions() async throws {
    let entered = expectation(description: "Gallery authorization started")
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let first = Mutex(true)
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { _ in
        let hold = first.withLock { pending in
          defer { pending = false }
          return pending
        }
        if hold {
          entered.fulfill()
          await gate.wait()
        }
      })
    let reads = fixture.viewer.reads
    let image = fixture.artifact()
    let frame = reads.card(image, size: .galleryFrame)
    let strip = reads.card(image, size: .galleryStrip)
    let large = try reads.store.get(frame.value)
    let small = try reads.store.get(strip.value)
    await fulfillment(of: [entered], timeout: 3)
    gate.open()
    let full = try await large.value
    let preview = try await small.value
    let fullData = try XCTUnwrap(full.thumbnail)
    let stripData = try XCTUnwrap(preview.thumbnail)
    let fullImage = try XCTUnwrap(UIImage(data: fullData)?.cgImage)
    let stripImage = try XCTUnwrap(UIImage(data: stripData)?.cgImage)
    XCTAssertGreaterThan(fullImage.width, stripImage.width)
    XCTAssertEqual(stripImage.width, 128)
    XCTAssertEqual(fixture.state.value.withLock { $0.references }, ["image00001.png"])

    reads.retry(frame)
    let reloaded = try await reads.store.get(frame.value).value
    XCTAssertNotNil(reloaded.thumbnail)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.references }, ["image00001.png", "image00001.png"])
  }

  func testClosingTheGalleryCancelsTheSharedLookupBeforeDownloading() async throws {
    let entered = expectation(description: "Gallery authorization started")
    let cancelled = expectation(description: "Gallery authorization cancelled")
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { _ in await gate.wait(started: entered, cancelled: cancelled) })
    let reads = fixture.viewer.reads
    let image = fixture.artifact()
    let frame = try reads.store.get(reads.card(image, size: .galleryFrame).value)
    let strip = try reads.store.get(reads.card(image, size: .galleryStrip).value)
    await fulfillment(of: [entered], timeout: 3)
    fixture.viewer.deactivate()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    let large = await frame.result
    let small = await strip.result
    XCTAssertThrowsError(try large.get())
    XCTAssertThrowsError(try small.get())
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)
  }

  func testMemoryPressureRetainsOpenPreviewButReleasesUnusedCards() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let viewer = fixture.viewer
    let first = fixture.artifact()
    let other = fixture.artifact("image00002.png")
    _ = try await viewer.card(first, thumbnail: false)
    _ = try await viewer.card(first, thumbnail: false)
    XCTAssertEqual(fixture.state.value.withLock { $0.references }, ["image00001.png"])
    viewer.open(other)
    let preview = try XCTUnwrap(viewer.preview)
    let content = try await artifactPreviewTask(viewer).value
    XCTAssertNotNil(content.file)
    viewer.reads.reduceMemory()
    XCTAssertEqual(viewer.preview?.id, preview.id)
    XCTAssertEqual(viewer.reads.metadata(other).filename, "From detail.png")
    _ = try await viewer.card(first, thumbnail: false)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.references.filter { $0 == "image00001.png" }.count }, 2)
  }

  func testClosingCancelsTheOriginalMetadataReadBeforeAnyContentAccess() async throws {
    let entered = expectation(description: "Metadata HTTP started")
    let cancelled = expectation(description: "Original metadata HTTP was cancelled")
    let gate = HTTPResponseGate()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeDetail: { _ in
        await gate.wait(started: entered, cancelled: cancelled)
      })
    let pending = Task { try await fixture.viewer.card(fixture.artifact(), thumbnail: true) }
    addTeardownBlock {
      gate.open()
      pending.cancel()
      _ = await pending.result
    }
    await fulfillment(of: [entered], timeout: 3)
    fixture.viewer.reads.reduceMemory()
    fixture.viewer.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    let result = await pending.result
    XCTAssertThrowsError(try result.get())
    XCTAssertEqual(fixture.state.value.withLock { $0.references }, [])
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)
  }

  func testAuthenticationAndUpgradeMetadataFailuresStopCardAccess() async throws {
    for status in [401, 426] {
      let reports = Mutex<[Int]>([])
      let fixture = try await ArtifactReadFixture.make(
        owner: self,
        didFail: { error in
          reports.withLock { $0.append((error as? APIClientError)?.statusCode ?? 0) }
        })
      fixture.state.value.withLock { $0.detailStatus = status }
      let result = await Task {
        try await fixture.viewer.card(fixture.artifact(), thumbnail: true)
      }.result
      XCTAssertThrowsError(try result.get()) { error in
        XCTAssertEqual((error as? APIClientError)?.statusCode, status)
      }
      XCTAssertEqual(reports.withLock { $0 }, [status])
      XCTAssertEqual(fixture.state.value.withLock { $0.references }, [])
      XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)
      fixture.viewer.open(fixture.artifact())
      let preview = await (try artifactPreviewTask(fixture.viewer)).result
      XCTAssertThrowsError(try preview.get()) { error in
        XCTAssertEqual((error as? APIClientError)?.statusCode, status)
      }
      XCTAssertEqual(reports.withLock { $0 }, [status])
      XCTAssertTrue(fixture.state.value.withLock { $0.references.isEmpty && $0.transfers == 0 })
    }
  }

  func testReplacingPreviewCancelsOriginalAuthorizationAndRejectsRetiredActions() async throws {
    let entered = expectation(description: "Old preview authorization started")
    let cancelled = expectation(description: "Old original HTTP was cancelled")
    let gate = HTTPResponseGate()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { request in
        guard request.url?.lastPathComponent == "image00001.png" else { return }
        await gate.wait(started: entered, cancelled: cancelled)
      })
    fixture.viewer.open(fixture.artifact())
    let old = try XCTUnwrap(fixture.viewer.preview)
    let original = try artifactPreviewTask(fixture.viewer)
    addTeardownBlock {
      gate.open()
      original.cancel()
      _ = await original.result
    }
    await fulfillment(of: [entered], timeout: 3)
    let replacement = fixture.artifact("image00002.png")
    fixture.viewer.open(replacement)
    await fulfillment(of: [cancelled], timeout: 3)
    let content = try await artifactPreviewTask(fixture.viewer).value
    gate.open()
    let retired = await original.result
    XCTAssertThrowsError(try retired.get())
    XCTAssertEqual(content.artifact.source, replacement.source)
    let file = try XCTUnwrap(content.file)
    XCTAssertNotNil(UIImage(contentsOfFile: file.url.path))
    fixture.viewer.share(file, previewID: old.id)
    fixture.viewer.downloadForSharing(previewID: old.id)
    XCTAssertNil(fixture.viewer.sharing)
    XCTAssertThrowsError(try old.store.get(old.value))
    XCTAssertEqual(fixture.viewer.preview?.artifact.source, replacement.source)
  }
}

@MainActor
private struct ArtifactReadFixture {

  let viewer: MessageArtifactStore
  let state: ArtifactReadState
  func artifact(_ id: String = "image00001.png") -> ChatArtifact {
    ChatArtifact(
      source: .reference(id, fragment: ""), filename: "Message.png", contentType: "image/png")
  }

  static func make(
    owner: XCTestCase,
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
      state.value.withLock { $0.transfers += 1 }
      return .init(headers: ["Content-Type": "image/png"], body: bytes)
    }
    owner.addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let targets = [
      "image00001.png": "87000000-0000-4000-8000-000000000001",
      "image00002.png": "87000000-0000-4000-8000-000000000002",
      "image00002": "87000000-0000-4000-8000-000000000002"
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
    return ArtifactReadFixture(viewer: viewer, state: state)
  }
}

private final class ArtifactReadState: Sendable {
  struct Value: Sendable {
    var detailStatus = 200
    var references: [String] = []
    var transfers = 0
  }
  let value = Mutex(Value())
}

@MainActor
func artifactPreviewTask(_ viewer: MessageArtifactStore) throws -> Task<
  MessageArtifactPreviewRead.Content, Error
> {
  let preview = try XCTUnwrap(viewer.preview)
  return try preview.store.get(preview.value)
}
