import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class OutboundMessageTests: XCTestCase {
  private func notes() throws -> URL {
    try CacheTestDirectory(owner: self).file("notes.txt", contents: Data("alpha".utf8))
  }

  func testAFileCanBeSentOnItsOwnWithoutCreatingAVisiblePlaceholder() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.attachmentDraft.importFiles([try notes()])
    try await waitForBusinessResult(watching: chat.composer) {
      chat.attachmentDraft.uploaded.count == 1
    }
    await chat.send()
    let post = try XCTUnwrap(fixture.sentMessages().first)
    XCTAssertFalse(post.hasTextContent)
    XCTAssertEqual(post.userMessage.parts.compactMap(\.fileId), [AttachmentFlowFixture.fileID])
    XCTAssertEqual(chat.messages.first?.attachments.first?.filename, "notes.txt")
    XCTAssertTrue(chat.attachmentDraft.items.isEmpty)
  }

  func testRemovingACompletedUploadSendsOnlyTheDescription() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.draft = "status"
    chat.attachmentDraft.importFiles([try notes()])
    try await waitForBusinessResult(watching: chat.composer) {
      chat.attachmentDraft.uploaded.count == 1
    }
    chat.attachmentDraft.remove(try XCTUnwrap(chat.attachmentDraft.items.first).id)
    await chat.send()
    let message = try XCTUnwrap(fixture.sentMessages().first)
    XCTAssertEqual(message.userMessage.parts.map(\.type), ["text"])
    XCTAssertEqual(message.userMessage.parts.first?.text, "status")
  }

  func testSendIsBlockedUntilAnInFlightUploadHasARealFileID() async throws {
    let upload = DraftRequest(expectation(description: "Putting file"))
    let fixture = AttachmentFlowFixture(storage: { await upload.intercept() })
    let chat = fixture.conversation()
    defer {
      upload.release()
      chat.close()
    }
    chat.draft = "read this"
    chat.attachmentDraft.importFiles([try notes()])
    await fulfillment(of: [upload.sent], timeout: 3)
    await chat.send()
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
    XCTAssertEqual(chat.draft, "read this")
    upload.release()
    try await waitForBusinessResult(watching: chat.composer) {
      chat.attachmentDraft.uploaded.count == 1
    }
    await chat.send()
    let parts = try XCTUnwrap(fixture.sentMessages().first).userMessage.parts
    XCTAssertEqual(parts.compactMap(\.text), ["read this"])
    XCTAssertEqual(parts.compactMap(\.fileId), [AttachmentFlowFixture.fileID])
  }

  func testRetryingAFailedFilePreservesTheChipAndItsCaption() async throws {
    let fixture = AttachmentFlowFixture(failUpload: true)
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.draft = "source"
    let files = chat.attachmentDraft
    files.importFiles([try notes()])
    try await waitForBusinessResult(watching: chat.composer) {
      if case .failed = files.items.first?.state { return true }
      return false
    }
    XCTAssertFalse(files.isReady)
    let item = try XCTUnwrap(files.items.first)
    let message = try XCTUnwrap(files.snapshot.uploadError)
    XCTAssertEqual(
      chat.composer.currentPresentation.notice(deliveryError: nil), .attachment(message))
    chat.composer.dismissWriteNotice()
    XCTAssertNil(chat.composer.currentPresentation.notice(deliveryError: nil))
    XCTAssertFalse(files.isReady)
    XCTAssertEqual(files.items.map(\.id), [item.id])
    files.retry(item.id)
    try await waitForBusinessResult(watching: chat.composer) { files.uploaded.count == 1 }
    XCTAssertEqual(files.items.map(\.id), [item.id])
    XCTAssertEqual(chat.draft, "source")
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 2)
  }

  func testRetryReplacesMissingRestoredFileInTheOriginalMessage() async throws {
    let fixture = AttachmentFlowFixture()
    let storage = CacheTestDirectory(owner: self).drafts(for: fixture.http)
    let first = fixture.conversation(storage: storage)
    first.draft = "Read this"
    first.attachmentDraft.importFiles([try notes()])
    try await waitForBusinessResult(watching: first.composer) {
      first.attachmentDraft.uploaded.count == 1
    }
    first.close()

    let replacement = ChatAttachment(
      id: UUID().uuidString, filename: "notes.txt", contentType: "text/plain", size: 5,
      url: "https://example.invalid/replacement")
    fixture.state.value.withLock { $0.replacement = replacement }
    let chat = fixture.conversation(storage: storage)
    defer { chat.close(discardingDraft: true) }
    let files = chat.attachmentDraft
    try await waitForBusinessResult(watching: chat.composer) {
      if case .failed(_, .upload) = files.items.first?.state { return true }
      return false
    }
    let item = try XCTUnwrap(files.items.first)
    files.retry(item.id)
    try await waitForBusinessResult(watching: chat.composer) {
      files.uploaded.map(\.id) == [replacement.id]
    }
    XCTAssertEqual(chat.composer.value.draftAttachments?.map(\.id), [replacement.id])
    await chat.send()
    let sent = try XCTUnwrap(fixture.sentMessages().first)
    XCTAssertEqual(sent.userMessage.parts.compactMap(\.fileId), [replacement.id])
    XCTAssertEqual(sent.userMessage.parts.compactMap(\.text), ["Read this"])
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 2)
  }

  func testEvictedLocalCopyRequiresReselectionInsteadOfRepeatingTheUpload() async throws {
    let fixture = AttachmentFlowFixture(failUpload: true)
    let chat = fixture.conversation()
    defer { chat.close() }
    let files = chat.attachmentDraft
    files.importFiles([try notes()])
    try await waitForBusinessResult(watching: chat.composer) {
      if case .failed = files.items.first?.state { return true }
      return false
    }
    let item = try XCTUnwrap(files.items.first)
    try FileManager.default.removeItem(at: item.file.url)
    files.retry(item.id)
    try await waitForBusinessResult(watching: chat.composer) {
      if case .failed(_, .chooseAgain) = files.items.first?.state { return true }
      return false
    }
    XCTAssertFalse(files.isReady)
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 1)
  }

  func testAnUnconfirmedMessageCanRecoverWithoutUploadingTheFileAgain() async throws {
    let fixture = AttachmentFlowFixture(failSend: true)
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.draft = "expense"
    chat.attachmentDraft.importFiles([try notes()])
    try await waitForBusinessResult(watching: chat.composer) {
      chat.attachmentDraft.uploaded.count == 1
    }
    await chat.send()
    let failed = try XCTUnwrap(chat.pending.first)
    XCTAssertEqual(chat.deliveryFailures[failed.id], .unconfirmed)
    await chat.retry(failed)
    let posts = try fixture.sentMessages()
    XCTAssertEqual(posts.map(\.clientEventId), [failed.id, failed.id])
    XCTAssertEqual(
      posts.last?.userMessage.parts.compactMap(\.fileId), [AttachmentFlowFixture.fileID])
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 1)
    XCTAssertTrue(chat.pending.isEmpty)
  }

  func testRecoveryAfterALostReceiptFindsTheAcceptedCopyInTheTranscript() async throws {
    let fixture = AttachmentFlowFixture(failSend: true, acceptBeforeFailure: true)
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.draft = "where is it"
    await chat.send()
    let stale = try XCTUnwrap(chat.pending.first)
    XCTAssertTrue(stale.needsRetry)
    await chat.retry(stale)
    XCTAssertEqual(try fixture.sentMessages().count, 1)
    XCTAssertEqual(chat.messages.map(\.text), ["where is it"])
    XCTAssertTrue(chat.deliveryFailures.isEmpty)
    XCTAssertTrue(chat.pending.isEmpty)
  }

  func testASecondTapDuringDeliveryKeepsTheNextDraftForLater() async throws {
    let sending = DraftRequest(expectation(description: "Server processing first message"))
    let fixture = AttachmentFlowFixture(sending: { await sending.intercept() })
    let chat = fixture.conversation()
    defer {
      sending.release()
      chat.close()
    }
    chat.draft = "first"
    let task = Task { await chat.send() }
    await fulfillment(of: [sending.sent], timeout: 3)
    XCTAssertEqual(chat.pending.map(\.text), ["first"])
    chat.draft = "second"
    await chat.send()
    sending.release()
    await task.value
    XCTAssertEqual(try fixture.sentMessages().count, 1)
    XCTAssertEqual(chat.draft, "second")
    XCTAssertEqual(chat.messages.map(\.text), ["first"])
  }

  func testAWhitespaceOnlyComposerNeverLeavesAnEmptyMessageInHistory() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    chat.draft = " \t \n "
    await chat.send()
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
    XCTAssertTrue(chat.pending.isEmpty)
    XCTAssertFalse(chat.isSending)
  }
}
