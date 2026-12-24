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

// Temporary simulator review. The hosted view contains only local sample media.
@MainActor
final class ChatMediaCaptureTests: XCTestCase {
  private let sampleData: [String: String] = [
    "sample0001.png":
      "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",
    "sample0002.png":
      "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",
    "sample0003.png":
      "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",
    "sample0004.png":
      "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",
    "sample0005.png":
      "iVBORw0KGgoAAAANSUhEUgAAAZAAAADhBAMAAAAUmP4vAAAAGFBMVEXvzJn/9bvOlWeidE99UTrosXpRNTE4JySox/hnAAAG+UlEQVR42u2dXY7jNgzHKUXIs9QTGEIPYDQXGCx8hb7naS/XKwyKXqBAT7CYG2wOsDvTh8xk/EF9i5Ldkk+ZZGP75z9JkZLiBWBjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2Nj62mi1Xk0ALzdjg4i9PsLOpQmIGb2+jvROWRjjuUfxwIx3j+PA7JxXn1MEKHD7xwCRDdKMLK1Y1E5l2wvCI0ksoMgJJLIDoKQSCJ7CEIhSYuRvYnJHp5F4Vuyi2cR+Ba7VpFnEfgWK1LatGlWhEEoYr1+tLMiDHI8EFEQQawIgzAIgzAIgzDI3kDe/B/fWBEG+d+D3AoiiBVhkFzvubEiHUBu7WKdFSkNktuxFLk18yx2rQTf0i08i3rjmdAGkH1zBBvpiF3rzQAACKOpBaEGsQ9laEOdGsTOfIxWEFoQu4gWUkFIQeQq7ukinRhkwBPkDQ4Gsjn0fX/pd/KzXWkFeR8aqTYwq5Y1gyDcUv55uvO56oF/G5A3DRkHlSIXAIPd/eHlUCCXuyMhKLKBJ1+rRfvFU5HaA5Xxl3XCDeSyvYKc1gm3jXM9jnsGqJK2TmOg3bEHUWTERvMGziUpHcvhXAMpyLVKkXIaI3ppEhJJ6lgO55KEIGcax8KdiyLgFzfnTCAIPlFT37mqligT3v/p7VvSvr7QgFzrYACI7WWjc2eycv24jLtrMQf6ozaNk+wza00eAfDpzLokslKYT96Eq+lJZG090Ot2zDDXI7F2CXIuTBnO69a0JPahSFnSUk+h0dw16V+HxNZyraewAoaOxFokRq7lAZLmXOUkdh7s53qBnhjvxSQ2VKJYiCwi8COImEKlPHFa12Wc5+ETVQ+pJ/z9zXW7F/nstwKOe/C93RQWGjahtHNwpEgSPW13v66Pa7KzHCKM8uoVLO2su7NIkEQmuZG0WC5cH+O66nq8oWhtUodkIlwdUv6NWd+Ms+cLHhLrvQAR1StGN1rbUxnjVdVGp0cbuJHby3Y/tkJmcCBHuHqrLZzEWhNwCEQSN4kt5IiKM4zEGhN8UotOIRmSOLYnj+rZt7nrEvPAGSxNCVcS9t3Ry/tY4csaYniB83wY+fEXdqjleHKJfG4OutDmXH375sXAXevzYOrLn8u7LdCVprkmU3S+RUcOpyb4kHXxZvLPq5Xqy9o7N1tgFnEyxXO4noqiE5wL5ZhHyMfViq/wYxknf7v0f31JkgMAXIvRDu9C6qFL1MD6dgNQeLwLdFItfa4TdyPcfRFJTnEFgjAIxU8AgNNP1JPTp2xd9RUeKMsowectTVI3gZ8qZ+rZFdkoidy0a8IsYUx84XkCABhHJCazptCF+0Z5B74JSz6+MdgzIK5uWuZSgLMLQTX5cK5pEwPBQdt3N3U5h6cLwTSRCfVGCGQEOL2ni9mp8htrnURife1zriKzUxVMdYi0jwZP+5wP8gi0kikbndQzyiFv8Ulhg9AIMP4zD7SiZyuKtFQgf826a1G+X/iMSJPuXDQgxdvOk5wrM60gXxtPyyqn/AGRviPo2CmCckWKObwk649y04oMHrrKQ1SjSbLHK+nqocaaHH6SGoIE70C1h9p6SEwFQULfrPhwXg+JLhfEDXIyJmLqKonE6GAl5PruiLyqkrUro3yQFFRCTpDXpih3Erd7nLaveiriCRWhC0tTBa0JhWtmpawUEl+dH32H3Zidrbc5VgNlk9TbwHxNjCnTBJ8Oh+TZynKQQhJV7YLlw3Ok04dkq4Gd2tqVKH1B9kEyRNRiweFC7+SOh2CCUy/CvfMiwp7xkz41zlrlJFNd95dFPbvQ+wpmmV1Sib3ESUnW2gNJTNKKnGctipPnOuH+uS6HrmNHThiXkEwtYj267dh9nET3T91JAsLEN4LdSKJiPWVRRZjcpvGZfGyXQ9rqkMn7ZX2dxsSTtjKWufJlIUxaFrIWgg3pfweY41YAmb96ay+Lx2xysHeSZVje+bWPBTf515NlO5syVXarMpB7HxzBoiZqt0obEB0shniclE53Gxb7Y8qneIXpNEEhbebIvrOEbLNLlLzIX4d6asAMuL9tluPr/XraIQtNqG+3FdRcBiGJlpdInSo/cqdf+VJ9YapXEqN4CFJVWYaOIIsk9kzZT5GDzGSZjhojlaNFdlekdRJTxMcXrVgU/SmEgT+yO5FhRyAA8Du9LK32opCPkwqaWU60yN0pQi6LgraWKMvrPhWhlKXLc+PjUeS+QeJRht3GSEKwpO2S7wbi/Fnl3ZJ/0tURxP0L0SHjWF1BMJTcX9d1BlmilDx9pzvIA6Xw2Y07AAEQv+jDlShoIj5irbXWQtc6kjq8FJ1BqheO6tD+1BOEqrVSh5eiOch/YvKhwRYpdXgp2oC0262mDi8FMUjzjYP/AsAn+JqmnL9SAAAAAElFTkSuQmCC",
    "sample0006.png":
      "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",
    "sample0007.png":
      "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",
    "sample0008.png":
      "iVBORw0KGgoAAAANSUhEUgAAAZAAAADhBAMAAAAUmP4vAAAAGFBMVEX2yrr99dTmr6DHgYKra3jdp511VGhCOlcGEosEAAAHeElEQVR42u2dy3HcOBCGGy2UzoAjQDECVSkB2jUhbAwb1wbig6s2AYcwp72KtUeXbe1hZqQh2Q00niS16JNeQ/DD3y+ADwF069atW7du3bp169atW7du3bp169atW7du3bp167alqVbjGAB4nY4Oosz1i3ooTUDs3dcvlcbAxhzzb44FYr3fHgdk5bzmmCDKhH9yCBDTKMFga8eq5VzYXpA6kuAGglSRBDcQpIokuIUgNSRpUdmbGG7hWTV8CzfxrAq+1V0ry7Mq+FZXJHfRZroiHaRGrJeP9q5IBzkeiMqIoK5IB+kgHaSDdJAOsjeQV/+vp65IB/nfg0wZEdQV6SCp3jN1RTYAmdrFelckN0imYykyNfOs7lqZvjUdTZGplWfVBnltJUj1GJkaCQIaNpBEKsgAv8/SgarfnEncZia81XQAABCj0CCPPyqSRHGIURQpZEmQ1d2YL3EcQhRFCvnnj7+qkcRziEhw/kEcXPkwecnlAHRSkCHmM/Ekb1HxKuNYFYXwBOPqg+jgER4LJ+ELyuuLMPESZx1C0WsV0P1ToZ5I74l/ZvMaDr5gQWICangXRHB4bnHmdUHKI8dtObw3a3Mo6hl+/bv84QmgaP6N5QiVTcrBEODBmp0sjp79rY1XFQQAUHMUvVGcPISaNF8YI9Ny6Sql0W9PEf3sigSZhqhWlRcLAoFHZpYkb+sRM62Tlj9zVxZkfk4UyZkEUYtPjd/eYWLWBWl2gp9/UyuASdzHoCy46jra6QSgPxvRqozrLHEdXLo1ynVARZQBP4lj9LGhxXydnKxHT57yJ2HO0YKFsQrJ6M1TXhLHgKhgp1WBRAem0lviudAPP+xYnESPoSKoPC2U49ZiJtgClyYZBUXQ09ZzIMoEt+w8JMMwxGa21WgmjmTgVseCxzaRxYhP0npkt3WE7uW4s3oj0dItjtXcuGTH8sQph4Ls9D4l7Q3c08lJyMni5p5xlutgmLKoIs50kDifRBBP+06TXAdDFTcKQzJInE8miKcI0O7lrjwmsCoQkAyDxPnkU8V7CSXKbWuOV9JavhTdkwyJ1YZNJ561IUXirjjGs2LjYd7T7JBaN3nf9XQYipFEL3/1JF7e4JBSbQSC+NeGdr1n6c6X8UIdVtq7DYZ0QfwbD4acNPQE15OkbYurNkJBYp3L3fa1gkkrRRRMF8S/NrLUUChs31NIBsgw34CGkEQLNl4COxqXWaD2at051bP8WyiKkGS50/jE1kZuimyoVCV5ll+TtQcNKF4bMge2vl8P6YL4SQxfuEzSga0VFF3ROiSOhHCuG8nlQw/e4rg6sA2NyxX4MTfiDRElTp6XFn9jw+PSJOI7YNiTUlQGviP5Nfvld++BrZWMS5KMkE1iiLm57mu78zLhPX33JEUrbenuk/AQt/ACAGXpi3CKEvk2lrIoOLC/tXgRNJdxOy1MQVn8FN/0xzL3oAkiLXYg2r0UveJ13IokurVIWfEHvcAEpwznR3f5kgRLa8oYlCifaZnRESMkte+mRitJkQQvg8g6N7BMq6iqtMTr6856Fu/oDUPH5/FLFSG9l3Uua+1Q0mUVc+oYUZGsLxANi57zkkb/lGFQdpLEev+AdGhL9gLpzjXCeA+nvQkF6dpqQ4G0+omFAq/MJIqtiitOgV6RCO/5J/LVCDuXrMrOzstKAvHuE6Uw5hOmF3AoK17vIU2fkmGrcTmM1YTp+3HkKwMb25jcPlHydbJUWbuMg1XmKqplSXOuxZJGFXvswrTgWBxuvAtJLD9XNTm4CTMh18JM5yr/umVF1T9V9Ike04Jjdkx9l+sLgqwbkzqvv6Z7uxCISyexlV7jrZZJy0rqiIo6m0/Qwt5P6cs5eSNgt6ZlSSLDvnIjjxkHxWiQfDu1UeTYroURIGaXBO6DKfJxQJw82FX4OmlC0spKWeT0h7NWJslpP66lzBEiQxIj+yNxicG+PUm4d5VV9uQ4+Vo+0BeE57gWJZWkUKgjBt1IWkf2HPFxBXEvJI45f3ll35JkcTXNJQf7bbEY+2/Bfn4rHTXMtWd0cesRG/nP2nSrxYiLv+Zda0shIpBx6WaDS1oh2qr/DjDA4kg5Utv4TWThIv16I3Xqmr2pLM7zLWZvPsiS2DpvJcb/pRfBzF6LlSXIUj5vIZxdaZBGLobF/mgPkY/v4eGggiItZHGSPyq00+iN/GXAn2pwldsy5WUpE/C3h0SYaCi5r1UpWmSnWHgTe5P2pbgi9ZOYa6ZIDVmcaMrrXB9ZJbF54qqxSql2oWcuS5nEhS1jpHi0oKwu1r30VjZavHc+176GqLJZfos4GlwMBWXh5T7Y62xINAABAAt/TDUivE2wt232NTSzuu1L04uhSbK43SlSV5b2l6cjZcHdgkDUnVzix380bGI27XW5+wORBEvcs1ibgfBPGEZKsT0Ii5L05qtNQSiU1GeXNgaZo+S8hGxzkDeUIe8oOwABUJ/MkZpGPhEfrPsltTCljqQPL8XGIMWXWfrQ/rQlSK0Vrz68FM1BPsTmQ4NbpPThpWgD0u5uNX14KSqDNL9x8D/mBPTSN/WIvwAAAABJRU5ErkJggg==",
    "sample0009.png":
      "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",
    "sample0010.png":
      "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"
  ]
  private let pages: [(String, String)] = [
    (
      "inline",
      "### 验收结果\n\n- [横图](/artifacts/sample0001.png)，共享设备样例排序正确。\n- [首页](/artifacts/sample0002.png) · [详情](/artifacts/sample0003.png) · [设置](/artifacts/sample0004.png) · [真机验收记录](https://example.org/report)\n- ![列表截图](/artifacts/sample0005.png)，逗号仍在原处。\n\n验证通过（[组合态](/artifacts/sample0006.png) · [发送成功](/artifacts/sample0007.png)）。\n\n### 九张图的行内引用\n\n- [1](/artifacts/sample0001.png) · [2](/artifacts/sample0002.png) · [3](/artifacts/sample0003.png) · [4](/artifacts/sample0004.png) · [5](/artifacts/sample0005.png) · [6](/artifacts/sample0006.png) · [7](/artifacts/sample0007.png) · [8](/artifacts/sample0008.png) · [9](/artifacts/sample0009.png)"
    ),
    ("wide", "### 横图预览\n\n![落日](</artifacts/sample0001.png> \"400x225\")\n\n横图下方接着显示说明文字。"),
    ("tall", "### 竖图预览\n\n![山湖](</artifacts/sample0010.png> \"225x400\")\n\n完整保留竖图比例。"),
    (
      "gallery",
      "### 九张风景图\n\n![暖橙](</artifacts/sample0001.png> \"400x225\")\n\n![湖蓝](</artifacts/sample0002.png> \"400x225\")\n\n![暮粉](</artifacts/sample0003.png> \"400x225\")\n\n![青绿](</artifacts/sample0004.png> \"400x225\")\n\n![琥珀](</artifacts/sample0005.png> \"400x225\")\n\n![雾紫](</artifacts/sample0006.png> \"400x225\")\n\n![灰绿](</artifacts/sample0007.png> \"400x225\")\n\n![玫红](</artifacts/sample0008.png> \"400x225\")\n\n![深蓝](</artifacts/sample0009.png> \"400x225\")\n\n点缩略图切换，查看每一版配色。"
    ),
    (
      "grid",
      "### 对比九种配色\n\n![暖橙](</artifacts/sample0001.png> \"image_grid 400x225\")\n\n![湖蓝](</artifacts/sample0002.png> \"image_grid 400x225\")\n\n![暮粉](</artifacts/sample0003.png> \"image_grid 400x225\")\n\n![青绿](</artifacts/sample0004.png> \"image_grid 400x225\")\n\n![琥珀](</artifacts/sample0005.png> \"image_grid 400x225\")\n\n![雾紫](</artifacts/sample0006.png> \"image_grid 400x225\")\n\n![灰绿](</artifacts/sample0007.png> \"image_grid 400x225\")\n\n![玫红](</artifacts/sample0008.png> \"image_grid 400x225\")\n\n![深蓝](</artifacts/sample0009.png> \"image_grid 400x225\")"
    ),
    (
      "list",
      "### 四种插画风格\n\n![暖橙日落](</artifacts/sample0001.png> \"image_list 400x225\") 橙色山脊映在湖面上，适合做温暖的欢迎页。\n\n![湖蓝清晨](</artifacts/sample0002.png> \"image_list 400x225\") 浅蓝的远山和深蓝的树影拉开了距离。\n\n![暮粉晚霞](</artifacts/sample0003.png> \"image_list 400x225\") 粉紫色调柔和，适合作为睡前故事的封面。\n\n![青绿山林](</artifacts/sample0004.png> \"image_list 400x225\") 用几层青绿色突出近景，画面显得安静。"
    )
  ]
  func testCaptureMessageBodies() async throws {
    let samples = sampleData
    let server = try ChatFileHTTPServer(paths: Set(samples.keys.map { "/" + $0 })) { request in
      let key = request.url?.lastPathComponent ?? ""
      let data = Data(base64Encoded: samples[key] ?? "") ?? Data()
      return .init(headers: ["Content-Type": "image/png"], body: data)
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let http = ChatHTTPFixture.api { request in
      let url = request.url
      let detail = url?.path == "/api/artifacts/by-url"
      let value =
        detail
        ? url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?.queryItems?.first(
          where: { $0.name == "url" })?.value : url?.path
      guard let name = value?.split(separator: "/").last.map(String.init),
        let encoded = samples[name]
      else { throw URLError(.unsupportedURL) }
      let number = name.dropFirst(6).prefix(4)
      if detail {
        return ChatHTTPResponse(
          body: """
            {"url":"/artifacts/\(name)","filename":"\(name)","contentType":"image/png","size":\(encoded.count*3/4),
             "preview":{"kind":"image","imageUrl":"\(origin)/\(name)"}}
            """)
      }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/\(name)","downloadUrl":"\(origin)/\(name)","filename":"\(name)",
          "contentType":"image/png","expiresAt":"2030-10-21T00:00:00Z","target":{"kind":"file","id":"87000000-0000-4000-8000-00000000\(number)"}}
          """)
    }
    let commands = ChatCommands(client: http.client, sync: ChatSync(client: http.client))
    let markdown = MessageMarkdownCache(baseURL: http.baseURL)
    let viewer = MessageArtifactStore(
      service: commands.artifacts, webURL: http.baseURL, markdown: markdown,
      graph: makeTestWorkspaceGraph(), didFail: { _ in })
    defer {
      viewer.close()
      commands.artifacts.closeFileCache()
      http.session.invalidateAndCancel()
    }
    let actions = store(http)
    let action = MessageActionContext(
      threadID: ConnectorHTTPFixtures.threadID, mediaGalleryEnabled: true)
    let context = MessageRenderPlan.Context(
      webURL: http.baseURL, action: action, permissionMember: nil, artifacts: viewer)
    for (name, source) in pages {
      _ = await markdown.renderPlan(for: source, context: context)
      let body = MessageBodyView(
        text: source, baseURL: http.baseURL, markdown: markdown,
        actionContext: action, connectorActions: actions, artifacts: viewer, loadsActions: true
      )
      .padding(.horizontal, 20).padding(.top, 12)
      .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
      .background(Color.white)
      .environment(\.colorScheme, .light)

      let host = UIHostingController(rootView: body)
      let window = try await mountNativeHost(host)
      defer { unmount(window) }
      window.overrideUserInterfaceStyle = .light
      let view = try XCTUnwrap(host.view)
      let format = UIGraphicsImageRendererFormat()
      format.scale = 2
      format.opaque = true
      let renderer = UIGraphicsImageRenderer(bounds: view.bounds, format: format)
      let started = ContinuousClock.now
      try await eventually(message: "Waiting for native image drawing") {
        !nativeViews(in: view).isEmpty && started.duration(to: .now) > .milliseconds(620)
      }
      view.layoutIfNeeded()
      let image = renderer.image { _ in
        _ = view.drawHierarchy(in: view.bounds, afterScreenUpdates: true)
      }
      let artifact = XCTAttachment(image: image)
      artifact.name = "Media-" + name
      artifact.lifetime = .keepAlways
      add(artifact)
      let picture = try XCTUnwrap(image.jpegData(compressionQuality: 0.84))
      let encoded = picture.base64EncodedString()
      for i in stride(from: 0, to: encoded.utf8.count, by: 800) {
        let chunk = try XCTUnwrap(
          String(bytes: encoded.utf8.dropFirst(i).prefix(800), encoding: .utf8))
        print("OKOU-MEDIA-REVIEW \(name) \(i) \(chunk)")
      }
    }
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
    let bytes = UIGraphicsImageRenderer(size: CGSize(width: 16, height: 16)).pngData { context in
      UIColor.systemIndigo.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 16, height: 16))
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
      guard let id = request.url?.lastPathComponent, let target = targets[id],
        request.url?.path == "/api/artifact-references/\(id)"
      else { throw URLError(.unsupportedURL) }
      state.value.withLock { $0.references.append(id) }
      await beforeResolve(request)
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/image","downloadUrl":"\(origin)/image","filename":"\(name)",
           "contentType":"\(contentType)","expiresAt":"2030-10-21T00:00:00Z",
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
