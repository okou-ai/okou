import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import Observation
import SwiftUI
import Synchronization
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class ChatComposerPasteTests: XCTestCase {
  func testStructuredCopyCutPastePreservesInlineReferencesAndNativeUndo() async throws {
    preserveNativePasteboard(for: self)
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let expected = MentionNavigationFixture.inlineReferenceDraft
    let block = try XCTUnwrap(conversation.composer.editorBlocks.first)
    conversation.composer.editBlock(block.id, document: expected)
    let host = UIHostingController(rootView: MentionComposerHarness(state: conversation.composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let expectedNativeText = "Before \u{fffc} and \u{fffc} after 🌷"
    XCTAssertEqual(input.text, expectedNativeText)

    input.selectedRange = NSRange(location: 0, length: input.text.utf16.count)
    input.copy(nil)
    let data = try XCTUnwrap(
      UIPasteboard.general.data(forPasteboardType: ComposerAttributedDocument.pasteboardType))
    XCTAssertEqual(try JSONDecoder().decode(ChatDraftDocument.self, from: data), expected)
    XCTAssertEqual(
      UIPasteboard.general.string,
      "Before [Archived plan](/chats/\(MentionNavigationFixture.thread(31)))"
        + " and [Project 30](/chats/\(MentionNavigationFixture.thread(30))) after 🌷")
    input.cut(nil)
    try await waitForBusinessResult(watching: conversation.composer) {
      !conversation.composer.hasContent
    }
    try await waitForUndoGroup(in: input, after: "cut")

    // Own external delivery while keeping the exported payload and native paste bridge real.
    let provider = NSItemProvider()
    provider.registerDataRepresentation(
      forTypeIdentifier: ComposerAttributedDocument.pasteboardType, visibility: .all
    ) { completion in
      completion(data, nil)
      return nil
    }
    input.paste(itemProviders: [provider])
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.composer.document == expected
    }
    XCTAssertEqual(input.text, expectedNativeText)
    XCTAssertTrue(input.isFirstResponder)
    try await waitForUndoGroup(in: input, after: "paste")
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: conversation.composer) {
      !conversation.composer.hasContent
    }
    input.undoManager?.redo()
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.composer.document == expected
    }
    XCTAssertEqual(input.text, expectedNativeText)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
  }

  private func waitForUndoGroup(in input: ComposerTextView, after edit: String) async throws {
    try Task.checkCancellation()
    let manager = try XCTUnwrap(input.undoManager)
    let start = ContinuousClock.now
    print("Undo after \(edit) at document change, level=\(manager.groupingLevel)")
    guard manager.groupingLevel > 0 else { return }

    let activities: CFRunLoopActivity = [.beforeWaiting, .exit]
    let turns = CFRunLoopObserverCreateWithHandler(
      kCFAllocatorDefault, activities.rawValue, false, CFIndex.max
    ) { _, _ in
      MainActor.assumeIsolated {
        print(
          "Undo after \(edit) at first turn end +\(start.duration(to: .now)), level=\(manager.groupingLevel)"
        )
      }
    }
    CFRunLoopAddObserver(CFRunLoopGetMain(), turns, .commonModes)
    defer { CFRunLoopObserverInvalidate(turns) }

    // The document can change before UIKit finishes its event. Observe the outermost close
    // directly so a busy main run loop cannot race the layout waiter's deadline.
    let closed = XCTestExpectation(description: "Undo group closed after \(edit)")
    let center = NotificationCenter.default
    let observer = center.addObserver(of: manager, for: .didCloseUndoGroup) { _ in
      print("Undo after \(edit) close +\(start.duration(to: .now)), level=\(manager.groupingLevel)")
      if manager.groupingLevel == 0 { closed.fulfill() }
    }
    defer { center.removeObserver(observer) }
    let result = await XCTWaiter.fulfillment(of: [closed], timeout: executionTimeAllowance)
    try Task.checkCancellation()
    print("Undo after \(edit) resumed +\(start.duration(to: .now)), level=\(manager.groupingLevel)")
    _ = try XCTUnwrap(
      result == .completed && input.undoManager === manager && manager.groupingLevel == 0
        ? true : nil,
      "Undo group after \(edit) returned \(result) at level \(manager.groupingLevel)")
  }

  func testLateProviderCannotEnterReplacementWorkspaceDraft() async throws {
    let fixture = AttachmentFlowFixture()
    let oldWorkspace = fixture.http.workspace()
    let replacement = fixture.http.workspace()
    defer {
      let closing = oldWorkspace.close()
      await replacement.close().value
      await closing.value
    }
    let file = try makeImage()
    let started = expectation(description: "Image provider started")
    addTeardownBlock { try FileManager.default.removeItem(at: file) }
    let cancelled = expectation(description: "The closed workspace cancelled the image load")
    let completed = expectation(
      description: "The cancelled provider still returned its late result")
    let delivery = DelayedProviderTasks(owner: self)
    let provider = NSItemProvider()
    provider.registerFileRepresentation(
      forTypeIdentifier: UTType.png.identifier, fileOptions: [], visibility: .all
    ) { callback in
      started.fulfill()
      return delivery.hold(
        onCancel: { cancelled.fulfill() },
        {
          callback(file, false, nil)
          completed.fulfill()
        })
    }
    oldWorkspace.newAttachmentDraft.importPastedImages([provider])
    await fulfillment(of: [started], timeout: 3)
    XCTAssertFalse(oldWorkspace.newAttachmentDraft.isReady)
    let closing = oldWorkspace.close()
    await fulfillment(of: [cancelled], timeout: 3)
    delivery.release()
    await fulfillment(of: [completed], timeout: 3)
    await closing.value
    XCTAssertFalse(replacement.newAttachmentDraft.hasAttachments)
    XCTAssertFalse(oldWorkspace.newAttachmentDraft.hasAttachments)
    XCTAssertTrue(fixture.state.value.withLock { $0.preparations.isEmpty })
  }

  func testRetiredNativeEditorCannotChangeAClearedDraftBeforeDismantling() async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    conversation.draft = "Old draft"
    let host = UIHostingController(rootView: pasteComposer(conversation))
    let window = try await mount(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(textView(in: host.view))
    try await focusMentionInput(input)
    conversation.composer.clear()
    input.insertText("stale callback")
    XCTAssertEqual(conversation.draft, "")
    XCTAssertTrue(input.text.contains("stale callback"))
    try await eventually(
      message:
        "Replacement: same=\(self.textView(in: host.view) === input), focused=\(self.textView(in: host.view)?.isFirstResponder == true), text=\(self.textView(in: host.view)?.text ?? "<missing>"), key=\(window.isKeyWindow)"
    ) {
      guard let replacement = self.textView(in: host.view) else { return false }
      return replacement !== input && !replacement.isFirstResponder && replacement.text.isEmpty
    }
    XCTAssertFalse(conversation.composer.hasContent)
    XCTAssertTrue(fixture.state.value.withLock { $0.messages.isEmpty })
  }

  private func mount<V: View>(_ host: UIHostingController<V>) async throws -> UIWindow {
    try await mountNativeHost(host) { window in
      self.textView(in: host.view)?.window === window
    }
  }

  private func imageData() -> Data {
    UIGraphicsImageRenderer(size: CGSize(width: 80, height: 60)).pngData { context in
      UIColor.systemTeal.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 80, height: 60))
    }
  }

  private func makeImage() throws -> URL {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(
      "Screenshot-\(UUID()).png")
    try imageData().write(to: file)
    return file
  }

  private func textView(in view: UIView) -> ComposerTextView? {
    if let input = view as? ComposerTextView { return input }
    return view.subviews.lazy.compactMap { self.textView(in: $0) }.first
  }
}

/// A conversation composer under the session Store that the workspace root provides.
@MainActor private func pasteComposer(_ conversation: ConversationStore) -> some View {
  StoreProvider(conversation.composer.store) {
    ChatComposerView(
      isBusy: false, showsProgress: false, canStop: false, needsUpgrade: false,
      error: nil, attachmentURL: URL(string: "https://app.example.invalid")!,
      draftState: conversation.composer,
      submit: { await conversation.send() }, refresh: nil)
  }
}
