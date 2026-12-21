import ChatData
import Foundation
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class ShareChatTests: XCTestCase {
  func testShareRetainsFilesAndSendsOnlyTheEditedSelectionAfterConfirmation() async throws {
    let fixture = ShareChatFixture()
    let selection = try await selectFiles(["first", "second"])
    XCTAssertEqual(
      try selection.files.map { try String(contentsOf: $0.url, encoding: .utf8) },
      ["first", "second"])
    let draft = ShareChatStore(client: fixture.http.client, selection: selection)
    defer { draft.close() }
    draft.edit("  Summarize this file  \n")
    draft.remove(try XCTUnwrap(selection.files.last).id)
    XCTAssertTrue(
      fixture.state.value.withLock {
        $0.preparations.isEmpty && $0.creations.isEmpty && $0.messages.isEmpty
      })

    let sent = await draft.send()
    XCTAssertTrue(sent)
    let result = fixture.state.value.withLock { $0 }
    XCTAssertEqual(result.uploadBytes, [Data("first".utf8)])
    XCTAssertEqual(result.creations.count, 1)
    let message = try XCTUnwrap(result.accepted.first)
    XCTAssertEqual(message.prompt, "Summarize this file")
    XCTAssertEqual(
      message.userMessage.parts.compactMap { $0["fileId"]?.string }, result.preparations.map(\.id))
    XCTAssertEqual(message.threadId, result.creations.first)
  }

  func testCancelledShareCannotUploadOrCreateAChat() async throws {
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
    draft.close()
    let sent = await draft.send()
    XCTAssertFalse(sent)
    XCTAssertTrue(
      fixture.state.value.withLock {
        $0.preparations.isEmpty && $0.creations.isEmpty && $0.messages.isEmpty
      })
  }

  func testRetryReconcilesAnUncertainSendAndKeepsTheOriginalMessageIdentity() async throws {
    for accepted in [false, true] {
      let fixture = ShareChatFixture(failFirstSend: true, acceptBeforeFailure: accepted)
      let draft = ShareChatStore(
        client: fixture.http.client, selection: try await selectFiles(["notes"]))
      defer { draft.close() }
      draft.edit("Send once")
      let first = await draft.send()
      XCTAssertFalse(first)
      // An uncertain message is immutable until its original identity is reconciled.
      draft.edit("A different message")
      let retried = await draft.send()
      XCTAssertTrue(retried)
      let result = fixture.state.value.withLock { $0 }
      XCTAssertGreaterThan(result.historyReads, 0)
      XCTAssertEqual(result.creations.count, 1)
      XCTAssertEqual(result.preparations.count, 1)
      XCTAssertEqual(result.messages.count, accepted ? 1 : 2)
      XCTAssertEqual(Set(result.messages.map(\.clientEventId)).count, 1)
      XCTAssertEqual(Set(result.messages.map(\.chatThreadSortEventId)).count, 1)
      XCTAssertEqual(result.accepted.map(\.prompt), ["Send once"])
    }
  }

  func testRetryRecoversAChatCreatedBeforeItsResponseWasLost() async throws {
    let fixture = ShareChatFixture(failCreationResponse: true)
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
    defer { draft.close() }
    let first = await draft.send()
    XCTAssertFalse(first)
    let retried = await draft.send()
    XCTAssertTrue(retried)
    let result = fixture.state.value.withLock { $0 }
    XCTAssertEqual(result.creations.count, 1)
    XCTAssertEqual(result.accepted.count, 1)
    XCTAssertEqual(result.preparations.count, 1)
  }

  func testClosingDuringUploadPreventsTheFirstMessage() async throws {
    let arrived = expectation(description: "The selected file reaches its signed upload URL")
    let gate = AuthenticationRequestGate()
    await gate.hold()
    let fixture = ShareChatFixture(upload: {
      arrived.fulfill()
      await gate.enter()
    })
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
    let sending = Task { await draft.send() }
    await fulfillment(of: [arrived], timeout: 5)
    draft.close()
    await gate.releaseAll()
    let sent = await sending.value
    XCTAssertFalse(sent)
    XCTAssertTrue(fixture.state.value.withLock { $0.creations.isEmpty && $0.messages.isEmpty })
  }

  func testAnUpdateRequirementBlocksFurtherShareSubmission() async throws {
    let fixture = ShareChatFixture(requiresUpgrade: true)
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
    defer { draft.close() }
    let first = await draft.send()
    let second = await draft.send()
    XCTAssertFalse(first)
    XCTAssertFalse(second)
    XCTAssertFalse(draft.snapshot.canSend)
    XCTAssertTrue(fixture.state.value.withLock { $0.creations.isEmpty && $0.messages.isEmpty })
  }

  private func selectFiles(_ contents: [String]) async throws -> ShareAttachmentSelection {
    let directory = CacheTestDirectory(owner: self)
    let providers = try contents.enumerated().map { index, text in
      let folder = directory.url.appending(path: String(index))
      try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
      let file = folder.appending(path: "notes.txt")
      try Data(text.utf8).write(to: file)
      return try XCTUnwrap(NSItemProvider(contentsOf: file))
    }
    return try await ShareAttachmentSelection.load(providers)
  }
}
