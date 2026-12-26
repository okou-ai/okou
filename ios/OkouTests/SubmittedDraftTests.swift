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
