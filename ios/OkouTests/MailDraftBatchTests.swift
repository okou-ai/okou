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

  func testAbsoluteRelativeLabeledBareBatchesPreserveLegacyLinks() async throws {
    let ids = Array(Fixture.ids.prefix(2))
    let relative = Fixture.link(ids: ids, title: "Review together")
    for (absolute, labeled) in [(true, true), (true, false), (false, true), (false, false)] {
      let review = try MailDraftMessageReview()
      defer { review.close() }
      let origin = review.origin
      let href = absolute ? origin.absoluteString + relative : relative
      let reference = labeled ? "[Review](\(href))" : href
      let source = """
        Before the mail cards.

        \(reference)

        [Legacy draft](\(origin)/mail/drafts/\(Fixture.ids[0]))

        \(origin)/mail/drafts/\(Fixture.ids[1])
        """
      let opened = try await review.open(source)
      let batch = try XCTUnwrap(opened.batches.first)
      XCTAssertEqual(batch.action.title, "Review together")
      XCTAssertEqual(batch.action.url.absoluteString, origin.absoluteString + relative, reference)
      XCTAssertEqual(batch.readyIDs, ids)
      XCTAssertEqual(opened.subjects, ["Email 1", "Email 2"])
      XCTAssertTrue(opened.text.contains("Before the mail cards."))
      XCTAssertEqual(ids.map(review.fixture.readCount), [1, 1])
      await batch.send(ids: batch.readyIDs)
      XCTAssertEqual(Set(review.fixture.postedIDs), Set(ids))
      XCTAssertEqual(review.fixture.postedIDs.count, ids.count)
    }
  }

  func testIdenticalSourcePromotesBatchesOnlyAfterStreamingBecomesDurable() async throws {
    let first = Fixture.ids[0]
    let second = Fixture.ids[1]
    let legacy = Fixture.ids[2]
    func source(_ origin: URL) -> String {
      """
      [First review](\(Fixture.link(ids: [first])))

      \(origin)\(Fixture.link(ids: [second]))

      [Legacy draft](\(origin)/mail/drafts/\(legacy))
      """
    }
    let review = try MailDraftMessageReview()
    defer { review.close() }
    for streaming in [true, false] {
      let window = try await review.present(source(review.origin), streaming: streaming)
      defer { unmount(window) }
      // The legacy draft can demand HTTP in either state.
      try await eventually { review.fixture.readCount(legacy) > 0 }
      if !streaming {
        try await eventually(
          message:
            "Durable review GET counts: \([first, second, legacy].map(review.fixture.readCount))"
        ) {
          review.fixture.readCount(first) > 0 && review.fixture.readCount(second) > 0
        }
      }
      XCTAssertEqual([first, second].map(review.fixture.readCount), streaming ? [0, 0] : [1, 1])
    }
    // SwiftUI can deliver an unmounted card's `onDisappear` after `unmount` returns, and it stops
    // a send on that card's store. Send through an owner that no card has presented.
    let sending = try MailDraftMessageReview()
    defer { sending.close() }
    let opened = try await sending.open(source(sending.origin))
    // Each review can send only its own ready draft, even when both IDs are selected.
    var sentByReview: [[String]] = []
    for batch in opened.batches {
      let before = sending.fixture.postedIDs.count
      await batch.send(ids: [first, second])
      sentByReview.append(Array(sending.fixture.postedIDs.dropFirst(before)))
    }
    XCTAssertEqual(sentByReview, [[first], [second]])
  }

  func testMarkdownDoesNotPromoteCodeUntrustedOriginsOrMalformedBatches() async throws {
    let review = try MailDraftMessageReview()
    defer { review.close() }
    let origin = review.origin
    let host = try XCTUnwrap(origin.host)
    let relative = Fixture.link(ids: [Fixture.ids[0]])
    let invalid = [
      "https://foreign.invalid" + relative,
      "//foreign.invalid" + relative,
      "https://\(host):444" + relative,
      "http://\(host)" + relative,
      "ftp://\(host)" + relative,
      "https://user:password@\(host)" + relative,
      origin.absoluteString + relative + "#fragment",
      "/mail/drafts/batch",
      Fixture.link(ids: []),
      Fixture.link(ids: ["not-a-uuid"]),
      Fixture.link(ids: [Fixture.ids[0].replacingOccurrences(of: "-", with: "")]),
      relative + "&ids=" + Fixture.ids[1],
      Fixture.link(ids: [Fixture.ids[0]], title: "One") + "&title=Two"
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
    let batch = try XCTUnwrap(opened.batches.first)
    XCTAssertEqual(batch.readyIDs, [Fixture.ids[0]])
    let readPaths = review.fixture.state.withLock { $0.requests.compactMap { $0.url?.path } }
    XCTAssertEqual(readPaths, [Fixture.path(Fixture.ids[0])])
    await batch.send(ids: batch.readyIDs)
    XCTAssertEqual(review.fixture.postedIDs, [Fixture.ids[0]])
  }

  func testParserUsesEffectivePortsAndOnlyTrustedHTTPOrigins() throws {
    let relative = Fixture.link(ids: [Fixture.ids[0]])
    for (base, reference) in [
      ("https://app.example.invalid", "https://app.example.invalid:443" + relative),
      ("https://app.example.invalid:443", "https://app.example.invalid" + relative),
      ("http://app.example.invalid", "http://app.example.invalid:80" + relative),
      ("https://app.example.invalid:8443", "https://app.example.invalid:8443" + relative),
      ("https://app.example.invalid:8443", relative)
    ] {
      let action = try XCTUnwrap(
        ChatMailDraftBatchAction(value: reference, webURL: URL(string: base)!))
      XCTAssertEqual(action.ids, [Fixture.ids[0]])
    }
    XCTAssertNil(
      ChatMailDraftBatchAction(
        value: "https://app.example.invalid" + relative,
        webURL: URL(string: "https://app.example.invalid:8443")!))
    XCTAssertNil(
      ChatMailDraftBatchAction(
        value: "ftp://app.example.invalid" + relative,
        webURL: URL(string: "ftp://app.example.invalid")!))
  }

  func testLargeBatchesDeduplicateInOrderAndIdentityIncludesTitle() throws {
    let origin = URL(string: "https://app.example.invalid")!
    let first = Fixture.ids[0]
    let second = Fixture.ids[1]
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: [first.uppercased(), second, first], title: "  Review  "),
        webURL: origin))
    let equivalent = try XCTUnwrap(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: [first, second], title: "Review"), webURL: origin))
    let reordered = try XCTUnwrap(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: [second, first], title: "Review"), webURL: origin))
    let retitled = try XCTUnwrap(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: [first, second], title: "Other review"), webURL: origin))
    XCTAssertEqual(action.ids, [first, second])
    XCTAssertEqual(action.title, "Review")
    XCTAssertEqual(action.identity, equivalent.identity)
    XCTAssertEqual(
      Set([action.identity, equivalent.identity, reordered.identity, retitled.identity]).count, 3)
    let many = (1...90).map { "63010000-0000-4000-8000-" + String(format: "%012x", $0) }
    XCTAssertEqual(
      ChatMailDraftBatchAction(value: Fixture.link(ids: many), webURL: origin)?.ids, many)
    let fragment = "#mailBatchIds=90," + many.joined(separator: ",")
    let large = try XCTUnwrap(
      ChatMailDraftBatchAction(value: "/mail/drafts/batch?title=Review" + fragment, webURL: origin))
    XCTAssertEqual(large.ids, many)
    XCTAssertEqual(large.title, "Review")
    XCTAssertNil(ChatMailDraftBatchAction(value: Fixture.link() + fragment, webURL: origin))
    XCTAssertNil(
      ChatMailDraftBatchAction(value: "/mail/drafts/batch#mailBatchIds=90," + first, webURL: origin)
    )
    XCTAssertNil(
      ChatMailDraftBatchAction(value: large.url.absoluteString + ",invalid", webURL: origin))
    XCTAssertEqual(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: Array(repeating: first, count: 90)), webURL: origin)?.ids,
      [first])
    XCTAssertNil(
      ChatMailDraftBatchAction(value: Fixture.link(ids: [first, ""]), webURL: origin))
    let specialUUIDs = [
      "63010000-0000-1000-8000-0000000000aa", "63010000-0000-8000-b000-0000000000aa",
      "00000000-0000-0000-0000-000000000000", "ffffffff-ffff-ffff-ffff-ffffffffffff"
    ]
    XCTAssertEqual(
      ChatMailDraftBatchAction(value: Fixture.link(ids: specialUUIDs), webURL: origin)?.ids,
      specialUUIDs)
    for invalid in [
      "63010000-0000-0000-8000-0000000000aa", "63010000-0000-9000-8000-0000000000aa",
      "63010000-0000-4000-7000-0000000000aa"
    ] {
      XCTAssertNil(ChatMailDraftBatchAction(value: Fixture.link(ids: [invalid]), webURL: origin))
    }
  }

  func testTitleDefaultsOnlyWhenAbsentAndRejectsMoreThan120UTF16CodeUnits() throws {
    let origin = URL(string: "https://app.example.invalid")!
    let absent = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: origin))
    let explicitDefault = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(title: "Batch email"), webURL: origin))
    XCTAssertEqual(absent.title, "Batch email")
    XCTAssertEqual(absent.identity, explicitDefault.identity)
    XCTAssertEqual(
      ChatMailDraftBatchAction(
        value: Fixture.link() + "&title=First+review%2Bnotes", webURL: origin)?.title,
      "First review+notes")
    for (input, expected) in [("\u{FEFF}Review\u{FEFF}", "Review"), ("\u{85}", "\u{85}")] {
      XCTAssertEqual(
        ChatMailDraftBatchAction(value: Fixture.link(title: input), webURL: origin)?.title,
        expected)
    }
    let boundaryTitles = [
      String(repeating: "a", count: 120), String(repeating: "😀", count: 60),
      String(repeating: "e\u{301}", count: 60)
    ]
    for title in boundaryTitles {
      XCTAssertEqual(title.utf16.count, 120)
      let action = try XCTUnwrap(
        ChatMailDraftBatchAction(value: Fixture.link(title: " \n\(title)\t "), webURL: origin))
      XCTAssertEqual(action.title, title)
    }
    for title in ["", " \n\t ", String(repeating: "a", count: 121)]
      + boundaryTitles.dropFirst().map({ $0 + "a" })
    {
      XCTAssertNil(ChatMailDraftBatchAction(value: Fixture.link(title: title), webURL: origin))
    }
  }
}

@MainActor
final class MailDraftBatchTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

  func testConversationWithoutModelsKeepsBatchOffButLegacySingleDraftReadable() async throws {
    let fixture = Fixture()
    let graph = makeTestWorkspaceGraph()
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let conversation = ConversationStore(
      thread: thread(), sync: sync, commands: commands, graph: graph,
      webURL: fixture.http.baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: fixture.http.baseURL),
      isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {})
    addTeardownBlock { @MainActor in
      conversation.close()
      fixture.http.session.invalidateAndCancel()
    }
    conversation.approvals.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = conversation.approvals.mailDraftBatch(action)
    XCTAssertFalse(try graph.get(conversation.approvals.mailBatchEnabled))
    await batch.load()
    await batch.send(ids: Fixture.ids)
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty })
    let legacy = try await conversation.approvals.mailDraft(Fixture.ids[0]).read()
    XCTAssertEqual(legacy?.status, .draft)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testBatchReadinessAndSendAcceptCcOrBccOnlyButRejectNoRecipients() async throws {
    let fixture = Fixture()
    fixture.state.withLock {
      for id in Fixture.ids.prefix(3) { $0.drafts[id]?.to = [] }
      $0.drafts[Fixture.ids[0]]?.cc = ["cc@example.invalid"]
      $0.drafts[Fixture.ids[1]]?.bcc = ["bcc@example.invalid"]
    }
    let scope = try setup(fixture)
    await scope.batch.load()
    XCTAssertEqual(scope.batch.readyIDs, [Fixture.ids[0], Fixture.ids[1], Fixture.ids[3]])
    await scope.batch.send(ids: Array(Fixture.ids.prefix(3)))
    XCTAssertEqual(Set(fixture.postedIDs), Set(Fixture.ids.prefix(2)))
    XCTAssertEqual(fixture.postedIDs.count, 2)
    for (index, id) in Fixture.ids.prefix(3).enumerated() {
      let result = try await fixture.http.client.mailDraft(id: id)
      XCTAssertEqual(result?.status, index < 2 ? .sent : .draft)
    }
  }

  func testRegistryRechecksConfirmedFeatureAdmissionForLoadAndSend() async throws {
    let fixture = Fixture()
    let scope = try setup(fixture)
    await scope.batch.send(ids: Fixture.ids)
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty }, "Unreviewed IDs cannot be sent")
    try setEnabled(false, in: scope, revision: 2)
    XCTAssertFalse(try scope.graph.get(scope.registry.mailBatchEnabled))
    await scope.batch.load()
    await scope.batch.refresh()
    await scope.batch.refresh(id: Fixture.ids[0])
    await scope.batch.send(ids: Fixture.ids)
    await scope.batch.discard(id: Fixture.ids[0])
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty })
    try setEnabled(true, in: scope, revision: 3)
    await scope.batch.load()
    XCTAssertTrue(try scope.graph.get(scope.registry.mailBatchEnabled))
    XCTAssertTrue(try scope.graph.get(scope.batch.items).allSatisfy(\.isReady))
    try setEnabled(false, in: scope, revision: 4)
    let reviewedRequests = fixture.state.withLock { $0.requests.count }
    await scope.batch.refresh()
    await scope.batch.refresh(id: Fixture.ids[0])
    await scope.batch.send(ids: Fixture.ids)
    await scope.batch.discard(id: Fixture.ids[0])
    await scope.registry.refreshMailDrafts()
    XCTAssertEqual(fixture.state.withLock { $0.requests.count }, reviewedRequests)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testInvalidationsDuringWriteCoalesceReadbackAfterResponseAndNeverReplaySend() async throws {
    let began = expectation(description: "Send response is held")
    let readbackBegan = expectation(description: "Deferred authoritative GET began")
    let writeGate = ModelResponseGate()
    let readGate = ModelResponseGate()
    let responseReturned = Mutex(false)
    let fixture = Fixture { request, _ in
      if request.httpMethod == "POST" {
        began.fulfill()
        await writeGate.wait()
        responseReturned.withLock { $0 = true }
      } else if responseReturned.withLock({ $0 }) {
        readbackBegan.fulfill()
        await readGate.wait()
      }
    }
    let scope = try setup(fixture)
    await scope.batch.load()
    let id = Fixture.ids[0]
    let operation = Task { await scope.batch.send(ids: [id]) }
    cleanUp(operation, in: scope, gates: [writeGate, readGate])
    await fulfillment(of: [began], timeout: 3)
    fixture.state.withLock { $0.drafts[id]?.subject = "Edited while sending" }
    await scope.registry.refreshMailDrafts(ids: [id])
    await scope.registry.refreshMailDrafts(ids: [id])
    XCTAssertEqual(fixture.readCount(id), 2, "Invalidations cannot read ahead of the pending write")
    scope.batch.cancelSending()
    writeGate.open()
    await fulfillment(of: [readbackBegan], timeout: 3)
    readGate.open()
    await operation.value
    let single = try await scope.registry.mailDraft(id).read()
    let item = try XCTUnwrap(try scope.graph.get(scope.batch.items).first)
    XCTAssertEqual(single?.subject, "Edited while sending")
    XCTAssertEqual(single?.status, .sent)
    XCTAssertEqual(item.draft?.subject, single?.subject)
    XCTAssertEqual(fixture.readCount(id), 3, "Both invalidations share one post-write GET")
    XCTAssertEqual(fixture.postedIDs, [id])
  }

  func testAuthorizationOrUpgradeFailureStopsTheRestOfTheConfirmedQueue() async throws {
    for status in [401, 403, 426] {
      let siblingReadsBegan = expectation(description: "Sibling reads began before auth failure")
      siblingReadsBegan.expectedFulfillmentCount = 2
      let firstPosted = expectation(description: "First POST reached the provider")
      let rejected = expectation(description: "HTTP \(status) reached the conversation")
      let rejectionGate = ModelResponseGate()
      let gates = [
        Fixture.path(Fixture.ids[1]): ModelResponseGate(),
        Fixture.path(Fixture.ids[2]): ModelResponseGate()
      ]
      let armed = Mutex(false)
      let fixture = Fixture { request, _ in
        guard armed.withLock({ $0 }) else { return }
        if request.httpMethod == "GET", let path = request.url?.path, let gate = gates[path] {
          siblingReadsBegan.fulfill()
          await gate.wait()
        } else if request.httpMethod == "POST",
          request.url?.path == Fixture.path(Fixture.ids[0]) + "/send"
        {
          firstPosted.fulfill()
          await rejectionGate.wait()
        }
      }
      fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.sendErrorOnce = status }
      let scope = try setup(fixture) { error in
        XCTAssertEqual((error as? APIClientError)?.statusCode, status)
        rejected.fulfill()
      }
      await scope.batch.load()
      armed.withLock { $0 = true }
      let operation = Task { await scope.batch.send(ids: Fixture.ids) }
      cleanUp(operation, in: scope, gates: Array(gates.values) + [rejectionGate])
      await fulfillment(of: [siblingReadsBegan, firstPosted], timeout: 3)
      rejectionGate.open()
      await fulfillment(of: [rejected], timeout: 3)
      armed.withLock { $0 = false }
      for gate in gates.values { gate.open() }
      await operation.value
      XCTAssertFalse(scope.batch.isWorking)
      XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
      XCTAssertEqual(fixture.readCount(Fixture.ids[3]), 1, "Queued items after stop must not start")
      for id in Fixture.ids.dropFirst() {
        let untouched = try await fixture.http.client.mailDraft(id: id)
        XCTAssertEqual(untouched?.status, .draft)
      }
    }
  }

  func testKnownRejectionAllowsExplicitSingleSendOnlyAfterRestoredRead() async throws {
    for status in [401, 403, 404, 426] {
      let fixture = Fixture()
      let id = Fixture.ids[0]
      fixture.state.withLock { $0.drafts[id]?.sendErrorOnce = status }
      let scope = try setup(fixture)
      await scope.batch.load()
      await scope.batch.send(ids: [id])
      let single = scope.registry.mailDraft(id)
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
    }
  }

  func testUnknownSendCannotRetryAfterDraftReadbackOrReentryThroughSingleOrBatch() async throws {
    let failures: [Int?] = [503, 409, nil]
    for status in failures {
      let fixture = Fixture()
      fixture.state.withLock {
        $0.drafts[Fixture.ids[0]]?.sendErrorOnce = status
        $0.drafts[Fixture.ids[0]]?.sendResult = status == nil ? "sending" : "sent"
      }
      let scope = try setup(fixture)
      await scope.batch.load()
      await scope.batch.send(ids: [Fixture.ids[0]])
      XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
      let initial = try XCTUnwrap(try scope.graph.get(scope.batch.items).first)
      if status != nil {
        XCTAssertNotNil(initial.attempt.error)
      } else {
        XCTAssertEqual(initial.draft?.status, .sending)
      }
      fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.status = "draft" }
      await scope.registry.refreshMailDrafts(ids: [Fixture.ids[0]])
      let single = scope.registry.mailDraft(Fixture.ids[0])
      let readback = try await single.read()
      XCTAssertEqual(readback?.status, .draft)
      XCTAssertFalse(try XCTUnwrap(try scope.graph.get(scope.batch.items).first).isReady)
      scope.registry.deactivate()
      scope.registry.activate()
      await scope.batch.load()
      await scope.batch.send(ids: [Fixture.ids[0]])
      await single.send()
      XCTAssertTrue(single.requiresReadback)
      XCTAssertEqual(
        fixture.postedIDs, [Fixture.ids[0]], "A GET reporting draft cannot prove a non-send")
    }
  }

  func testKnown400NeedsFreshConfirmationToRetryOnlyTheFailedDraft() async throws {
    let fixture = Fixture()
    fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.sendErrorOnce = 400 }
    let scope = try setup(fixture)
    let selected = Array(Fixture.ids.prefix(2))
    await scope.batch.load()
    await scope.batch.send(ids: selected)
    XCTAssertEqual(Set(fixture.postedIDs), Set(selected))
    XCTAssertEqual(fixture.postedIDs.count, selected.count)
    // Initial review, fresh pre-send read, then read-only reconciliation of the rejection.
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 3)
    let partial = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(partial[0].draft?.status, .draft)
    XCTAssertNotNil(partial[0].attempt.error)
    XCTAssertTrue(partial[0].isReady)
    XCTAssertEqual(partial[1].draft?.status, .sent)
    await scope.batch.load()
    await scope.registry.refreshMailDrafts(ids: Set(selected))
    XCTAssertEqual(fixture.postedIDs.count, selected.count)
    await scope.batch.send(ids: selected)
    XCTAssertEqual(fixture.postedIDs.count, selected.count + 1)
    XCTAssertEqual(fixture.postedIDs.last, Fixture.ids[0])
    let retried = try await scope.registry.mailDraft(Fixture.ids[0]).read()
    XCTAssertEqual(retried?.status, .sent)
  }

  func testCancellingConfirmedBatchStopsBeforeTheNextDraft() async throws {
    let began = expectation(description: "First 3 concurrent sends are awaiting their responses")
    began.expectedFulfillmentCount = 3
    let gates = Dictionary(
      uniqueKeysWithValues: Fixture.ids.prefix(3).map { id in
        (Fixture.path(id) + "/send", ModelResponseGate())
      })
    let fixture = Fixture { request, _ in
      if request.httpMethod == "POST", let path = request.url?.path, let gate = gates[path] {
        began.fulfill()
        await gate.wait()
      }
    }
    let scope = try setup(fixture)
    await scope.batch.load()
    let operation = Task { await scope.batch.send(ids: Fixture.ids) }
    cleanUp(operation, in: scope, gates: Array(gates.values))
    await fulfillment(of: [began], timeout: 3)
    scope.batch.cancelSending()
    for gate in gates.values { gate.open() }
    await operation.value
    XCTAssertFalse(scope.batch.isWorking)
    XCTAssertEqual(Set(fixture.postedIDs), Set(Fixture.ids.prefix(3)))
    XCTAssertEqual(fixture.postedIDs.count, 3)
    let untouched = try await fixture.http.client.mailDraft(id: Fixture.ids[3])
    XCTAssertEqual(untouched?.status, .draft)
  }

  func testRetiringRegistryCancelsOriginalSendAndCannotResumeTheRemainingBatch() async throws {
    for closes in [false, true] {
      let began = expectation(description: "First 3 provider writes began")
      began.expectedFulfillmentCount = 3
      let cancelled = expectation(description: "Retirement cancelled in-flight HTTP writes")
      cancelled.expectedFulfillmentCount = 3
      let gates = Dictionary(
        uniqueKeysWithValues: Fixture.ids.prefix(3).map { id in
          (Fixture.path(id) + "/send", ModelResponseGate())
        })
      let fixture = Fixture { request, _ in
        if request.httpMethod == "POST", let path = request.url?.path, let gate = gates[path] {
          await withTaskCancellationHandler {
            began.fulfill()
            await gate.wait()
          } onCancel: {
            cancelled.fulfill()
          }
        }
      }
      let scope = try setup(fixture)
      await scope.batch.load()
      let operation = Task { await scope.batch.send(ids: Fixture.ids) }
      cleanUp(operation, in: scope, gates: Array(gates.values))
      await fulfillment(of: [began], timeout: 3)
      if closes { scope.registry.close() } else { scope.registry.deactivate() }
      await fulfillment(of: [cancelled], timeout: 3)
      for gate in gates.values { gate.open() }
      await operation.value
      let retiredCount = fixture.state.withLock { $0.requests.count }
      await scope.batch.load()
      await scope.batch.send(ids: Fixture.ids)
      XCTAssertEqual(fixture.state.withLock { $0.requests.count }, retiredCount)
      if !closes {
        scope.registry.activate()
        await scope.batch.load()
        let fresh = try scope.graph.get(scope.batch.items)
        for index in 0..<3 {
          XCTAssertEqual(fresh[index].draft?.status, .sent)
        }
        XCTAssertEqual(fresh[3].draft?.status, .draft)
      }
      XCTAssertEqual(Set(fixture.postedIDs), Set(Fixture.ids.prefix(3)))
      XCTAssertEqual(fixture.postedIDs.count, 3)
    }
  }

  func testSharedReadbackAndMailNotificationRefreshOnlyRequestedID() async throws {
    let fixture = Fixture()
    let scope = try setup(fixture)
    _ = scope.registry.mailDraft(Fixture.outsideID)
    await scope.registry.refreshMailDrafts()
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty }, "Undemanded cards stay lazy")
    let single = scope.registry.mailDraft(Fixture.ids[0].uppercased())
    let original = try await single.read()
    await scope.batch.load()
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 1)
    XCTAssertEqual(try scope.graph.get(scope.batch.items).first?.draft?.subject, original?.subject)
    let before = fixture.state.withLock { $0.requests.count }
    fixture.state.withLock {
      $0.drafts[Fixture.ids[0]]?.status = "sent"
      $0.drafts[Fixture.ids[0]]?.subject = "Updated in another client"
    }
    let event = try XCTUnwrap(
      ChatInvalidation(notification: "mailDraftChanged:" + Fixture.ids[0].uppercased()))
    guard case .mailDraft(let id) = event else {
      return XCTFail("Expected a scoped mail invalidation")
    }
    XCTAssertEqual(id, Fixture.ids[0])
    await scope.registry.refreshMailDrafts(ids: [id])
    let updated = try await single.read()
    XCTAssertEqual(updated?.status, .sent)
    XCTAssertEqual(updated?.subject, "Updated in another client")
    let item = try XCTUnwrap(try scope.graph.get(scope.batch.items).first)
    XCTAssertEqual(item.draft?.status, updated?.status)
    XCTAssertEqual(item.draft?.subject, updated?.subject)
    XCTAssertFalse(item.isReady)
    let refreshes = fixture.state.withLock { Array($0.requests.dropFirst(before)) }
    XCTAssertEqual(refreshes.map { $0.url?.path }, [Fixture.path(id)])
    XCTAssertTrue(refreshes.allSatisfy { $0.httpMethod == "GET" })
    for suffix in ["", "not-a-uuid", id + ":extra", id.replacingOccurrences(of: "-", with: "")] {
      XCTAssertNil(ChatInvalidation(notification: "mailDraftChanged:" + suffix))
    }
    // A failed original read stays an error; a prior confirmed snapshot cannot authorize Send.
    fixture.state.withLock { $0.drafts[Fixture.ids[1]]?.readStatus = 403 }
    await scope.registry.refreshMailDrafts(ids: [Fixture.ids[1]])
    do {
      _ = try await scope.registry.mailDraft(Fixture.ids[1]).read()
      XCTFail("The original read Task must retain the HTTP failure")
    } catch {
      XCTAssertEqual((error as? APIClientError)?.statusCode, 403)
    }
    XCTAssertFalse(try scope.graph.get(scope.batch.items)[1].isReady)
    await scope.batch.send(ids: [Fixture.ids[1]])
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }

  func testMailEventReplacesCapturedGETAndOriginalWaiterChasesNewerServerResult() async throws {
    let began = expectation(description: "Original GET captured an old draft")
    let newerBegan = expectation(description: "The event started a newer authoritative GET")
    let gate = ModelResponseGate()
    let reads = Mutex(0)
    let fixture = Fixture { request, _ in
      if request.url?.path == Fixture.path(Fixture.ids[0]), request.httpMethod == "GET" {
        let first = reads.withLock { value in
          value += 1
          return value == 1
        }
        if first {
          began.fulfill()
          await gate.wait()
        } else {
          newerBegan.fulfill()
        }
      }
    }
    let scope = try setup(fixture)
    let original = Task { try await scope.registry.mailDraft(Fixture.ids[0]).read() }
    cleanUp(original, in: scope, gates: [gate])
    await fulfillment(of: [began], timeout: 3)
    fixture.state.withLock {
      $0.drafts[Fixture.ids[0]]?.status = "sent"
      $0.drafts[Fixture.ids[0]]?.subject = "Newest server edit"
    }
    let invalidation = Task { await scope.registry.refreshMailDrafts(ids: [Fixture.ids[0]]) }
    cleanUp(invalidation, in: scope, gates: [gate])
    await fulfillment(of: [newerBegan], timeout: 3)
    gate.open()
    await invalidation.value
    let newest = try await original.value
    XCTAssertEqual(newest?.status, .sent)
    XCTAssertEqual(newest?.subject, "Newest server edit")
    XCTAssertEqual(try scope.graph.get(scope.batch.items).first?.draft?.subject, newest?.subject)
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 2)
  }

  func testMailInvalidationDuringMutationReadMustRevalidateBeforePOST() async throws {
    let began = expectation(description: "Mutation GET captured the pre-event draft")
    let newerBegan = expectation(description: "The event revalidated before submission")
    let gate = ModelResponseGate()
    let reads = Mutex(0)
    let fixture = Fixture { request, _ in
      if request.url?.path == Fixture.path(Fixture.ids[0]), request.httpMethod == "GET" {
        let first = reads.withLock { value in
          value += 1
          return value == 1
        }
        if first {
          began.fulfill()
          await gate.wait()
        } else {
          newerBegan.fulfill()
        }
      }
    }
    let scope = try setup(fixture)
    let card = scope.registry.mailDraft(Fixture.ids[0])
    let operation = Task { await card.send() }
    cleanUp(operation, in: scope, gates: [gate])
    await fulfillment(of: [began], timeout: 3)
    fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.status = "sent" }
    let invalidation = Task { await scope.registry.refreshMailDrafts(ids: [Fixture.ids[0]]) }
    cleanUp(invalidation, in: scope, gates: [gate])
    await fulfillment(of: [newerBegan], timeout: 3)
    gate.open()
    await invalidation.value
    await operation.value
    let newest = try await card.read()
    XCTAssertEqual(newest?.status, .sent)
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 2)
    XCTAssertTrue(fixture.postedIDs.isEmpty)
  }

  func testPerIDAdmissionRevokedDuringInitialReadCannotSubmitPOST() async throws {
    let began = expectation(description: "Send is waiting for its initial GET")
    let gate = ModelResponseGate()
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
    _ fixture: Fixture, didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) throws -> Scope {
    let graph = makeTestWorkspaceGraph()
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(switches: try features(true), revision: 1))
    let featureSwitches = Computed { try $0(switches) }
    let registry = ApprovalCardRegistry(
      thread: thread(), commands: commands, sync: sync, graph: graph,
      featureSwitches: featureSwitches, didFail: didFail, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    return Scope(
      graph: graph, switches: switches, registry: registry, batch: registry.mailDraftBatch(action))
  }
}

extension MailDraftBatchTests {
  private func cleanUp<Value: Sendable, Failure: Error>(
    _ task: Task<Value, Failure>, in scope: Scope, gates: [ModelResponseGate]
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
    let switches: CCState.State<WorkspaceFeatureSwitches.Confirmed>
    let registry: ApprovalCardRegistry
    let batch: MailDraftBatchStore
  }

  private func features(_ enabled: Bool) throws -> SidebarFeatureSwitches {
    SidebarFeatureSwitches(enabled: enabled ? ["mailBatchSend"] : [])
  }

  private func setEnabled(_ enabled: Bool, in scope: Scope, revision: Int) throws {
    try scope.graph.set(
      scope.switches,
      WorkspaceFeatureSwitches.Confirmed(switches: try features(enabled), revision: revision))
  }

  private func thread() -> ChatThread {
    ChatThread(
      id: Fixture.threadID, title: "Batch mail review",
      createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
  }
}
