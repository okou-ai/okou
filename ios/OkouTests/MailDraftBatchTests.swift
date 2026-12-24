import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MailDraftBatchParsingTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

  func testMarkdownDoesNotPromoteCodeUntrustedOriginsOrMalformedBatches() async throws {
    let review = try MailDraftMessageReview()
    defer { review.close() }
    review.fixture.state.withLock { $0.batches[Fixture.batchID] = .init(ids: [Fixture.ids[0]]) }
    let origin = review.origin
    let host = try XCTUnwrap(origin.host)
    let relative = Fixture.link()
    let invalid = [
      "https://foreign.invalid" + relative,
      "//foreign.invalid" + relative,
      "https://\(host):444" + relative,
      "http://\(host)" + relative,
      "ftp://\(host)" + relative,
      "https://user:password@\(host)" + relative,
      origin.absoluteString + relative + "#fragment",
      "/mail/drafts/batch",
      Fixture.link(batch: ""),
      Fixture.link(batch: "not-a-uuid"),
      Fixture.link(batch: Fixture.batchID.replacingOccurrences(of: "-", with: "")),
      relative + "&batch=" + Fixture.batchID,
      relative + "&title=Review"
    ]
    for value in invalid {
      XCTAssertNil(ChatMailDraftBatchAction(value: value, webURL: origin), value)
    }
    let fence = String(repeating: "\u{60}", count: 3)
    let rejected = invalid.map { "[Untrusted](\($0))\n\n\($0)" }.joined(separator: "\n\n")
    let source = """
      [Real batch](\(relative))

      `\(origin)\(relative)`

      \(fence)
      \(relative)
      \(origin)\(relative)
      \(fence)

      \(rejected)
      """
    let opened = try await review.open(source)
    XCTAssertEqual(opened.count, 1)
    let batch = try XCTUnwrap(opened.first)
    XCTAssertEqual(batch.readyIDs, [Fixture.ids[0]])
    let readPaths = review.fixture.state.withLock { $0.requests.compactMap { $0.url?.path } }
    XCTAssertEqual(
      readPaths, [Fixture.batchPath(Fixture.batchID), Fixture.batchReviewPath(Fixture.batchID)])
    XCTAssertTrue(review.fixture.batchSendPayloads.isEmpty)
    await batch.send(ids: batch.readyIDs)
    XCTAssertEqual(review.fixture.batchSendPayloads, [[Fixture.ids[0]]])
    XCTAssertTrue(review.fixture.postedIDs.isEmpty)
  }
}

@MainActor
final class MailDraftBatchTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

  func testReviewMakesDraftsReadyForConfirmation() async throws {
    let fixture = Fixture()
    let scope = try setup(fixture)
    await scope.batch.send(ids: Fixture.ids)
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty }, "Unreviewed IDs cannot be sent")
    await scope.batch.load()
    XCTAssertTrue(try scope.graph.get(scope.batch.items).allSatisfy(\.isReady))
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testServerBatchSendQueuesRemainingGmailDraftsAndUpdatesFromRealtimeInvalidation()
    async throws
  {
    let fixture = Fixture()
    let scope = try setup(fixture)
    await scope.batch.load()
    XCTAssertEqual(fixture.batchReviewCount(), 1)
    for id in Fixture.ids {
      XCTAssertEqual(fixture.readCount(id), 0, "Review stream avoids per-draft GETs")
    }

    await scope.batch.send(ids: Fixture.ids)
    XCTAssertEqual(fixture.batchSendPayloads, [Fixture.ids])
    XCTAssertTrue(fixture.postedIDs.isEmpty)
    XCTAssertEqual(
      scope.batch.lastResult, MailDraftBatchResult(succeeded: 2, queued: 2))
    let afterSend = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(afterSend.map { $0.summary?.status }, [.sent, .queued, .queued, .sent])
    XCTAssertTrue(scope.batch.readyIDs.isEmpty)

    // Background cron sends the queued draft; realtime mailDraftChanged updates the card live.
    fixture.state.withLock { $0.drafts[Fixture.ids[1]]?.status = "sent" }
    await scope.registry.refreshMailDrafts(ids: [Fixture.ids[1]])
    let afterRealtime = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(afterRealtime[1].summary?.status, .sent)
    XCTAssertEqual(afterRealtime[2].summary?.status, .queued)
  }

  func testConfirmedBatchRejectionReportsErrorAndKeepsDraftsRetryable() async throws {
    for (status, code) in [
      (400, "BAD_REQUEST"), (401, "UNAUTHORIZED"), (403, "FORBIDDEN"), (426, "IOS_UPDATE_REQUIRED")
    ] {
      let rejected = expectation(description: "HTTP \(status) reached the conversation")
      let fixture = Fixture()
      fixture.state.withLock { $0.batchSendErrorOnce = status }
      let scope = try setup(fixture) { error in
        XCTAssertEqual((error as? APIClientError)?.statusCode, status)
        XCTAssertEqual((error as? APIClientError)?.serverCode, code)
        rejected.fulfill()
      }
      await scope.batch.load()
      await scope.batch.send(ids: Fixture.ids)
      await fulfillment(of: [rejected], timeout: 3)
      XCTAssertFalse(scope.batch.isWorking)
      XCTAssertEqual(fixture.batchSendPayloads, [Fixture.ids])
      XCTAssertEqual(scope.batch.lastResult, MailDraftBatchResult(failed: Fixture.ids.count))
      let items = try scope.graph.get(scope.batch.items)
      XCTAssertTrue(items.allSatisfy { $0.attempt.error != nil && !$0.attempt.requiresReadback })
      XCTAssertEqual(scope.batch.readyIDs, Fixture.ids)
    }
  }

  func testKnownRejectionAllowsExplicitSingleSendOnlyAfterRestoredRead() async throws {
    for status in [401, 403, 404, 426] {
      let fixture = Fixture()
      let id = Fixture.ids[0]
      fixture.state.withLock { $0.drafts[id]?.sendErrorOnce = status }
      let scope = try setup(fixture)
      let single = scope.registry.mailDraft(id)
      await single.load()
      await single.send()
      XCTAssertTrue(single.requiresReadback)
      await single.send()
      XCTAssertEqual(fixture.postedIDs, [id], "A rejection cannot automatically replay Send")
      fixture.state.withLock { $0.drafts[id]?.readStatus = 401 }
      await scope.registry.refreshMailDrafts(ids: [id])
      await single.send()
      XCTAssertTrue(single.requiresReadback, "A failed read cannot authorize another send")
      XCTAssertEqual(fixture.postedIDs, [id])
      fixture.state.withLock { $0.drafts[id]?.readStatus = 200 }
      await scope.registry.refreshMailDrafts(ids: [id])
      let restored = try await single.read()
      XCTAssertEqual(restored?.status, .draft)
      XCTAssertFalse(single.requiresReadback)
      XCTAssertTrue(try XCTUnwrap(try scope.graph.get(scope.batch.items).first).isReady)
      await scope.batch.load()
      XCTAssertEqual(fixture.postedIDs, [id], "Restored reads must not submit a POST")
      await single.send()
      XCTAssertEqual(fixture.postedIDs, [id, id], "Only the new explicit Send may retry")
      let sent = try await single.read()
      XCTAssertEqual(sent?.status, .sent)
      let receipt = try await fixture.http.client.mailDraft(id: id)
      XCTAssertEqual(receipt?.status, .sent)
    }
  }

  func testUnknownBatchSendCannotRetryAfterDraftReadbackOrReentryThroughSingleOrBatch()
    async throws
  {
    for lostReceipt in [true, false] {
      let fixture = Fixture()
      fixture.state.withLock {
        $0.dropBatchSendResponseOnce = lostReceipt
        $0.drafts[Fixture.ids[0]]?.batchSendOutcomeOnce = lostReceipt ? nil : "sending"
      }
      let scope = try setup(fixture)
      await scope.batch.load()
      await scope.batch.send(ids: [Fixture.ids[0]])
      XCTAssertEqual(fixture.batchSendPayloads, [[Fixture.ids[0]]])
      XCTAssertEqual(scope.batch.lastResult, MailDraftBatchResult(awaitingConfirmation: 1))
      let initial = try XCTUnwrap(try scope.graph.get(scope.batch.items).first)
      if lostReceipt {
        XCTAssertNotNil(initial.attempt.error)
      } else {
        XCTAssertEqual(initial.summary?.status, .sending)
      }
      fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.status = "draft" }
      await scope.registry.refreshMailDrafts(ids: [Fixture.ids[0]])
      let single = scope.registry.mailDraft(Fixture.ids[0])
      let readback = try await single.read()
      XCTAssertEqual(readback?.status, .draft)
      XCTAssertFalse(try XCTUnwrap(try scope.graph.get(scope.batch.items).first).isReady)
      XCTAssertTrue(single.requiresReadback)
      scope.registry.deactivate()
      scope.registry.activate()
      await scope.batch.load()
      await scope.batch.send(ids: [Fixture.ids[0]])
      await single.send()
      XCTAssertTrue(single.requiresReadback)
      XCTAssertEqual(
        fixture.batchSendPayloads, [[Fixture.ids[0]]],
        "A GET reporting draft cannot prove a non-send")
      XCTAssertTrue(fixture.postedIDs.isEmpty)
    }
  }

  func testRetiringRegistryCancelsInFlightBatchSendAndBlocksFurtherWork() async throws {
    for closes in [false, true] {
      let began = expectation(description: "Batch send request began")
      let cancelled = expectation(description: "Retirement cancelled in-flight batch HTTP write")
      let gate = HTTPResponseGate()
      let fixture = Fixture { request, _ in
        if request.httpMethod == "POST", request.url?.path == Fixture.batchSendPath {
          await gate.wait(started: began, cancelled: cancelled)
        }
      }
      let scope = try setup(fixture)
      await scope.batch.load()
      let operation = Task { await scope.batch.send(ids: Fixture.ids) }
      cleanUp(operation, in: scope, gates: [gate])
      await fulfillment(of: [began], timeout: 3)
      if closes { scope.registry.close() } else { scope.registry.deactivate() }
      await fulfillment(of: [cancelled], timeout: 3)
      gate.open()
      await operation.value
      let retiredCount = fixture.state.withLock { $0.requests.count }
      await scope.batch.load()
      await scope.batch.send(ids: Fixture.ids)
      XCTAssertEqual(fixture.state.withLock { $0.requests.count }, retiredCount)
      if !closes {
        scope.registry.activate()
        await scope.batch.load()
        let fresh = try scope.graph.get(scope.batch.items)
        XCTAssertEqual(fresh.map { $0.summary?.status }, [.sent, .queued, .queued, .sent])
      }
      XCTAssertEqual(fixture.batchSendPayloads, [Fixture.ids])
    }
  }

  func testPerIDAdmissionRevokedDuringInitialReadCannotSubmitPOST() async throws {
    let began = expectation(description: "Send is waiting for its initial GET")
    let gate = HTTPResponseGate()
    let fixture = Fixture { request, _ in
      if request.httpMethod == "GET" {
        began.fulfill()
        await gate.wait()
      }
    }
    let scope = try setup(fixture)
    let card = scope.registry.mailDraft(Fixture.ids[0])
    var admitted = true
    let operation = Task { await card.send(admission: { admitted }) }
    cleanUp(operation, in: scope, gates: [gate])
    await fulfillment(of: [began], timeout: 3)
    admitted = false
    gate.open()
    await operation.value
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 1)
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }

  private func setup(
    _ fixture: Fixture, reviewedGmail: Bool = false,
    didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) throws -> Scope {
    let graph = makeTestWorkspaceGraph()
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let switches = SidebarFeatureSwitches(enabled: reviewedGmail ? ["_googleOAuthRemediation"] : [])
    let registry = ApprovalCardRegistry(
      thread: thread(), commands: commands, sync: sync, graph: graph,
      featureSwitches: Computed { _ in .init(switches: switches, revision: 1) },
      didFail: didFail, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    return try Scope(
      graph: graph, registry: registry,
      batch: registry.mailDraftBatch(action, batch: Fixture.batch()))
  }
}

extension MailDraftBatchTests {
  private func cleanUp<Value: Sendable, Failure: Error>(
    _ task: Task<Value, Failure>, in scope: Scope, gates: [HTTPResponseGate]
  ) {
    addTeardownBlock { @MainActor in
      scope.registry.close()
      task.cancel()
      for gate in gates { gate.open() }
      _ = await task.result
    }
  }

  private struct Scope {
    let graph: CCState.Store
    let registry: ApprovalCardRegistry
    let batch: MailDraftBatchStore
  }

  private func thread() -> ChatThread {
    ChatThread(
      id: Fixture.threadID, title: "Batch mail review",
      createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
  }
}

extension MailDraftBatchTests {
  private func reviewedScope(_ fixture: Fixture) throws -> Scope {
    try setup(fixture, reviewedGmail: true)
  }

  private func prompt(
    _ card: MailDraftCardStore, requestID: String
  ) async throws -> GmailSendReview {
    try await waitForBusinessResult(watching: card.review, in: card.stateStore) {
      (try? card.stateStore.get(card.review).attempt.gmailReview?.approval.requestID) == requestID
    }
    return try XCTUnwrap(card.stateStore.get(card.review).attempt.gmailReview)
  }

  func testCancelKeepsReviewedDraftAndRequiresFreshConfirmationBeforeSending() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock {
      $0.drafts[id]?.gmailReview = "ready"
      $0.drafts[id]?.gmailAttachmentMetadata = []
    }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let draft = try XCTUnwrap(scope.graph.get(card.review).draft)
    let target = MailSendTarget(id: id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
    var confirmation = GmailDraftConfirmation()
    confirmation.begin(target)
    confirmation.cancel()
    // A late tap from the dismissed confirmation must be harmless.
    await confirmation.send(target, using: card)?.value
    let retained = try await card.read()
    XCTAssertEqual(retained, draft)
    XCTAssertEqual(retained?.gmailAttachmentLabels, [])
    XCTAssertEqual(fixture.readCount(id), 1)
    XCTAssertTrue(fixture.postedIDs.isEmpty)

    confirmation.begin(target)
    let send = try XCTUnwrap(confirmation.send(target, using: card))
    await confirmation.send(target, using: card)?.value
    await send.value
    XCTAssertEqual(try scope.graph.get(card.review).draft?.status, .sent)
    XCTAssertEqual(
      fixture.state.withLock { $0.reviewed }, [.init(messageId: "message-" + id, answer: nil)])
  }

  func testReviewPreservesUnknownAndPartialAttachmentDetails() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock { $0.drafts[id]?.gmailReview = "ready" }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let initial = try XCTUnwrap(scope.graph.get(card.review).draft)
    XCTAssertNil(initial.gmailAttachmentLabels)
    fixture.state.withLock {
      $0.drafts[id]?.gmailAttachmentMetadata = [
        ["filename": "Agenda.pdf"], ["filename": "Agenda.pdf"],
        ["filename": " ", "mimeType": "image/png"], ["id": "only-id"]
      ]
    }
    await card.refresh()
    let current = try XCTUnwrap(scope.graph.get(card.review).draft)
    XCTAssertEqual(
      current.gmailAttachmentLabels,
      ["Agenda.pdf", "Agenda.pdf", "image/png", String(localized: "File details unavailable")])
    XCTAssertEqual(fixture.readCount(id), 2)
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }

  func testDisabledGmailReviewCannotTurnAReviewedConfirmationIntoADirectSend() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock { $0.drafts[id]?.gmailReview = "ready" }
    let scope = try setup(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let draft = try XCTUnwrap(scope.graph.get(card.review).draft)
    let target = MailSendTarget(id: id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
    var confirmation = GmailDraftConfirmation()
    confirmation.begin(target)
    await confirmation.send(target, using: card)?.value
    XCTAssertTrue(fixture.postedIDs.isEmpty)

    let ordinary = scope.registry.mailDraft(Fixture.ids[1])
    await ordinary.load()
    let current = try XCTUnwrap(scope.graph.get(ordinary.review).draft)
    await ordinary.send(
      reviewed: MailSendTarget(
        id: ordinary.id, summary: ChatMailReviewDraft(draft: current), draft: current))
    XCTAssertEqual(try scope.graph.get(ordinary.review).draft?.status, .sent)
    XCTAssertEqual(fixture.postedIDs, [ordinary.id])
    XCTAssertTrue(fixture.state.withLock { $0.reviewed.isEmpty })
  }

  func testReviewedReadThenTrashNeverUsesDirectDeleteOrIncrementsSendCount() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock {
      $0.drafts[id]?.gmailReview = "approval"
      $0.drafts[id]?.approvals = [Fixture.extraIDs[0]]
    }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let initial = try XCTUnwrap(scope.graph.get(card.review).draft)
    let preview = Task { await card.requestRead(initial) }
    cleanUp(preview, in: scope, gates: [])
    let read = try await prompt(card, requestID: Fixture.extraIDs[0])
    card.choose(read.approval.allow, for: read)
    await preview.value
    XCTAssertTrue(try scope.graph.get(card.review).isDiscardable)
    fixture.state.withLock { $0.drafts[id]?.approvals = [Fixture.extraIDs[1]] }
    let discard = Task { await card.discard() }
    cleanUp(discard, in: scope, gates: [])
    let trash = try await prompt(card, requestID: Fixture.extraIDs[1])
    card.choose(trash.approval.allow, for: trash)
    await discard.value
    XCTAssertEqual(try scope.graph.get(card.review).draft?.gmailReview, .trashed)
    XCTAssertEqual(card.sentCount, 0)
    XCTAssertEqual(fixture.postedIDs, [id, id, id, id])
  }

  func testReviewedSendBindsEachAnswerToTheOriginalMessageAndConsumesItOnce() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock { $0.drafts[id]?.approvals = Fixture.extraIDs }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let send = Task { await card.send() }
    cleanUp(send, in: scope, gates: [])
    let first = try await prompt(card, requestID: Fixture.extraIDs[0])
    XCTAssertEqual(first.approval.message, "Send email?")
    XCTAssertEqual(first.approval.persistent.first?.label, "Always allow for this resource")
    card.choose(try XCTUnwrap(first.approval.persistent.first), for: first)
    card.choose(first.approval.deny, for: first)
    let next = try await prompt(card, requestID: Fixture.extraIDs[1])
    card.choose(first.approval.allow, for: first)
    card.choose(next.approval.allow, for: next)
    await send.value
    XCTAssertEqual(try scope.graph.get(card.review).draft?.status, .sent)
    XCTAssertFalse(card.requiresReadback)
    XCTAssertEqual(
      fixture.state.withLock { $0.reviewed },
      [
        .init(messageId: "message-" + id, answer: nil),
        .init(
          messageId: "message-" + id,
          answer: .init(requestId: Fixture.extraIDs[0], choice: "ALLOW_RESOURCE_ALWAYS")),
        .init(
          messageId: "message-" + id,
          answer: .init(requestId: Fixture.extraIDs[1], choice: "ALLOW_ONCE"))
      ])
  }

  func testReviewedBatchDeclineSkipsOneAndOutlookStillUsesDirectSend() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock { $0.drafts[id]?.approvals = [Fixture.extraIDs[0]] }
    let scope = try reviewedScope(fixture)
    await scope.batch.load()
    let send = Task { await scope.batch.send(ids: Fixture.ids) }
    cleanUp(send, in: scope, gates: [])
    let first = try XCTUnwrap(scope.batch.cards.first)
    let challenge = try await prompt(first, requestID: Fixture.extraIDs[0])
    XCTAssertEqual(challenge.batchID, Fixture.batchID)
    XCTAssertEqual(fixture.postedIDs, [id])
    first.choose(challenge.approval.deny, for: challenge)
    await send.value
    XCTAssertTrue(fixture.batchSendPayloads.isEmpty)
    XCTAssertEqual(fixture.postedIDs, [id] + Fixture.ids)
    XCTAssertEqual(fixture.state.withLock { $0.reviewed.count }, 4)
    XCTAssertEqual(scope.batch.readyIDs, [id])
    XCTAssertEqual(scope.batch.lastResult?.skipped, 1)
    XCTAssertEqual(scope.batch.lastResult?.succeeded, 3)
  }

  func testRealtimeCompletionRetiresTheApprovalWithoutPostingAnotherAnswer() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock { $0.drafts[id]?.approvals = [Fixture.extraIDs[0]] }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let send = Task { await card.send() }
    cleanUp(send, in: scope, gates: [])
    let challenge = try await prompt(card, requestID: Fixture.extraIDs[0])
    fixture.state.withLock { $0.drafts[id]?.status = "sent" }
    await scope.registry.refreshMailDrafts(ids: [id])
    await send.value
    card.choose(challenge.approval.allow, for: challenge)
    XCTAssertNil(try scope.graph.get(card.review).attempt.gmailReview)
    XCTAssertEqual(try scope.graph.get(card.review).draft?.status, .sent)
    XCTAssertEqual(fixture.postedIDs, [id])
  }

  func testDismissalStopsRemainingSendsAndRestoresOnlySelection() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[1]
    fixture.state.withLock { $0.drafts[id]?.approvals = [Fixture.extraIDs[0]] }
    let scope = try reviewedScope(fixture)
    await scope.batch.load()
    let send = Task { await scope.batch.send(ids: Fixture.ids) }
    cleanUp(send, in: scope, gates: [])
    let card = scope.batch.cards[1]
    let challenge = try await prompt(card, requestID: Fixture.extraIDs[0])
    scope.batch.dismissReview()
    await send.value
    card.choose(challenge.approval.allow, for: challenge)
    XCTAssertEqual(scope.batch.restoredSelection()?.ids, Set(Fixture.ids.dropFirst()))
    XCTAssertEqual(scope.batch.lastResult?.notStarted, 2)
    XCTAssertEqual(fixture.postedIDs, Array(Fixture.ids.prefix(2)))
    XCTAssertFalse(card.requiresReadback)
    XCTAssertNil(try scope.graph.get(card.review).attempt.gmailReview)
  }

  func testReopeningReviewedBatchKeepsOnlyRemainingReadyChoicesAcrossHeaderRefresh()
    async throws
  {
    let began = expectation(description: "Reopened sheet is checking the batch headers")
    let gate = HTTPResponseGate()
    let fixture = Fixture { request, _ in
      if request.url?.path == Fixture.batchReviewPath(Fixture.batchID) {
        began.fulfill()
        await gate.wait()
      }
    }
    let first = Fixture.ids[0]
    let third = Fixture.ids[2]
    fixture.state.withLock { $0.drafts[first]?.approvals = [Fixture.extraIDs[0]] }
    let scope = try reviewedScope(fixture)
    for id in Fixture.ids { await scope.batch.loadDetails(id: id) }
    let send = Task { await scope.batch.send(ids: [first, third]) }
    cleanUp(send, in: scope, gates: [gate])
    _ = try await prompt(scope.batch.cards[0], requestID: Fixture.extraIDs[0])
    scope.batch.dismissReview()
    await send.value

    var choices = try XCTUnwrap(scope.batch.restoredSelection())
    choices.sync(ready: scope.batch.readyIDs)
    fixture.state.withLock { $0.drafts[first]?.status = "sent" }
    let refresh = Task { await scope.batch.refresh() }
    cleanUp(refresh, in: scope, gates: [gate])
    await fulfillment(of: [began], timeout: 3)
    choices.sync(ready: scope.batch.readyIDs)
    gate.open()
    await refresh.value
    choices.sync(ready: scope.batch.readyIDs)
    XCTAssertEqual(choices.ids, [third])
    XCTAssertEqual(fixture.postedIDs, [first])
    await scope.batch.send(ids: Array(choices.ids))
    XCTAssertEqual(fixture.postedIDs, [first, third])
  }

  func testTimeoutCheckingApprovalDropsQueuedAnswerButUnknownAnswerPostStaysLocked()
    async throws
  {
    let began = expectation(description: "Checking the pending approval after a realtime notice")
    let gate = HTTPResponseGate()
    let fixture = Fixture { request, response in
      if request.httpMethod == "GET", response.status == 409 {
        began.fulfill()
        await gate.wait()
      }
    }
    let id = Fixture.ids[0]
    let requestID = Fixture.extraIDs[0]
    fixture.state.withLock { $0.drafts[id]?.approvals = [requestID, requestID] }
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    let send = Task { await card.send() }
    cleanUp(send, in: scope, gates: [gate])
    let original = try await prompt(card, requestID: requestID)
    fixture.state.withLock { $0.drafts[id]?.readStatus = 409 }
    await scope.registry.refreshMailDrafts(ids: [id])
    await fulfillment(of: [began], timeout: 3)
    card.choose(original.approval.allow, for: original)
    fixture.state.withLock { $0.drafts[id]?.readStatus = 200 }
    gate.open()
    await send.value
    XCTAssertEqual(fixture.postedIDs, [id])
    XCTAssertTrue(try scope.graph.get(card.review).isReady)

    // The server restores the same challenge on an explicit review. Old taps stay retired.
    let retry = Task { await card.send() }
    cleanUp(retry, in: scope, gates: [])
    let restored = try await prompt(card, requestID: requestID)
    fixture.state.withLock { $0.drafts[id]?.dropSendResponseOnce = true }
    card.choose(original.approval.deny, for: original)
    card.choose(restored.approval.allow, for: restored)
    await retry.value
    await card.refresh()
    await card.send()
    XCTAssertTrue(card.requiresReadback)
    XCTAssertEqual(
      fixture.state.withLock { $0.reviewed.map(\.answer) },
      [nil, nil, .init(requestId: requestID, choice: "ALLOW_ONCE")])
  }

  func testChangedVersionStopsBeforePostingAndUnknownWriteCannotBeRepeated() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    let scope = try reviewedScope(fixture)
    let card = scope.registry.mailDraft(id)
    await card.load()
    fixture.state.withLock { $0.drafts[id]?.gmailMessageID = "new-version" }
    await card.send()
    XCTAssertTrue(fixture.postedIDs.isEmpty)
    XCTAssertEqual(try scope.graph.get(card.review).draft?.gmailMessageId, "new-version")
    fixture.state.withLock { $0.drafts[id]?.dropSendResponseOnce = true }
    await card.send()
    await card.refresh()
    await card.send()
    XCTAssertTrue(card.requiresReadback)
    XCTAssertEqual(fixture.postedIDs, [id])
    XCTAssertEqual(fixture.state.withLock { $0.reviewed.first?.messageId }, "new-version")
  }

  func testLeavingTheConversationRetiresBatchPromptAndReleasesOperation() async throws {
    for closes in [false, true] {
      let fixture = Fixture()
      let id = Fixture.ids[0]
      fixture.state.withLock { $0.drafts[id]?.approvals = [Fixture.extraIDs[0]] }
      let scope = try reviewedScope(fixture)
      await scope.batch.load()
      let send = Task { await scope.batch.send(ids: Fixture.ids) }
      cleanUp(send, in: scope, gates: [])
      let card = scope.batch.cards[0]
      let challenge = try await prompt(card, requestID: Fixture.extraIDs[0])
      if closes { scope.registry.close() } else { scope.registry.deactivate() }
      await send.value
      card.choose(challenge.approval.allow, for: challenge)
      XCTAssertFalse(scope.registry.isBusy)
      XCTAssertFalse(scope.batch.isWorking)
      XCTAssertFalse(card.requiresReadback)
      XCTAssertEqual(fixture.postedIDs, [id])
      if !closes {
        scope.registry.activate()
        await scope.batch.load()
        XCTAssertEqual(scope.batch.readyIDs, Fixture.ids)
      }
    }
  }

  func testReviewedRateLimitStopsTheQueueWithoutReadingEveryDraftAgain() async throws {
    let fixture = Fixture()
    let id = Fixture.ids[0]
    fixture.state.withLock {
      $0.drafts[id]?.sendErrorOnce = 409
      $0.drafts[id]?.sendErrorCodeOnce = "MAIL_RATE_LIMITED"
    }
    let scope = try reviewedScope(fixture)
    await scope.batch.load()
    await scope.batch.send(ids: Fixture.ids)
    XCTAssertEqual(scope.batch.lastResult?.notStarted, Fixture.ids.count)
    XCTAssertEqual(fixture.readCount(id), 1)
    XCTAssertEqual(fixture.postedIDs, [id])
    XCTAssertEqual(scope.batch.readyIDs, Fixture.ids)
  }

  func testOutlookOnlySelectionKeepsServerBatchWhenGmailReviewIsEnabled() async throws {
    let fixture = Fixture()
    let scope = try reviewedScope(fixture)
    await scope.batch.load()
    await scope.batch.send(ids: [Fixture.ids[3]])
    XCTAssertEqual(fixture.batchSendPayloads, [[Fixture.ids[3]]])
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }
}
