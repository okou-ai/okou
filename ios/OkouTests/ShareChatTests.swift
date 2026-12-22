import CCStateSwiftUI
import ChatData
import ChatDomain
import Foundation
import SwiftUI
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class ShareChatTests: XCTestCase {
  func testSharedLinkAcceptsTypingOnTheNextLineAndSendsOnceWithoutUploading() async throws {
    let fixture = ShareChatFixture()
    let link = "https://example.invalid/a%20page?lang=zh&part=2#results"
    let provider = NSItemProvider(object: link as NSString)
    provider.registerObject(try XCTUnwrap(URL(string: link)) as NSURL, visibility: .all)
    let caption = NSItemProvider()
    caption.registerDataRepresentation(
      forTypeIdentifier: UTType.plainText.identifier, visibility: .all
    ) { completion in
      completion(Data("Page title".utf8), nil)
      return nil
    }
    let draft = ShareChatStore(
      client: fixture.http.client,
      selection: try await ShareAttachmentSelection.load([caption, provider]),
      allowsSharing: { true })
    defer { draft.close() }
    let window = try await mountShare(draft)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: window).first)
    try await focusMentionInput(input)
    XCTAssertEqual(input.text, link + "\n")
    input.insertText("帮我总结一下")

    let sent = await draft.send()
    XCTAssertTrue(sent)
    let result = fixture.state.value.withLock { $0 }
    let expected = link + "\n帮我总结一下"
    XCTAssertEqual(result.creations.count, 1)
    XCTAssertEqual(result.messages.map(\.prompt), [expected])
    XCTAssertEqual(
      result.accepted.first?.userMessage.parts,
      [
        .object(["type": .string("text"), "text": .string(expected)])
      ])
    XCTAssertTrue(result.preparations.isEmpty && result.uploadBytes.isEmpty)
  }

  func testLinkAloneCanBeSentWithoutTheEditingNewline() async throws {
    let fixture = ShareChatFixture()
    let link = try XCTUnwrap(URL(string: "http://example.invalid/article"))
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectLink(link),
      allowsSharing: { true })
    defer { draft.close() }
    let sent = await draft.send()
    XCTAssertTrue(sent)
    let result = fixture.state.value.withLock { $0 }
    XCTAssertEqual(result.accepted.map(\.prompt), [link.absoluteString])
    XCTAssertEqual(result.accepted.first?.userMessage.text, link.absoluteString)
    XCTAssertTrue(result.preparations.isEmpty && result.uploadBytes.isEmpty)
  }

  func testRemovingDecliningAndCancellingASharedLinkSendNothing() async throws {
    let fixture = ShareChatFixture()
    let original = try XCTUnwrap(URL(string: "https://example.invalid/private"))
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectLink(original),
      allowsSharing: { false })
    draft.edit("")
    XCTAssertFalse(draft.snapshot.canSend)
    let replacement = "https://example.invalid/edited"
    draft.edit(replacement)
    let declined = await draft.send()
    XCTAssertFalse(declined)
    XCTAssertEqual(draft.snapshot.text, replacement)
    draft.close()
    XCTAssertTrue(
      fixture.state.value.withLock {
        $0.preparations.isEmpty && $0.uploadBytes.isEmpty
          && $0.creations.isEmpty && $0.messages.isEmpty
      })
  }

  func testRejectsNonWebLinksEmbeddedCredentialsAndMultipleLinks() async throws {
    for value in ["okou://chats/new", "https://name@example.invalid/article"] {
      let url = try XCTUnwrap(URL(string: value))
      do {
        _ = try await selectLink(url)
        XCTFail("Unexpectedly accepted a non-web or credential-bearing URL")
      } catch ShareAttachmentSelection.SelectionError.unsupported {}
    }
    let first = try XCTUnwrap(URL(string: "https://example.invalid/one"))
    let second = try XCTUnwrap(URL(string: "https://example.invalid/two"))
    do {
      _ = try await ShareAttachmentSelection.load([
        NSItemProvider(object: first as NSURL), NSItemProvider(object: second as NSURL)
      ])
      XCTFail("Unexpectedly accepted two links")
    } catch ShareAttachmentSelection.SelectionError.unsupported {}
  }

  func testDecliningAISharingKeepsTheDraftAndSendsNothingUntilAllowed() async throws {
    let fixture = ShareChatFixture()
    var allowed = false
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["private notes"]),
      allowsSharing: { allowed })
    defer { draft.close() }
    draft.edit("Keep my draft")

    let declined = await draft.send()
    XCTAssertFalse(declined)
    XCTAssertEqual(draft.snapshot.text, "Keep my draft")
    let file = try XCTUnwrap(draft.snapshot.files.first).file
    XCTAssertEqual(try Data(contentsOf: file.url), Data("private notes".utf8))
    XCTAssertTrue(
      fixture.state.value.withLock {
        $0.preparations.isEmpty && $0.uploadBytes.isEmpty
          && $0.creations.isEmpty && $0.messages.isEmpty
      })

    allowed = true
    let sent = await draft.send()
    XCTAssertTrue(sent)
    let result = fixture.state.value.withLock { $0 }
    XCTAssertEqual(result.uploadBytes, [Data("private notes".utf8)])
    XCTAssertEqual(result.creations.count, 1)
    XCTAssertEqual(result.accepted.map(\.prompt), ["Keep my draft"])
  }

  func testClosingDuringAISharingConfirmationPreventsSubmissionAfterAllow() async throws {
    let arrived = expectation(description: "The share is waiting for AI data-sharing permission")
    let gate = AuthenticationRequestGate()
    await gate.hold()
    addTeardownBlock { await gate.releaseAll() }
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["private notes"]),
      allowsSharing: {
        arrived.fulfill()
        await gate.enter()
        return true
      })
    defer { draft.close() }

    let sending = Task { await draft.send() }
    await fulfillment(of: [arrived], timeout: 5)
    let duplicate = await draft.send()
    XCTAssertFalse(duplicate)
    draft.close()
    await gate.releaseAll()
    let sent = await sending.value
    XCTAssertFalse(sent)
    XCTAssertTrue(
      fixture.state.value.withLock {
        $0.preparations.isEmpty && $0.uploadBytes.isEmpty
          && $0.creations.isEmpty && $0.messages.isEmpty
      })
  }

  func testSharedNativeComposerKeepsNewlinesAndCommitsMarkedTextBeforeSending() async throws {
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
    defer { draft.close() }
    let window = try await mountShare(draft)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: window).first)
    try await focusMentionInput(input)
    let directory = CacheTestDirectory(owner: self)
    try FileManager.default.createDirectory(at: directory.url, withIntermediateDirectories: true)
    let source = directory.url.appending(path: "pasted.png")
    let image = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { context in
      UIColor.systemTeal.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
    }
    try image.write(to: source)
    input.paste(itemProviders: [try XCTUnwrap(NSItemProvider(contentsOf: source))])
    try await waitForBusinessResult(watching: draft.value, in: draft.graph) {
      draft.snapshot.importingCount == 0 && draft.snapshot.files.count == 2
    }
    let pasted = try XCTUnwrap(draft.snapshot.files.last).file.url
    XCTAssertNotEqual(pasted, source)
    XCTAssertTrue(fixture.state.value.withLock { $0.preparations.isEmpty })
    XCTAssertTrue(input.isFirstResponder)
    input.insertText("First\nSecond ")
    input.setMarkedText("研究", selectedRange: NSRange(location: 2, length: 0))
    XCTAssertNotNil(input.markedTextRange)

    let sent = await draft.send()
    XCTAssertTrue(sent)
    XCTAssertEqual(fixture.state.value.withLock { $0.accepted.map(\.prompt) }, ["First\nSecond 研究"])
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadBytes }, [Data("notes".utf8), image])
    draft.close()
    XCTAssertFalse(FileManager.default.fileExists(atPath: pasted.path))
  }

  func testSharedSubmissionPreservesInlineReferencesAlongsideSelectedFiles() async throws {
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
    defer { draft.close() }
    let reference = MentionNavigationFixture.inlineReferenceDraft
    draft.edit(reference)

    let sent = await draft.send()
    XCTAssertTrue(sent)
    let result = fixture.state.value.withLock { $0 }
    let document = try XCTUnwrap(result.accepted.first).userMessage
    XCTAssertEqual(Array(document.parts.dropLast()), reference.parts)
    XCTAssertEqual(document.parts.last?["fileId"]?.string, result.preparations.first?.id)
  }

  func testShareRetainsFilesAndSendsOnlyTheEditedSelectionAfterConfirmation() async throws {
    let fixture = ShareChatFixture()
    let selection = try await selectFiles(["first", "second"])
    XCTAssertEqual(
      try selection.files.map { try String(contentsOf: $0.url, encoding: .utf8) },
      ["first", "second"])
    let draft = ShareChatStore(
      client: fixture.http.client, selection: selection, allowsSharing: { true })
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
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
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
        client: fixture.http.client, selection: try await selectFiles(["notes"]),
        allowsSharing: { true })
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
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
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
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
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
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
    defer { draft.close() }
    let first = await draft.send()
    let second = await draft.send()
    XCTAssertFalse(first)
    XCTAssertFalse(second)
    XCTAssertFalse(draft.snapshot.canSend)
    XCTAssertTrue(fixture.state.value.withLock { $0.creations.isEmpty && $0.messages.isEmpty })
  }

  func testRejectedUploadKeepsTheFileNoticeWithoutDuplicatingTheDeliveryError() async throws {
    let fixture = ShareChatFixture(uploadFailureStatus: 403)
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]),
      allowsSharing: { true })
    defer { draft.close() }
    let sent = await draft.send()
    XCTAssertFalse(sent)
    let current = draft.snapshot
    let file = try XCTUnwrap(current.files.first)
    guard case .failed(let message) = file.state else { return XCTFail("Missing upload failure") }
    XCTAssertFalse(message.isEmpty)
    XCTAssertNil(current.error)
    XCTAssertFalse(current.canSend)
    XCTAssertTrue(fixture.state.value.withLock { $0.creations.isEmpty && $0.messages.isEmpty })
  }

  private func mountShare(_ draft: ShareChatStore) async throws -> UIWindow {
    let host = UIHostingController(
      rootView: StoreProvider(draft.graph) {
        ShareChatView(draft: draft, cancel: {}, finish: {})
          .transaction {
            $0.animation = nil
            $0.disablesAnimations = true
          }
      })
    return try await mountMentionHost(host)
  }

  private func selectLink(_ url: URL) async throws -> ShareAttachmentSelection {
    try await ShareAttachmentSelection.load([NSItemProvider(object: url as NSURL)])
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
