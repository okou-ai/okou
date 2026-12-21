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
  func testSharedNativeComposerKeepsNewlinesAndCommitsMarkedTextBeforeSending() async throws {
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
    print("Share editor stage: selection ready")
    defer { draft.close() }
    let host = UIHostingController(rootView: ShareComposerTestHarness(draft: draft))
    let window = try await mountMentionHost(host)
    print("Share editor stage: mounted")
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    print("Share editor stage: focused")
    let source = CacheTestDirectory(owner: self).url.appending(path: "pasted.png")
    let image = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { context in
      UIColor.systemTeal.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
    }
    try image.write(to: source)
    input.paste(itemProviders: [try XCTUnwrap(NSItemProvider(contentsOf: source))])
    print("Share editor stage: paste started")
    try await waitForBusinessResult(watching: draft.value, in: draft.graph) {
      draft.snapshot.importingCount == 0 && draft.snapshot.files.count == 2
    }
    print("Share editor stage: paste complete")
    let pasted = try XCTUnwrap(draft.snapshot.files.last).file.url
    XCTAssertNotEqual(pasted, source)
    XCTAssertTrue(fixture.state.value.withLock { $0.preparations.isEmpty })
    input.insertText("First\nSecond ")
    input.setMarkedText("研究", selectedRange: NSRange(location: 2, length: 0))
    print("Share editor stage: composition ready")

    let sent = await draft.send()
    print("Share editor stage: send returned")
    XCTAssertTrue(sent)
    XCTAssertEqual(fixture.state.value.withLock { $0.accepted.map(\.prompt) }, ["First\nSecond 研究"])
    XCTAssertEqual(fixture.state.value.withLock { $0.uploadBytes }, [Data("notes".utf8), image])
    draft.close()
    XCTAssertFalse(FileManager.default.fileExists(atPath: pasted.path))
    print("Share editor stage: assertions complete")
  }

  func testSharedSubmissionPreservesInlineReferencesAlongsideSelectedFiles() async throws {
    let fixture = ShareChatFixture()
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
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

  func testRejectedUploadKeepsTheFileNoticeWithoutDuplicatingTheDeliveryError() async throws {
    let fixture = ShareChatFixture(uploadFailureStatus: 403)
    let draft = ShareChatStore(
      client: fixture.http.client, selection: try await selectFiles(["notes"]))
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

/// Exercise the shared native editor and its real draft owner. Full-page gestures and
/// extension presentation are covered on the device, outside the XCTest host window.
@MainActor
private struct ShareComposerTestHarness: View {
  let draft: ShareChatStore
  @State private var isFocused = false

  var body: some View {
    StoreProvider(draft.graph) {
      ChatComposerTextInput(
        text: Binding(get: { draft.snapshot.text }, set: { draft.edit($0) }),
        isFocused: $isFocused,
        acceptsImages: true,
        isCurrent: { draft.snapshot.canEdit },
        pasteImages: draft.importImages,
        editor: draft.editor,
        document: Binding(get: { draft.snapshot.document }, set: { draft.edit($0) }),
        placeholder: "What can I help with?", expanded: true
      )
      .padding()
    }
  }
}
