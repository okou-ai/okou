import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class AttachmentDraftTests: XCTestCase {
  func testQueuedFileUploadsOnceWhenARestoredAttachmentFinishesValidation() async throws {
    let files = (1...3).map { index in
      ChatAttachment(
        id: UUID().uuidString.lowercased(), filename: "restored-\(index).txt",
        contentType: "text/plain", size: 5)
    }
    let checks = Dictionary(uniqueKeysWithValues: files.map { ($0.id, HTTPResponseGate()) })
    defer { for gate in checks.values { gate.open() } }
    let fixture = AttachmentFlowFixture(fileChecks: checks)
    let parts = files.map { file in
      MessageJSON.object([
        "type": .string("file"), "fileId": .string(file.id),
        "filenameSnapshot": .string(file.filename), "contentType": .string(file.contentType)
      ])
    }
    fixture.state.value.withLock {
      $0.draft = ComposerDraft(
        document: ChatDraftDocument(parts: parts),
        attachments: files.map { .init(attachment: $0, url: "artifact://\($0.id)") })
    }
    let directory = CacheTestDirectory(owner: self)
    let storage = directory.drafts(for: fixture.http)
    let editor = fixture.conversation(storage: storage)
    defer { editor.close() }
    await editor.composer.synchronize()

    editor.attachmentDraft.importFiles([try makeFile()])
    try await waitForBusinessResult(watching: editor.composer) {
      editor.attachmentDraft.items.last?.state == .waiting
    }
    XCTAssertTrue(fixture.state.value.withLock { $0.preparations.isEmpty })
    try XCTUnwrap(checks.values.first).open()
    try await waitForBusinessResult(watching: editor.composer) {
      editor.attachmentDraft.uploaded.contains { $0.id == AttachmentFlowFixture.fileID }
    }
    for gate in checks.values { gate.open() }
    try await waitForBusinessResult(watching: editor.composer) {
      editor.attachmentDraft.isReady
    }
    await editor.send()

    let sent = try fixture.sentMessages()
    XCTAssertEqual(
      sent.map { $0.userMessage.parts.compactMap(\.fileId) },
      [files.map(\.id) + [AttachmentFlowFixture.fileID]])
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 1)
  }

  func testAddingSharedFileConsumesOnlyItsSourceWithoutSending() async throws {
    let fixture = AttachmentFlowFixture()
    let editor = fixture.conversation()
    defer { editor.close() }
    await editor.composer.synchronize()
    let inbox = ShareInbox(root: CacheTestDirectory(owner: self).url)
    let folder = try inbox.stage()
    let original = try makeFile()
    for index in 0...1 {
      try ShareInbox.copy(original, to: folder, index: index)
    }
    try inbox.publish(folder)
    let files = try inbox.files()
    editor.attachmentDraft.importFiles([try XCTUnwrap(files.first)], fromInbox: inbox)
    try await waitForBusinessResult(watching: editor.composer) {
      editor.attachmentDraft.hasAttachments && editor.attachmentDraft.isReady
    }
    let item = try XCTUnwrap(editor.attachmentDraft.items.first)
    XCTAssertEqual(try Data(contentsOf: item.file.url), Data("notes".utf8))
    XCTAssertEqual(try inbox.files(), Array(files.dropFirst()))
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
  }

  func testFileRetrySurvivesAColdStartWithoutDuplicatingAnAcceptedSend() async throws {
    for committed in [false, true] {
      let fixture = AttachmentFlowFixture(
        failUpload: true, failSend: true, acceptBeforeFailure: committed)
      let directory = CacheTestDirectory(owner: self)
      let storage = directory.drafts(for: fixture.http)
      let editor = fixture.conversation(storage: storage)
      defer { editor.close() }
      await editor.composer.synchronize()
      let original = try makeFile()
      editor.attachmentDraft.importFiles([original])
      try await waitForBusinessResult(watching: editor.composer) {
        editor.attachmentDraft.items.contains {
          if case .failed = $0.state { true } else { false }
        }
      }
      let failed = try XCTUnwrap(editor.attachmentDraft.items.first)
      XCTAssertNotEqual(failed.file.url, original)
      XCTAssertTrue(FileManager.default.fileExists(atPath: failed.file.url.path))
      await editor.send()
      XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
      editor.attachmentDraft.retry(failed.id)
      try await waitForBusinessResult(watching: editor.composer) {
        editor.attachmentDraft.hasAttachments && editor.attachmentDraft.isReady
      }
      editor.draft = "\n  Only once 🌷  "
      await editor.send()
      let pending = try XCTUnwrap(editor.pending.first)
      XCTAssertTrue(pending.needsRetry)
      XCTAssertEqual(pending.message.copyText, "Only once 🌷")
      XCTAssertEqual(pending.attachments.first?.id, AttachmentFlowFixture.fileID)
      XCTAssertFalse(FileManager.default.fileExists(atPath: failed.file.url.path))
      editor.close()

      let reopened = fixture.conversation(
        storage: directory.drafts(for: fixture.http))
      defer { reopened.close() }
      XCTAssertEqual(reopened.pending.first?.id, pending.id)
      XCTAssertEqual(reopened.messages.first?.copyText, "Only once 🌷")
      XCTAssertEqual(reopened.draft, "")
      await reopened.composer.synchronize()
      await reopened.refresh()
      XCTAssertEqual(fixture.state.value.withLock { $0.messages.count }, 1)
      if !committed {
        let outstanding = try XCTUnwrap(reopened.pending.first)
        await reopened.retry(outstanding)
      }
      XCTAssertTrue(reopened.pending.isEmpty)
      let sent = try fixture.sentMessages()
      XCTAssertEqual(
        sent.map(\.clientEventId), Array(repeating: pending.id, count: committed ? 1 : 2))
      XCTAssertTrue(
        sent.allSatisfy { $0.userMessage.parts.last?.fileId == AttachmentFlowFixture.fileID })
      XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 2)
      XCTAssertEqual(fixture.state.value.withLock { $0.draft }, ComposerDraft())
      XCTAssertTrue(FileManager.default.fileExists(atPath: original.path))
    }
  }

  func testClosingWorkspaceCancelsInFlightUploadAndCleansItsPrivateCopy() async throws {
    let started = expectation(description: "Upload reached storage")
    let gate = HTTPResponseGate()
    let fixture = AttachmentFlowFixture(storage: {
      started.fulfill()
      await gate.wait()
    })
    let store = fixture.http.workspace()
    defer {
      let closing = store.close()
      gate.open()
      await closing.value
    }
    let source = try makeFile()
    store.newChatDraft = "Read this"
    store.newAttachmentDraft.importFiles([source])
    await fulfillment(of: [started], timeout: 3)
    let copy = try XCTUnwrap(store.newAttachmentDraft.items.first?.file.url)
    await store.sendNewChat()
    XCTAssertNil(store.selectedThreadID)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    let closing = store.close()
    XCTAssertFalse(FileManager.default.fileExists(atPath: copy.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: source.path))
    gate.open()
    await closing.value
  }

  func testWorkspaceRestoresSeparateWorkspaceAndThreadDraftsAcrossSwitchesAndRestart()
    async throws
  {
    let fixture = AttachmentFlowFixture()
    let directory = CacheTestDirectory(owner: self)
    let store = fixture.http.workspace(draftsIn: directory)
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    store.newChatDraft = "workspace draft"
    try await attachNotes(to: store)
    store.startNewChat()
    XCTAssertEqual(store.newChatDraft, "workspace draft")
    XCTAssertTrue(store.newAttachmentDraft.hasAttachments)
    let result = await store.createChat()
    let created = try XCTUnwrap(result)
    let conversation = try XCTUnwrap(store.selectedConversation)
    conversation.draft = "Thread draft"
    store.startNewChat()
    XCTAssertEqual(store.newChatDraft, "workspace draft")
    store.selectChat(created.id)
    XCTAssertEqual(store.selectedConversation?.draft, "Thread draft")
    await store.close().value
    let reopened = fixture.http.workspace(draftsIn: directory)
    defer { await reopened.close().value }
    await reopened.prepareWorkspaceComposer()
    XCTAssertEqual(reopened.newChatDraft, "workspace draft")
    XCTAssertTrue(reopened.newAttachmentDraft.hasAttachments)
    _ = await reopened.createChat()
    XCTAssertEqual(reopened.selectedConversation?.draft, "Thread draft")
    reopened.startNewChat()
    XCTAssertEqual(reopened.newChatDraft, "workspace draft")
    XCTAssertTrue(reopened.newAttachmentDraft.hasAttachments)
    reopened.newComposer.clear()
  }
}

@MainActor
final class NewChatAttachmentTests: XCTestCase {
  func testNewChatCanSendOnlyFilesAndRemoveDraftFilesWithoutDeletingOriginals() async throws {
    let fixture = AttachmentFlowFixture()
    let store = fixture.http.workspace()
    defer { await store.close().value }
    let source = try await attachNotes(to: store)
    let first = try XCTUnwrap(store.newAttachmentDraft.items.first)
    store.newAttachmentDraft.remove(first.id)
    XCTAssertFalse(FileManager.default.fileExists(atPath: first.file.url.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: source.path))
    store.newAttachmentDraft.importFiles([source])
    try await waitForBusinessResult(watching: store.newComposer) {
      !store.newAttachmentDraft.items.isEmpty && store.newAttachmentDraft.isReady
    }
    await store.sendNewChat()
    XCTAssertEqual(
      store.selectedThreadID, try XCTUnwrap(fixture.state.value.withLock { $0.firstThreadID }))
    XCTAssertFalse(store.newAttachmentDraft.hasAttachments)
    XCTAssertFalse(store.selectedConversation?.attachmentDraft.hasAttachments ?? true)
    let messages = try fixture.sentMessages()
    XCTAssertEqual(messages.count, 1)
    XCTAssertFalse(messages.first?.hasTextContent ?? true)
    XCTAssertEqual(messages.first?.userMessage.parts.first?.fileId, AttachmentFlowFixture.fileID)
  }

  func testNewChatPresentsItsFirstMessageBeforeCreationAndDeliversTheSameIdentity() async throws {
    let creating = expectation(description: "Conversation creation is awaiting its response")
    let gate = HTTPResponseGate()
    let fixture = AttachmentFlowFixture(creation: {
      creating.fulfill()
      await gate.wait()
      return true
    })
    let store = fixture.http.workspace()
    defer {
      let closing = store.close()
      gate.open()
      await closing.value
    }
    await store.prepareWorkspaceComposer()
    store.newChatDraft = "\n  Show this message immediately\n\t"
    try await attachNotes(to: store)

    let send = Task { await store.sendNewChat() }
    addTeardownBlock { @MainActor in
      send.cancel()
      gate.open()
      await send.value
    }
    await fulfillment(of: [creating], timeout: 3)
    let firstMessage = try XCTUnwrap(store.newChatSubmission?.message.message)
    XCTAssertEqual(firstMessage.text, "Show this message immediately")
    XCTAssertEqual(firstMessage.copyText, firstMessage.text)
    XCTAssertEqual(firstMessage.attachments.first?.filename, "notes.txt")

    gate.open()
    await send.value
    let delivered = try XCTUnwrap(store.selectedConversation?.messages.first)
    XCTAssertEqual(delivered.id, firstMessage.id)
    XCTAssertEqual(delivered.text, firstMessage.text)
    XCTAssertEqual(delivered.copyText, firstMessage.copyText)
    XCTAssertEqual(delivered.attachments.map(\.id), firstMessage.attachments.map(\.id))
    XCTAssertEqual(delivered.attachments.map(\.filename), firstMessage.attachments.map(\.filename))
    let sent = try fixture.sentMessages()
    XCTAssertEqual(sent.map(\.clientEventId), [firstMessage.id])
    XCTAssertEqual(sent.first?.userMessage.parts.first?.text, firstMessage.text)
    XCTAssertEqual(sent.first?.userMessage.parts.last?.fileId, AttachmentFlowFixture.fileID)
    XCTAssertEqual(store.newChatDraft, "")
  }

  func testFinishingAnEarlierSendKeepsTheNextNewChatsFirstMessageVisible() async throws {
    let sending = expectation(description: "The first conversation's send is held")
    let creating = expectation(description: "The second conversation's creation is held")
    let sendGate = HTTPResponseGate()
    let creationGate = HTTPResponseGate()
    let creationCount = Mutex(0)
    let fixture = AttachmentFlowFixture(
      failSend: true,
      creation: {
        let count = creationCount.withLock {
          $0 += 1
          return $0
        }
        if count == 1 { return true }
        creating.fulfill()
        await creationGate.wait()
        return false
      },
      sending: {
        sending.fulfill()
        await sendGate.wait()
      })
    let store = fixture.http.workspace()
    defer {
      let closing = store.close()
      sendGate.open()
      creationGate.open()
      await closing.value
    }
    await store.prepareWorkspaceComposer()
    // Project creation still admits another chat while its separate message POST is outstanding.
    store.startNewChat(projectID: UUID().uuidString.lowercased())
    store.newChatDraft = "First conversation"
    let first = Task { await store.sendNewChat(sendTransition: ConversationSendTransition()) }
    addTeardownBlock { @MainActor in
      first.cancel()
      sendGate.open()
      creationGate.open()
      await first.value
    }
    await fulfillment(of: [sending], timeout: 3)
    let firstConversation = try XCTUnwrap(store.selectedConversation)

    store.startNewChat()
    store.newChatDraft = "Second conversation"
    let second = Task { await store.sendNewChat() }
    addTeardownBlock { @MainActor in
      second.cancel()
      creationGate.open()
      await second.value
    }
    await fulfillment(of: [creating], timeout: 3)
    let secondMessage = try XCTUnwrap(store.newChatSubmission?.message.message)
    sendGate.open()
    await first.value

    XCTAssertEqual(store.newChatSubmission?.message.message, secondMessage)
    XCTAssertEqual(firstConversation.messages.first?.text, "First conversation")
    XCTAssertTrue(firstConversation.pending.first?.needsRetry == true)
    creationGate.open()
    await second.value
    XCTAssertEqual(store.newChatDraft, "Second conversation")
  }

  func testFailedCreationPreservesTheFirstMessageWhenDefaultDraftLoadsDuringSend() async throws {
    let creating = expectation(description: "First chat creation is pending")
    let gate = HTTPResponseGate()
    let fixture = AttachmentFlowFixture(creation: {
      creating.fulfill()
      await gate.wait()
      return false
    })
    let store = fixture.http.workspace()
    defer {
      let closing = store.close()
      gate.open()
      await closing.value
    }
    store.newChatDraft = "Keep the first message for retry"
    let sending = Task { await store.sendNewChat() }
    addTeardownBlock { @MainActor in
      sending.cancel()
      gate.open()
      await sending.value
    }
    await fulfillment(of: [creating], timeout: 3)
    await store.prepareWorkspaceComposer()
    gate.open()
    await sending.value
    XCTAssertEqual(store.newChatDraft, "Keep the first message for retry")
    XCTAssertNil(store.selectedThreadID)
    XCTAssertNotNil(store.error)
  }

  func testFailedNewChatCreationCannotSendAttachmentsIntoAChatOpenedWhileWaiting() async throws {
    let creating = expectation(description: "New chat creation started")
    let gate = HTTPResponseGate()
    let calls = Mutex(0)
    let fixture = AttachmentFlowFixture(creation: {
      let count = calls.withLock {
        $0 += 1
        return $0
      }
      if count == 1 { return true }
      creating.fulfill()
      await gate.wait()
      return false
    })
    let store = fixture.http.workspace()
    defer {
      let closing = store.close()
      gate.open()
      await closing.value
    }
    await store.createChat()
    store.startNewChat()
    try await attachNotes(to: store)
    let operation = Task { await store.sendNewChat() }
    addTeardownBlock { @MainActor in
      operation.cancel()
      gate.open()
      await operation.value
    }
    await fulfillment(of: [creating], timeout: 3)
    store.selectChat(AttachmentFlowFixture.threadID)
    gate.open()
    await operation.value
    XCTAssertEqual(store.selectedThreadID, AttachmentFlowFixture.threadID)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
    XCTAssertTrue(store.newAttachmentDraft.hasAttachments)
    XCTAssertTrue(store.newAttachmentDraft.isReady)
  }
}

@MainActor
extension XCTestCase {
  @discardableResult
  fileprivate func attachNotes(to store: WorkspaceStore) async throws -> URL {
    let source = try makeFile()
    store.newAttachmentDraft.importFiles([source])
    try await waitForBusinessResult(watching: store.newComposer) {
      store.newAttachmentDraft.hasAttachments && store.newAttachmentDraft.isReady
    }
    return source
  }

  fileprivate func makeFile() throws -> URL {
    try CacheTestDirectory(owner: self).file("notes.txt", contents: Data("notes".utf8))
  }
}
