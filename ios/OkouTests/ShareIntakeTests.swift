import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class ShareIntakeTests: XCTestCase {
  private let site = "https://news.example.invalid/post?a=b#highlights"
  private func link() throws -> NSItemProvider {
    NSItemProvider(object: try XCTUnwrap(NSURL(string: site)))
  }

  private func file(_ text: String) throws -> NSItemProvider {
    let item = NSItemProvider()
    let url = try CacheTestDirectory(owner: self).file("note.txt", contents: Data(text.utf8))
    item.registerFileRepresentation(
      forTypeIdentifier: UTType.plainText.identifier, fileOptions: [], visibility: .all
    ) { complete in
      complete(url, false, nil)
      return nil
    }
    return item
  }

  private func draft(_ fixture: ShareChatFixture, _ providers: [NSItemProvider], allow: Bool = true)
    async throws -> ShareChatStore
  {
    let selection = try await ShareAttachmentSelection.load(providers)
    let store = ShareChatStore(
      client: fixture.http.client, selection: selection, allowsSharing: { allow })
    addTeardownBlock { @MainActor in store.close() }
    return store
  }

  func testBrowserTitleDoesNotBecomeASecondAttachmentOrExtraPrompt() async throws {
    let provider = ShareChatFixture()
    let share = try await draft(
      provider, [try link(), NSItemProvider(object: "Page title" as NSString)])
    XCTAssertEqual(share.snapshot.text, site + "\n")
    let posted = await share.send()
    XCTAssertTrue(posted)
    let state = provider.state.value.withLock { $0 }
    XCTAssertEqual(state.accepted.map(\.prompt), [site])
    XCTAssertTrue(state.uploadBytes.isEmpty)
  }

  func testASelectionWithTwoDistinctLinksRequiresAnotherShareAction() async throws {
    let first = try link()
    let second = NSItemProvider(object: try XCTUnwrap(NSURL(string: "https://second.invalid")))
    do {
      _ = try await ShareAttachmentSelection.load([first, second])
      XCTFail("Ambiguous destination accepted")
    } catch ShareAttachmentSelection.SelectionError.unsupported {
      let single = try await ShareAttachmentSelection.load([second])
      XCTAssertEqual(single.webURL?.host, "second.invalid")
    }
  }

  func testDecliningSharingLeavesAllFilesEditableAndSendsNoBytes() async throws {
    let service = ShareChatFixture()
    let share = try await draft(service, [try file("local only")], allow: false)
    let posted = await share.send()
    XCTAssertFalse(posted)
    XCTAssertTrue(share.snapshot.canEdit)
    XCTAssertEqual(share.snapshot.files.count, 1)
    XCTAssertTrue(service.state.value.withLock { $0.preparations.isEmpty && $0.creations.isEmpty })
  }

  func testRemovingOneOfTwoSameNamedFilesUploadsOnlyTheRemainingBytes() async throws {
    let service = ShareChatFixture()
    let share = try await draft(service, [try file("invoice"), try file("receipt")])
    share.remove(try XCTUnwrap(share.snapshot.files.first).id)
    share.edit("classify")
    let accepted = await share.send()
    XCTAssertTrue(accepted)
    let result = service.state.value.withLock { $0 }
    XCTAssertEqual(result.uploadBytes, [Data("receipt".utf8)])
    let message = try XCTUnwrap(result.accepted.first)
    XCTAssertEqual(
      message.userMessage.parts.compactMap { $0["fileId"]?.string }, result.preparations.map(\.id))
    XCTAssertEqual(message.userMessage.text, "classify")
  }

  func testAnUploadRejectedForAccessDoesNotCreateAnEmptyChat() async throws {
    let service = ShareChatFixture(uploadFailureStatus: 403)
    let share = try await draft(service, [try file("personal")])
    let accepted = await share.send()
    XCTAssertFalse(accepted)
    XCTAssertEqual(share.snapshot.delivery, .blocked)
    XCTAssertTrue(share.snapshot.hasFailedUpload)
    XCTAssertTrue(service.state.value.withLock { $0.creations.isEmpty })
  }

  func testARequiredUpgradeLeavesTheShareBlockedBeforeChatCreation() async throws {
    let service = ShareChatFixture(requiresUpgrade: true)
    let share = try await draft(service, [try link()])
    let success = await share.send()
    XCTAssertFalse(success)
    XCTAssertFalse(share.snapshot.canSend)
    XCTAssertNotNil(share.snapshot.error)
    XCTAssertTrue(service.state.value.withLock { $0.creations.isEmpty })
  }

  func testAChatCreatedWithALostResponseIsReusedWhenDeliveryResumes() async throws {
    let fixture = ShareChatFixture(failCreationResponse: true)
    let share = try await draft(fixture, [try link()])
    let first = await share.send()
    XCTAssertFalse(first)
    let id = try XCTUnwrap(share.snapshot.attempt?.threadID)
    let recovered = await share.send()
    XCTAssertTrue(recovered)
    XCTAssertEqual(fixture.state.value.withLock { $0.creations }, [id])
    XCTAssertEqual(fixture.state.value.withLock { $0.accepted.map(\.threadId) }, [id])
  }

  func testShareRetryReconcilesTheAcceptedMessageBeforeAnySecondTransfer() async throws {
    let service = ShareChatFixture(failFirstSend: true, acceptBeforeFailure: true)
    let share = try await draft(service, [try file("shared")])
    let first = await share.send()
    XCTAssertFalse(first)
    XCTAssertFalse(share.snapshot.canEdit)
    let retry = await share.send()
    XCTAssertTrue(retry)
    let state = service.state.value.withLock { $0 }
    XCTAssertGreaterThan(state.historyReads, 0)
    XCTAssertEqual(state.messages.count, 1)
    XCTAssertEqual(state.uploadBytes, [Data("shared".utf8)])
    XCTAssertFalse(share.snapshot.canSend)
  }

  func testUnconfirmedShareRetryKeepsTheSortAndMessageIdentities() async throws {
    let fixture = ShareChatFixture(failFirstSend: true)
    let share = try await draft(fixture, [try link()])
    let original = await share.send()
    XCTAssertFalse(original)
    share.edit("unreviewed replacement")
    let retry = await share.send()
    XCTAssertTrue(retry)
    let attempts = fixture.state.value.withLock { $0.messages }
    XCTAssertEqual(attempts.map(\.prompt), [site, site])
    XCTAssertEqual(attempts.first?.chatThreadSortEventId, attempts.last?.chatThreadSortEventId)
    XCTAssertEqual(attempts.first?.clientEventId, attempts.last?.clientEventId)
  }

  func testPendingHandoffStaysInvisibleUntilEveryFileIsPublished() throws {
    let folder = CacheTestDirectory(owner: self)
    let inbox = ShareInbox(root: folder.url.appending(path: "incoming"))
    let stage = try inbox.stage()
    let first = try folder.file("first.txt", contents: Data("a".utf8))
    let next = try folder.file("next.txt", contents: Data("b".utf8))
    try ShareInbox.copy(first, to: stage, index: 0)
    XCTAssertTrue(try inbox.files().isEmpty)
    try ShareInbox.copy(next, to: stage, index: 1)
    try inbox.publish(stage)
    let ready = try inbox.files()
    XCTAssertEqual(ready.map(\.lastPathComponent), ["first.txt", "next.txt"])
    try inbox.discard(XCTUnwrap(ready.first))
    XCTAssertEqual(try inbox.files().map(\.lastPathComponent), ["next.txt"])
    XCTAssertEqual(try Data(contentsOf: first), Data("a".utf8))
  }

  func testOldSharesExpireWithoutSweepingANeighboringFile() throws {
    let folder = CacheTestDirectory(owner: self)
    let inbox = ShareInbox(root: folder.url)
    let note = try folder.file("other.txt", contents: Data("keep".utf8))
    let stage = try inbox.stage()
    try ShareInbox.copy(note, to: stage, index: 0)
    try inbox.publish(stage)
    XCTAssertEqual(try inbox.files().count, 1)
    XCTAssertTrue(try inbox.files(now: .now.addingTimeInterval(2 * 86400)).isEmpty)
    XCTAssertEqual(try Data(contentsOf: note), Data("keep".utf8))
  }
}
