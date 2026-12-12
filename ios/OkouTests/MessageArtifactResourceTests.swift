import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class MessageArtifactResourceTests: XCTestCase {
  func testImageNavigationKeepsItsCoverAndRejectsRetiredOrOutOfRangeSelections() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let first = fixture.artifact()
    let second = fixture.artifact("image00002.png")
    fixture.viewer.open(first, images: [first, second])
    let original = try XCTUnwrap(fixture.viewer.preview)
    let firstContent = try await original.store.get(original.value).value
    let firstFile = try XCTUnwrap(firstContent.file)
    fixture.state.value.withLock { $0.name = "Second.png" }
    let cover = try await fixture.viewer.card(second, thumbnail: true)
    let thumbnail = try XCTUnwrap(cover.thumbnail)

    fixture.viewer.navigateImage(
      1, content: firstContent, previewID: original.id, thumbnail: thumbnail)
    let selected = try XCTUnwrap(fixture.viewer.preview)
    XCTAssertEqual(selected.thumbnail, thumbnail)
    let secondContent = try await selected.store.get(selected.value).value
    XCTAssertEqual(secondContent.artifact.id, second.id)
    XCTAssertNil(fixture.share(firstFile, from: original.id))
    let shared = try XCTUnwrap(fixture.share(try XCTUnwrap(secondContent.file), from: selected.id))
    XCTAssertEqual(shared.url.lastPathComponent, "Second.png")
    XCTAssertNotNil(UIImage(contentsOfFile: shared.url.path))

    fixture.viewer.navigateImage(-1, content: secondContent, previewID: original.id)
    XCTAssertEqual(fixture.viewer.preview?.artifact.id, second.id)
    fixture.viewer.navigateImage(1, content: secondContent, previewID: selected.id)
    XCTAssertEqual(fixture.viewer.preview?.artifact.id, second.id)

    fixture.viewer.navigateImage(-1, content: secondContent, previewID: selected.id)
    let returned = try await artifactPreviewTask(fixture.viewer).value
    XCTAssertEqual(returned.artifact.id, first.id)
    XCTAssertEqual(returned.file?.url, firstFile.url)
  }

  func testOrdinaryMixedResultsWaitForImageResolution() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let first = fixture.artifact()
    let pdf = ChatArtifact(source: .file("brief"), filename: "brief.pdf")
    let next = fixture.artifact("image00002.png")
    fixture.viewer.open(first, images: [first, pdf, next])
    let original = try XCTUnwrap(fixture.viewer.preview)
    XCTAssertNil(original.pendingImageStack)
    let content = try await original.store.get(original.value).value
    XCTAssertEqual(content.image(1)?.id, next.id)
  }

  func testExplicitStackCanPagePastAnUnavailablePhotoAndRetryTheSelectedPage() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let first = fixture.artifact()
    let next = fixture.artifact("image00002.png")
    fixture.state.value.withLock { $0.statuses["image00001.png"] = [404] }
    fixture.viewer.open(first, images: [first, next], group: .imageStack)
    let original = try XCTUnwrap(fixture.viewer.preview)
    let result = try await original.store.get(original.value).result
    XCTAssertThrowsError(try result.get())
    let stack = try XCTUnwrap(original.pendingImageStack)
    fixture.viewer.navigateImage(1, content: stack, previewID: original.id)
    let selected = try await artifactPreviewTask(fixture.viewer).value
    XCTAssertEqual(selected.artifact.id, next.id)
    XCTAssertNotNil(selected.file)
    fixture.viewer.retry()
    let retry = try XCTUnwrap(fixture.viewer.preview)
    XCTAssertEqual(retry.pendingImageStack?.image(-1)?.id, first.id)
    let retried = try await retry.store.get(retry.value).value
    XCTAssertEqual(retried.artifact.id, next.id)
  }

  func testRepeatedPhotoNavigatesInTheGroupThatOpenedItAndReusesItsDetail() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let same = fixture.artifact()
    let next = fixture.artifact("image00003.png")
    func group(_ id: String, _ neighbor: String) -> MessageArtifactGroup {
      .transcript(
        id: id,
        sources: [
          "![same](/artifacts/image00001.png) ![next](/artifacts/\(neighbor))"
        ])
    }
    fixture.viewer.open(same, group: group("first", "image00002.png"))
    let first = try await artifactPreviewTask(fixture.viewer).value
    XCTAssertEqual(first.image(1)?.id, fixture.artifact("image00002.png").id)
    fixture.viewer.open(same, group: group("second", "image00003"))
    let selected = try XCTUnwrap(fixture.viewer.preview)
    let second = try await selected.store.get(selected.value).value
    fixture.viewer.navigateImage(1, content: second, previewID: selected.id)
    let last = try await artifactPreviewTask(fixture.viewer).value
    XCTAssertEqual(fixture.viewer.preview?.group, .transcript(id: "second", sources: []))
    XCTAssertEqual(last.artifact.id, next.id)
    XCTAssertEqual(last.image(-1)?.id, same.id)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.detailLinks },
      [
        "/artifacts/image00001.png", "/artifacts/image00003"
      ])
  }

  func testSingleImageHasNoAdjacentNavigation() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let image = fixture.artifact()
    fixture.viewer.open(image, images: [image])
    let content = try await artifactPreviewTask(fixture.viewer).value

    XCTAssertEqual(content.artifact.id, image.id)
    XCTAssertNil(content.image(-1))
    XCTAssertNil(content.image(1))
  }

  func testMiddleImageHasBothAdjacentNavigationTargets() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let first = fixture.artifact()
    let middle = fixture.artifact("image00002.png")
    let last = fixture.artifact("image00003.png")
    fixture.viewer.open(middle, images: [first, middle, last])
    let content = try await artifactPreviewTask(fixture.viewer).value

    XCTAssertEqual(content.artifact.id, middle.id)
    XCTAssertEqual(content.image(-1)?.id, first.id)
    XCTAssertEqual(content.image(1)?.id, last.id)
  }

  func testConcurrentCardsShareTheirCoverAndCancellingOneWaiterKeepsTheOtherAlive() async throws {
    let entered = expectation(description: "Shared cover authorization started")
    let (gate, release) = AsyncStream<Void>.makeStream()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { _ in
        entered.fulfill()
        for await _ in gate { break }
      })
    let artifact = fixture.artifact()
    let first = Task { try await fixture.viewer.card(artifact, thumbnail: true) }
    let second = Task { try await fixture.viewer.card(artifact, thumbnail: true) }
    addTeardownBlock {
      release.finish()
      first.cancel()
      second.cancel()
      _ = await first.result
      _ = await second.result
    }
    await fulfillment(of: [entered], timeout: 3)
    first.cancel()
    release.finish()

    let cancelled = await first.result
    XCTAssertThrowsError(try cancelled.get()) { XCTAssertTrue($0 is CancellationError) }
    let card = try await second.value
    XCTAssertNotNil(card.thumbnail.flatMap(UIImage.init(data:)))
    let remounted = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertEqual(remounted.thumbnail, card.thumbnail)
    XCTAssertEqual(fixture.state.value.withLock { $0.references.count }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 1)

    fixture.viewer.open(card.artifact, thumbnail: card.thumbnail)
    XCTAssertEqual(fixture.viewer.preview?.thumbnail, card.thumbnail)
    fixture.viewer.dismiss()
  }

  func testFailedCardStaysFailedUntilItsOwnRetryWithoutReloadingOtherCards() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let artifact = fixture.artifact()
    fixture.state.value.withLock { $0.statuses["image00001.png"] = [503] }
    let failed = await Task { try await fixture.viewer.card(artifact, thumbnail: true) }.result
    XCTAssertThrowsError(try failed.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 503)
    }
    let repeated = await Task { try await fixture.viewer.card(artifact, thumbnail: true) }.result
    XCTAssertThrowsError(try repeated.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 503)
    }
    let other = fixture.artifact("image00002.png")
    let available = try await fixture.viewer.card(other, thumbnail: true)
    XCTAssertNotNil(available.thumbnail)
    fixture.viewer.reads.retry(fixture.viewer.reads.card(artifact, thumbnail: true))
    let recovered = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertNotNil(recovered.thumbnail)
    _ = try await fixture.viewer.card(other, thumbnail: true)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.references.filter { $0 == "image00001.png" }.count }, 2)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.references.filter { $0 == "image00002.png" }.count }, 1)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.detailLinks },
      ["/artifacts/image00001.png", "/artifacts/image00002.png"])
  }

  func testMetadataOnlyReadCannotSatisfyACoverRequest() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let artifact = fixture.artifact()
    let header = try await fixture.viewer.card(artifact, thumbnail: false)
    XCTAssertEqual(header.artifact.filename, "From detail.png")
    XCTAssertNil(header.thumbnail)
    let cover = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertNotNil(cover.thumbnail.flatMap(UIImage.init(data:)))
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 1)
  }

  func testSupplementaryMetadataFailureCannotBypassContentAuthorization() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    fixture.state.value.withLock {
      $0.detailStatus = 503
      $0.statuses["image00001.png"] = [403]
    }
    let artifact = fixture.artifact()
    let rejected = await Task { try await fixture.viewer.card(artifact, thumbnail: true) }.result
    XCTAssertThrowsError(try rejected.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 403)
    }
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)

    fixture.viewer.reads.retry(fixture.viewer.reads.card(artifact, thumbnail: true))
    let authorized = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertNotNil(authorized.thumbnail)
    let catalog = await
      (try fixture.viewer.reads.store.get(fixture.viewer.reads.detail(artifact).value)).result
    XCTAssertThrowsError(try catalog.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 503)
    }
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.references.count }, 2)
  }

  func testMetadataRefreshKeepsTheExistingCoverAndDownloadedPreviewFile() async throws {
    let fixture = try await ArtifactReadFixture.make(owner: self)
    let artifact = fixture.artifact()
    let card = try await fixture.viewer.card(artifact, thumbnail: true)
    fixture.viewer.open(card.artifact, thumbnail: card.thumbnail)
    let preview = try await artifactPreviewTask(fixture.viewer).value
    let originalFile = try XCTUnwrap(preview.file)
    let references = fixture.state.value.withLock { $0.references }
    let transfers = fixture.state.value.withLock { $0.transfers }

    fixture.state.value.withLock { $0.name = "Updated details.png" }
    fixture.viewer.refreshDetails()
    _ = try await fixture.viewer.reads.store.get(fixture.viewer.reads.detail(artifact).value).value
    let retained = try await artifactPreviewTask(fixture.viewer).value
    XCTAssertEqual(fixture.viewer.reads.metadata(retained.artifact).filename, "Updated details.png")
    XCTAssertEqual(retained.file?.url, originalFile.url)
    let existing = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertEqual(existing.thumbnail, card.thumbnail)
    XCTAssertEqual(fixture.state.value.withLock { $0.references }, references)
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, transfers)
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 2)
  }

  func testDeactivationCancelsTheOriginalCardAndReentryUsesFreshMetadata() async throws {
    let entered = expectation(description: "Old card authorization started")
    let cancelled = expectation(description: "Original authorization was cancelled")
    let (gate, release) = AsyncStream<Void>.makeStream()
    let first = Mutex(true)
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { _ in
        let holds = first.withLock { value in
          let old = value
          value = false
          return old
        }
        if holds {
          await withTaskCancellationHandler {
            entered.fulfill()
            for await _ in gate { break }
          } onCancel: {
            cancelled.fulfill()
          }
        }
      })
    let artifact = fixture.artifact()
    let old = Task { try await fixture.viewer.card(artifact, thumbnail: true) }
    addTeardownBlock {
      release.finish()
      old.cancel()
      _ = await old.result
    }
    await fulfillment(of: [entered], timeout: 3)
    fixture.viewer.deactivate()
    await fulfillment(of: [cancelled], timeout: 3)
    release.finish()
    let retired = await old.result
    XCTAssertThrowsError(try retired.get())

    fixture.state.value.withLock { $0.name = "New visit.png" }
    let current = try await fixture.viewer.card(artifact, thumbnail: true)
    XCTAssertEqual(current.artifact.filename, "New visit.png")
    XCTAssertNotNil(current.thumbnail)
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 2)
  }

  func testClosingCancelsTheOriginalMetadataReadBeforeAnyContentAccess() async throws {
    let entered = expectation(description: "Metadata HTTP started")
    let cancelled = expectation(description: "Original metadata HTTP was cancelled")
    let (gate, release) = AsyncStream<Void>.makeStream()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeDetail: {
        await withTaskCancellationHandler {
          entered.fulfill()
          for await _ in gate { break }
        } onCancel: {
          cancelled.fulfill()
        }
      })
    let pending = Task { try await fixture.viewer.card(fixture.artifact(), thumbnail: true) }
    addTeardownBlock {
      release.finish()
      pending.cancel()
      _ = await pending.result
    }
    await fulfillment(of: [entered], timeout: 3)
    fixture.viewer.close()
    await fulfillment(of: [cancelled], timeout: 3)
    release.finish()
    let result = await pending.result
    XCTAssertThrowsError(try result.get())
    XCTAssertEqual(fixture.state.value.withLock { $0.references }, [])
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)
  }

  func testCoverWaitingForMetadataFollowsAnExplicitRefresh() async throws {
    let entered = expectation(description: "Initial metadata read started")
    let cancelled = expectation(description: "Superseded metadata read was cancelled")
    let (gate, release) = AsyncStream<Void>.makeStream()
    let first = Mutex(true)
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeDetail: {
        let holds = first.withLock { value in
          let old = value
          value = false
          return old
        }
        if holds {
          await withTaskCancellationHandler {
            entered.fulfill()
            for await _ in gate { break }
          } onCancel: {
            cancelled.fulfill()
          }
        }
      })
    let pending = Task { try await fixture.viewer.card(fixture.artifact(), thumbnail: true) }
    addTeardownBlock {
      release.finish()
      pending.cancel()
      _ = await pending.result
    }
    await fulfillment(of: [entered], timeout: 3)
    fixture.state.value.withLock { $0.name = "Refreshed metadata.png" }
    try fixture.viewer.reads.refreshDetail(fixture.artifact())
    await fulfillment(of: [cancelled], timeout: 3)
    release.finish()
    let card = try await pending.value
    XCTAssertEqual(card.artifact.filename, "Refreshed metadata.png")
    XCTAssertNotNil(card.thumbnail)
    XCTAssertEqual(fixture.state.value.withLock { $0.detailLinks.count }, 2)
    XCTAssertEqual(fixture.state.value.withLock { $0.references.count }, 1)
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
    }
  }

  func testOptionalDocumentCoverCannotSwallowAForceUpgradeResponse() async throws {
    let reports = Mutex<[Int]>([])
    let fixture = try await ArtifactReadFixture.make(
      owner: self, contentType: "application/pdf",
      didFail: { error in
        reports.withLock { $0.append((error as? APIClientError)?.statusCode ?? 0) }
      })
    fixture.state.value.withLock { $0.statuses["image00001.png"] = [200, 426] }
    let result = await Task {
      try await fixture.viewer.card(fixture.artifact(), thumbnail: true)
    }.result
    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 426)
    }
    XCTAssertEqual(reports.withLock { $0 }, [426])
    XCTAssertEqual(fixture.state.value.withLock { $0.transfers }, 0)
  }

  func testCancelledPreviewWaiterLeavesTheSharedOriginalReadAvailable() async throws {
    let entered = expectation(description: "Preview authorization started")
    let cancelled = Mutex(false)
    let (gate, release) = AsyncStream<Void>.makeStream()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { _ in
        await withTaskCancellationHandler {
          entered.fulfill()
          for await _ in gate { break }
        } onCancel: {
          cancelled.withLock { $0 = true }
        }
      })
    fixture.viewer.open(fixture.artifact())
    let original = try artifactPreviewTask(fixture.viewer)
    let abandoned = Task { try await original.value }
    addTeardownBlock {
      release.finish()
      abandoned.cancel()
      original.cancel()
      _ = await abandoned.result
      _ = await original.result
    }
    await fulfillment(of: [entered], timeout: 3)
    abandoned.cancel()
    release.finish()

    let content = try await artifactPreviewTask(fixture.viewer).value
    let file = try XCTUnwrap(content.file)
    XCTAssertNotNil(UIImage(contentsOfFile: file.url.path))
    XCTAssertEqual(content.artifact.filename, "From detail.png")
    XCTAssertFalse(cancelled.withLock { $0 })
    _ = await abandoned.result
  }

  func testReplacingPreviewCancelsOriginalAuthorizationAndRejectsRetiredActions() async throws {
    let entered = expectation(description: "Old preview authorization started")
    let cancelled = expectation(description: "Old original HTTP was cancelled")
    let (gate, release) = AsyncStream<Void>.makeStream()
    let fixture = try await ArtifactReadFixture.make(
      owner: self,
      beforeResolve: { request in
        guard request.url?.lastPathComponent == "image00001.png" else { return }
        await withTaskCancellationHandler {
          entered.fulfill()
          for await _ in gate { break }
        } onCancel: {
          cancelled.fulfill()
        }
      })
    fixture.viewer.open(fixture.artifact())
    let old = try XCTUnwrap(fixture.viewer.preview)
    let original = try artifactPreviewTask(fixture.viewer)
    addTeardownBlock {
      release.finish()
      original.cancel()
      _ = await original.result
    }
    await fulfillment(of: [entered], timeout: 3)
    let replacement = fixture.artifact("image00002.png")
    fixture.viewer.open(replacement)
    await fulfillment(of: [cancelled], timeout: 3)
    let content = try await artifactPreviewTask(fixture.viewer).value
    release.finish()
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

  func testPresentationAndDetailRetirementCancelOriginalShareAuthorization() async throws {
    for retirement in ["dismiss", "replace", "deactivate", "close"] {
      let entered = expectation(description: "Share authorization started: \(retirement)")
      let cancelled = expectation(description: "Original share HTTP cancelled: \(retirement)")
      let (gate, release) = AsyncStream<Void>.makeStream()
      let initial = Mutex(true)
      let fixture = try await ArtifactReadFixture.make(
        owner: self, contentType: "text/html",
        beforeResolve: { request in
          guard request.url?.lastPathComponent == "image00001.png" else { return }
          let preview = initial.withLock { value in
            let old = value
            value = false
            return old
          }
          if preview { return }
          await withTaskCancellationHandler {
            entered.fulfill()
            for await _ in gate { break }
          } onCancel: {
            cancelled.fulfill()
          }
        })
      fixture.viewer.open(fixture.artifact())
      let content = try await artifactPreviewTask(fixture.viewer).value
      XCTAssertNotNil(content.contentURL)
      let presentation = try XCTUnwrap(fixture.viewer.preview)
      fixture.viewer.downloadForSharing(previewID: presentation.id)
      let download = try presentation.store.get(presentation.download)
      addTeardownBlock {
        release.finish()
        download.cancel()
        _ = await download.result
      }
      await fulfillment(of: [entered], timeout: 3)
      switch retirement {
      case "dismiss": fixture.viewer.dismiss()
      case "replace": fixture.viewer.open(fixture.artifact("image00002.png"))
      case "deactivate": fixture.viewer.deactivate()
      default: fixture.viewer.close()
      }
      await fulfillment(of: [cancelled], timeout: 3)
      release.finish()
      let retired = await download.result
      XCTAssertThrowsError(try retired.get())
      XCTAssertThrowsError(try presentation.store.get(presentation.download))
    }
  }
}

@MainActor
private struct ArtifactReadFixture {

  let viewer: MessageArtifactStore
  let state: ArtifactReadState
  let contentType: String

  func share(_ file: ChatAttachmentFile, from previewID: UUID) -> ChatAttachmentFile? {
    viewer.share(file, previewID: previewID)
    let shared = viewer.sharing?.file
    viewer.dismissSharing()
    return shared
  }

  func artifact(_ id: String = "image00001.png") -> ChatArtifact {
    ChatArtifact(
      source: .reference(id, fragment: ""), filename: "Message.png", contentType: contentType)
  }

  static func make(
    owner: XCTestCase, contentType: String = "image/png",
    beforeDetail: @escaping @Sendable () async -> Void = {},
    beforeResolve: @escaping @Sendable (URLRequest) async -> Void = { _ in },
    didFail: @escaping @MainActor (Error) -> Void = {
      XCTFail("Unexpected workspace failure: \($0)")
    }
  ) async throws -> ArtifactReadFixture {
    let state = ArtifactReadState()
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
    let references: Set<String> = [
      "image00001.png", "image00002.png", "image00003.png", "image00003"
    ]
    let http = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      if request.url?.path == "/api/artifacts/by-url",
        let link = request.url.flatMap({ URLComponents(url: $0, resolvingAgainstBaseURL: false) })?
          .queryItems?.first(where: { $0.name == "url" })?.value,
        references.contains(where: { link == "/artifacts/" + $0 })
      {
        let (status, name) = state.value.withLock { value in
          value.detailLinks.append(link)
          return (value.detailStatus, value.name)
        }
        await beforeDetail()
        if status != 200 { return failure(status) }
        return ChatHTTPResponse(
          body: """
            {"filename":"\(name)","contentType":"\(contentType)","size":100,"preview":{"kind":"\(ChatArtifact(source: .reference("id", fragment: ""), filename: name, contentType: contentType).kind.rawValue)"}}
            """)
      }
      guard let id = request.url?.lastPathComponent, references.contains(id),
        request.url?.path == "/api/artifact-references/\(id)"
      else { throw URLError(.unsupportedURL) }
      let (status, name) = state.value.withLock { value in
        value.references.append(id)
        var statuses = value.statuses[id] ?? []
        let status = statuses.isEmpty ? 200 : statuses.removeFirst()
        value.statuses[id] = statuses
        return (status, value.name)
      }
      await beforeResolve(request)
      if status != 200 { return failure(status) }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/image","downloadUrl":"\(origin)/image","filename":"\(name)","contentType":"\(contentType)"}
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
    return ArtifactReadFixture(viewer: viewer, state: state, contentType: contentType)
  }

  private nonisolated static func failure(_ status: Int) -> ChatHTTPResponse {
    ChatHTTPResponse(status: status, body: "{\"error\":{\"message\":\"Fixture rejection\"}}")
  }
}

private final class ArtifactReadState: Sendable {
  struct Value: Sendable {
    var name = "From detail.png"
    var detailStatus = 200
    var statuses: [String: [Int]] = [:]
    var detailLinks: [String] = []
    var references: [String] = []
    var transfers = 0
  }
  let value = Mutex(Value())
}
