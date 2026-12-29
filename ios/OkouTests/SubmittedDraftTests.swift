import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class SubmittedDraftTests: XCTestCase {
  private func storage(_ fixture: AttachmentFlowFixture) -> ChatDraftStorage {
    ChatDraftStorage(
      scope: fixture.http.memberScope, directory: CacheTestDirectory(owner: self).url)
  }

  func testRetryOrHistoryConsumesOnlyTheSubmittedDraftAfterRestart() async throws {
    for accepted in [false, true] {
      let fixture = AttachmentFlowFixture(failSend: true, acceptBeforeFailure: accepted)
      let saved = try liveDraft("First", revision: 1)
      fixture.state.value.withLock { $0.draft = saved }
      let storage = storage(fixture)
      let chat = fixture.conversation(storage: storage)
      await chat.composer.synchronize()
      XCTAssertEqual(chat.draft, "First")
      chat.draft = "First message"
      await chat.send()
      let pending = try XCTUnwrap(chat.pending.first)
      XCTAssertTrue(pending.needsRetry)
      await chat.composer.synchronize()
      XCTAssertEqual(chat.draft, "")
      XCTAssertEqual(fixture.state.value.withLock { $0.draft }, saved)
      chat.close()

      let reopened = fixture.conversation(storage: storage)
      defer { reopened.close() }
      await reopened.composer.synchronize()
      XCTAssertEqual(reopened.draft, "")
      XCTAssertEqual(reopened.pending.first?.message.copyText, "First message")
      if accepted {
        await reopened.refresh()
      } else {
        await reopened.retry(try XCTUnwrap(reopened.pending.first))
      }
      await reopened.composer.synchronize()
      XCTAssertTrue(reopened.pending.isEmpty)
      XCTAssertEqual(reopened.draft, "")
      XCTAssertEqual(reopened.messages.filter { $0.id == pending.id }.count, 1)
      XCTAssertEqual(
        try fixture.sentMessages().map(\.clientEventId),
        Array(repeating: pending.id, count: accepted ? 1 : 2))
      XCTAssertEqual(fixture.state.value.withLock { $0.draftReceipts }, [try XCTUnwrap(saved.sync)])
      XCTAssertNil(fixture.state.value.withLock { $0.draft.draftUserMessage })
    }
  }

  func testRetryOfAnOlderPendingMessageKeepsExplicitBrowserFields() async throws {
    let fixture = AttachmentFlowFixture()
    let disk = storage(fixture)
    let id = storeEventID(1)
    let saved = """
      [{"id":"\(id)","text":"visit","createdAt":800000000,"attachments":[],
      "document":{"version":1,"parts":[{"type":"text","text":"visit"}]},
      "computerAccess":{"cloudBrowserEnabled":false},"needsRetry":true}]
      """
    try disk.save(
      JSONDecoder().decode(MessageJSON.self, from: Data(saved.utf8)),
      key: ChatDraftTarget.thread(AttachmentFlowFixture.threadID).pendingKey)
    let chat = fixture.conversation(storage: disk)
    defer { chat.close() }
    await chat.retry(try XCTUnwrap(chat.pending.first))
    let event = try XCTUnwrap(fixture.sentEvents().first)
    XCTAssertEqual(event["clientEventId"], .string(id))
    XCTAssertEqual(event["cloudBrowserEnabled"], .bool(false))
    XCTAssertEqual(event["computerUseHostId"], .null)
    XCTAssertTrue(chat.pending.isEmpty)
    XCTAssertEqual(chat.messages.map(\.id), [id])
  }

  func testIdenticalNewLocalOrRemoteDraftSurvivesRetry() async throws {
    for local in [false, true] {
      let fixture = AttachmentFlowFixture(failSend: true)
      let saved = try liveDraft("Repeat", revision: 1)
      fixture.state.value.withLock { $0.draft = saved }
      let storage = storage(fixture)
      let chat = fixture.conversation(storage: storage)
      await chat.composer.synchronize()
      await chat.send()
      if local {
        chat.draft = "Repeat"
      } else {
        let web = try liveDraft("Repeat", revision: 2, marker: "b")
        fixture.state.value.withLock { $0.draft = web }
      }
      await chat.composer.synchronize()
      XCTAssertEqual(chat.draft, "Repeat")
      chat.close()

      let reopened = fixture.conversation(storage: storage)
      defer { reopened.close() }
      XCTAssertEqual(reopened.draft, "Repeat")
      await reopened.retry(try XCTUnwrap(reopened.pending.first))
      await reopened.composer.synchronize()
      XCTAssertTrue(reopened.pending.isEmpty)
      XCTAssertEqual(reopened.draft, "Repeat")
      XCTAssertEqual(fixture.state.value.withLock { $0.draft.draftUserMessage?.text }, "Repeat")
      XCTAssertTrue(fixture.state.value.withLock { $0.draftReceipts.isEmpty })
    }
  }

  func testUnsentFollowUpJoinsTheWebDraftAfterRestartAndSurvivesRetry() async throws {
    let fixture = AttachmentFlowFixture(failSend: true)
    let disk = storage(fixture)
    let original = try liveDraft("Submit PR, verify on device", revision: 1)
    fixture.state.value.withLock { $0.draft = original }
    let chat = fixture.conversation(storage: disk)
    await chat.composer.synchronize()
    await chat.send()
    chat.draft = "verify on device"
    chat.close()

    let web = try liveDraft("Submit PR", revision: 2, marker: "b")
    fixture.state.value.withLock { $0.draft = web }
    let reopened = fixture.conversation(storage: disk)
    defer { reopened.close() }
    let pending = try XCTUnwrap(reopened.pending.first)
    XCTAssertTrue(pending.needsRetry)
    XCTAssertEqual(reopened.draft, "verify on device")
    await reopened.composer.synchronize()
    let combined = "Submit PR\n\nverify on device"
    XCTAssertEqual(reopened.draft, combined)
    let saved = fixture.state.value.withLock { $0.draft }
    XCTAssertEqual(saved.draftUserMessage?.text, combined)
    XCTAssertEqual(fixture.state.value.withLock { $0.edits }, [try XCTUnwrap(web.sync)])

    await reopened.retry(pending)
    await reopened.composer.synchronize()
    XCTAssertTrue(reopened.pending.isEmpty)
    XCTAssertEqual(try fixture.sentMessages().map(\.clientEventId), [pending.id, pending.id])
    XCTAssertEqual(reopened.messages.filter { $0.id == pending.id }.count, 1)
    XCTAssertEqual(reopened.draft, combined)
    XCTAssertEqual(fixture.state.value.withLock { $0.draft }, saved)
  }

  func testWebEditDuringReplacementKeepsTheLatestLocalInput() async throws {
    let saving = DraftRequest(expectation(description: "Independent draft save"))
    defer { saving.release() }
    let fixture = AttachmentFlowFixture(failSend: true, draftCommit: { await saving.intercept() })
    let original = try liveDraft("ABC", revision: 1)
    fixture.state.value.withLock { $0.draft = original }
    let chat = fixture.conversation(storage: storage(fixture))
    defer { chat.close() }
    await chat.composer.synchronize()
    await chat.send()
    chat.draft = "C"
    chat.composer.requestSync()
    await fulfillment(of: [saving.sent], timeout: 3)
    let web = try liveDraft("B", revision: 2, marker: "b")
    fixture.state.value.withLock { $0.draft = web }
    chat.draft = "C revised"
    saving.release()
    await chat.composer.synchronize()

    XCTAssertEqual(fixture.state.value.withLock { $0.replacements }, [try XCTUnwrap(original.sync)])
    XCTAssertEqual(fixture.state.value.withLock { $0.edits }, [try XCTUnwrap(web.sync)])
    XCTAssertEqual(chat.draft, "B\n\nC revised")
    XCTAssertEqual(fixture.state.value.withLock { $0.draft.draftUserMessage?.text }, chat.draft)
    XCTAssertTrue(chat.composer.canSend)
  }

  func testOnlyTheFirstFollowUpReplacesTheUnchangedSubmittedVersion() async throws {
    let fixture = AttachmentFlowFixture(failSend: true)
    let original = try liveDraft("ABC", revision: 1)
    fixture.state.value.withLock { $0.draft = original }
    let chat = fixture.conversation(storage: storage(fixture))
    defer { chat.close() }
    await chat.composer.synchronize()
    await chat.send()
    chat.draft = "C"
    await chat.composer.synchronize()
    XCTAssertEqual(fixture.state.value.withLock { $0.draft.draftUserMessage?.text }, "C")
    chat.draft = "Continue"
    await chat.composer.synchronize()
    let saved = fixture.state.value.withLock { $0.draft }
    XCTAssertEqual(saved.draftUserMessage?.text, "Continue")
    XCTAssertEqual(saved.sync?.epoch, original.sync?.epoch)
    XCTAssertEqual(fixture.state.value.withLock { $0.replacements }, [try XCTUnwrap(original.sync)])
  }

  func testFollowUpPreservesWebFilesAndQuoteNotesWhenADelayedClearLoses() async throws {
    let clearing = DraftRequest(expectation(description: "Submitted draft clear"))
    defer { clearing.release() }
    let fixture = AttachmentFlowFixture(draftCommit: { await clearing.intercept() })
    let original = try liveDraft("First", revision: 1)
    fixture.state.value.withLock { $0.draft = original }
    let chat = fixture.conversation(storage: storage(fixture))
    defer { chat.close() }
    await chat.composer.synchronize()
    await chat.send()
    await fulfillment(of: [clearing.sent], timeout: 3)
    chat.draft = "Local note"
    let id = AttachmentFlowFixture.fileID
    let file = ChatAttachment(id: id, filename: "notes.txt", contentType: "text/plain", size: 5)
    let quote = MessageJSON.object([
      "type": .string("feedback"), "quote": .string("Plan"), "eventId": .string(storeEventID(4)),
      "range": .object(["start": .number(0), "end": .number(4)]),
      "note": .array([.object(["type": .string("text"), "text": .string("Keep this")])])
    ])
    let reference = MessageJSON.object([
      "type": .string("file"), "fileId": .string(id), "filenameSnapshot": .string(file.filename),
      "contentType": .string(file.contentType)
    ])
    var web = try liveDraft("Web", revision: 2, marker: "b")
    web.draftUserMessage?.parts.append(contentsOf: [quote, reference])
    web.draftAttachments = [.init(attachment: file, url: "artifact://\(id)")]
    fixture.state.value.withLock { $0.draft = web }
    clearing.release()
    await chat.composer.synchronize()
    try await waitForBusinessResult(watching: chat.composer) { chat.composer.canSend }
    let saved = fixture.state.value.withLock { $0.draft }
    XCTAssertEqual(saved.draftUserMessage?.text, "Web\n\nLocal note")
    XCTAssertEqual(saved.draftAttachments, web.draftAttachments)
    let document = try XCTUnwrap(saved.draftUserMessage)
    XCTAssertTrue(document.parts.contains(quote))
    XCTAssertTrue(document.parts.contains(reference))
    XCTAssertEqual(chat.composer.editorBlocks.first(where: \.isFeedback)?.content.text, "Keep this")
  }

  func testAnAutosaveAlreadyInFlightIsIncludedInTheReceipt() async throws {
    let saving = DraftRequest(expectation(description: "Autosave"))
    defer { saving.release() }
    let fixture = AttachmentFlowFixture(draftCommit: { await saving.intercept() })
    let initial = try liveDraft("Start", revision: 1)
    fixture.state.value.withLock { $0.draft = initial }
    let chat = fixture.conversation(storage: storage(fixture))
    defer { chat.close() }
    await chat.composer.synchronize()
    chat.draft = "Final"
    chat.composer.requestSync()
    await fulfillment(of: [saving.sent], timeout: 3)
    await chat.send()
    saving.release()
    await chat.composer.synchronize()
    XCTAssertEqual(chat.draft, "")
    XCTAssertEqual(fixture.state.value.withLock { $0.draftReceipts.map(\.revision) }, [2])
    XCTAssertNil(fixture.state.value.withLock { $0.draft.draftUserMessage })
  }

  func testAWebEditRacingTheReceiptIsReadBack() async throws {
    let receipt = DraftRequest(expectation(description: "Submitted draft clear"))
    defer { receipt.release() }
    let fixture = AttachmentFlowFixture(draftCommit: { await receipt.intercept() })
    let saved = try liveDraft("Submitted", revision: 1)
    fixture.state.value.withLock { $0.draft = saved }
    let chat = fixture.conversation(storage: storage(fixture))
    defer { chat.close() }
    await chat.composer.synchronize()
    await chat.send()
    await fulfillment(of: [receipt.sent], timeout: 3)
    let web = try liveDraft("Next draft", revision: 2, marker: "b")
    fixture.state.value.withLock { $0.draft = web }
    receipt.release()
    await chat.composer.synchronize()
    XCTAssertEqual(chat.draft, "Next draft")
    XCTAssertEqual(fixture.state.value.withLock { $0.draft }, web)
    XCTAssertEqual(fixture.state.value.withLock { $0.draftReceipts }, [try XCTUnwrap(saved.sync)])
  }
}
