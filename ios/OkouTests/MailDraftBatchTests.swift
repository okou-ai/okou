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
    let relative = Fixture.link(ids: Array(Fixture.ids.prefix(2)), title: "Review together")
    for (absolute, labeled) in [(true, true), (true, false), (false, true), (false, false)] {
      let fixture = Fixture()
      let origin = fixture.http.baseURL
      let conversation = makeConversation(fixture)
      defer { conversation.close() }
      let href = absolute ? origin.absoluteString + relative : relative
      let reference = labeled ? "[Review](\(href))" : href
      let source = """
        Before the mail cards.

        \(reference)

        [Legacy draft](\(origin)/mail/drafts/\(Fixture.ids[0]))

        \(origin)/mail/drafts/\(Fixture.ids[1])
        """
      let message = try await MessageBodyInteraction.present(
        source, conversation: conversation, webURL: origin,
        action: .init(threadID: Fixture.threadID),
        loadsActions: true)
      defer { message.close() }
      try await eventually {
        fixture.readCount(Fixture.ids[0]) == 1 && fixture.readCount(Fixture.ids[1]) == 1
          && !message.links(titled: ["Review together"]).isEmpty
          && message.elements.contains { $0.accessibilityLabel?.contains("Email 2") == true }
          && message.elements.contains { $0.accessibilityLabel?.contains("Email 1") == true }
      }
      let buttons = message.links(titled: ["Review together"])
      for button in buttons { XCTAssertTrue(button.accessibilityActivate()) }
      XCTAssertEqual(
        message.openedURLs, [try XCTUnwrap(URL(string: relative, relativeTo: origin)?.absoluteURL)],
        reference)
      let url = try XCTUnwrap(message.openedURLs.first)
      let action = try XCTUnwrap(
        ChatMailDraftBatchAction(value: url.absoluteString, webURL: origin))
      XCTAssertEqual(action.ids, Array(Fixture.ids.prefix(2)))
      XCTAssertEqual(action.title, "Review together")
      XCTAssertEqual(action.url.host, origin.host)
      XCTAssertEqual(action.url.path, "/mail/drafts/batch")
      let labels = message.elements.compactMap(\.accessibilityLabel)
      XCTAssertTrue(labels.contains { $0.contains("Before the mail cards.") })
      let first = try XCTUnwrap(labels.firstIndex { $0.contains("Email 1") })
      let second = try XCTUnwrap(labels.firstIndex { $0.contains("Email 2") })
      XCTAssertLessThan(first, second)
    }
  }

  func testIdenticalSourcePromotesBatchesOnlyAfterStreamingBecomesDurable() async throws {
    let fixture = Fixture()
    let origin = fixture.http.baseURL
    let conversation = makeConversation(fixture)
    defer { conversation.close() }
    let relative = Fixture.link(ids: [Fixture.ids[0]], title: "First review")
    let absolute =
      origin.absoluteString + Fixture.link(ids: [Fixture.ids[1]], title: "Second review")
    let source = "Review these drafts.\n\n[Review](\(relative))\n\n\(absolute)"
    let titles: Set<String> = ["First review", "Second review"]
    for streaming in [true, false] {
      let message = try await MessageBodyInteraction.present(
        source, conversation: conversation, webURL: origin,
        action: .init(threadID: Fixture.threadID, isStreaming: streaming))
      defer { message.close() }
      try await eventually {
        message.elements.contains {
          $0.accessibilityLabel?.contains("Review these drafts.") == true
        }
      }
      if !streaming { try await eventually { message.links(titled: titles).count == 2 } }
      for link in message.links(titled: titles) { XCTAssertTrue(link.accessibilityActivate()) }
      let expected = streaming ? [] : [origin.absoluteString + relative, absolute]
      XCTAssertEqual(message.openedURLs.map(\.absoluteString), expected)
    }
  }

  func testMarkdownDoesNotPromoteCodeUntrustedOriginsOrMalformedBatches() async throws {
    let fixture = Fixture()
    let origin = fixture.http.baseURL
    let conversation = makeConversation(fixture)
    defer { conversation.close() }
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
    let literal = "`\(origin)\(relative)`\n\n\(fence)\n\(relative)\n\(origin)\(relative)\n\(fence)"
    let rejected = [literal] + invalid.map { "[Untrusted](\($0))\n\n\($0)" }
    for candidate in rejected {
      let message = try await MessageBodyInteraction.present(
        candidate + "\n\n[Real batch](\(relative))", conversation: conversation,
        webURL: origin, action: .init(threadID: Fixture.threadID))
      defer { message.close() }
      try await eventually { !message.links(titled: ["Batch email"]).isEmpty }
      for link in message.links(titled: ["Batch email", "One", "Two"]) {
        XCTAssertTrue(link.accessibilityActivate())
      }
      XCTAssertEqual(
        message.openedURLs.map(\.absoluteString), [origin.absoluteString + relative], candidate)
    }
  }

  private func makeConversation(_ fixture: Fixture) -> ConversationStore {
    let origin = fixture.http.baseURL
    let sync = ChatSync(client: fixture.http.client)
    let conversation = ConversationStore(
      thread: ChatThread(
        id: Fixture.threadID, title: "Drafts", createdAt: .now, updatedAt: .now,
        sortAt: .now, pinnedAt: nil, pinOrder: nil),
      sync: sync, commands: ChatCommands(client: fixture.http.client, sync: sync),
      graph: makeTestWorkspaceGraph(), webURL: origin,
      messageMarkdown: MessageMarkdownCache(baseURL: origin),
      isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { XCTFail("\($0)") },
      didSettle: {})
    conversation.approvals.activate()
    return conversation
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

  func testInputCapPrecedesDedupAndIdentityIncludesOrderedIDsAndTitle() throws {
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
    let twenty = (1...20).map { "63010000-0000-4000-8000-" + String(format: "%012x", $0) }
    XCTAssertEqual(
      ChatMailDraftBatchAction(value: Fixture.link(ids: twenty), webURL: origin)?.ids, twenty)
    XCTAssertEqual(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: Array(repeating: first, count: 20)), webURL: origin)?.ids,
      [first])
    XCTAssertNil(
      ChatMailDraftBatchAction(
        value: Fixture.link(ids: Array(repeating: first, count: 21)), webURL: origin))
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
    XCTAssertEqual(fixture.postedIDs, Array(Fixture.ids.prefix(2)))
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

  func testConfirmedSelectionSendsSeriallyAndFreshReadsSkipSentAndUnselectedDrafts() async throws {
    let firstBegan = expectation(description: "First selected send is pending")
    let lastBegan = expectation(description: "Next eligible selected send is pending")
    let firstGate = ModelResponseGate()
    let lastGate = ModelResponseGate()
    let firstReturned = Mutex(false)
    let fixture = Fixture { request, _ in
      guard request.httpMethod == "POST" else { return }
      if request.url?.path == Fixture.path(Fixture.ids[0]) + "/send" {
        firstBegan.fulfill()
        await firstGate.wait()
        firstReturned.withLock { $0 = true }
      } else {
        XCTAssertTrue(
          firstReturned.withLock { $0 }, "A later send must await the previous response")
        lastBegan.fulfill()
        await lastGate.wait()
      }
    }
    let scope = try setup(fixture)
    await scope.batch.load()
    let reviewedCount = fixture.state.withLock { $0.requests.count }
    // Another client sent this item after review; selection is not authority to send it again.
    fixture.state.withLock { $0.drafts[Fixture.ids[2]]?.status = "sent" }
    let operation = Task {
      await scope.batch.send(
        ids: [Fixture.ids[0], Fixture.ids[2], Fixture.ids[3], Fixture.outsideID])
    }
    cleanUp(operation, in: scope, gates: [firstGate, lastGate])
    await fulfillment(of: [firstBegan], timeout: 3)
    XCTAssertTrue(scope.batch.isWorking)
    await scope.batch.send(ids: [Fixture.ids[0], Fixture.ids[3]])
    firstGate.open()
    await fulfillment(of: [lastBegan], timeout: 3)
    let confirmed = try await scope.registry.mailDraft(Fixture.ids[0]).read()
    XCTAssertEqual(confirmed?.status, .sent)
    let partial = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(partial.first?.draft?.status, .sent)
    lastGate.open()
    await operation.value
    XCTAssertFalse(scope.batch.isWorking)
    XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0], Fixture.ids[3]])
    let items = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(items.map(\.id), Fixture.ids)
    XCTAssertEqual(items[1].draft?.status, .draft)
    XCTAssertEqual(items[2].draft?.status, .sent)
    XCTAssertEqual(items[3].draft?.provider, "outlook")
    let requests = fixture.state.withLock { $0.requests }
    let afterReview = Array(requests.dropFirst(reviewedCount))
    XCTAssertEqual(
      afterReview.filter { $0.httpMethod == "GET" }.map { $0.url?.path },
      [Fixture.ids[0], Fixture.ids[2], Fixture.ids[3]].map { Fixture.path($0) })
    XCTAssertFalse(requests.contains { $0.url?.path.contains(Fixture.outsideID) == true })
    XCTAssertTrue(
      requests.allSatisfy {
        $0.value(forHTTPHeaderField: "Authorization") == "Bearer local-test-session"
      })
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
      let fixture = Fixture()
      fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.sendErrorOnce = status }
      let scope = try setup(fixture)
      await scope.batch.load()
      await scope.batch.send(ids: Array(Fixture.ids.prefix(2)))
      XCTAssertFalse(scope.batch.isWorking)
      XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
      XCTAssertEqual(fixture.readCount(Fixture.ids[1]), 1, "The second turn must not start")
      let untouched = try await fixture.http.client.mailDraft(id: Fixture.ids[1])
      XCTAssertEqual(untouched?.status, .draft)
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
    XCTAssertEqual(fixture.postedIDs, selected)
    // Initial review, fresh pre-send read, then read-only reconciliation of the rejection.
    XCTAssertEqual(fixture.readCount(Fixture.ids[0]), 3)
    let partial = try scope.graph.get(scope.batch.items)
    XCTAssertEqual(partial[0].draft?.status, .draft)
    XCTAssertNotNil(partial[0].attempt.error)
    XCTAssertTrue(partial[0].isReady)
    XCTAssertEqual(partial[1].draft?.status, .sent)
    await scope.batch.load()
    await scope.registry.refreshMailDrafts(ids: Set(selected))
    XCTAssertEqual(fixture.postedIDs, selected)
    await scope.batch.send(ids: selected)
    XCTAssertEqual(fixture.postedIDs, selected + [Fixture.ids[0]])
    let retried = try await scope.registry.mailDraft(Fixture.ids[0]).read()
    XCTAssertEqual(retried?.status, .sent)
  }

  func testCancellingConfirmedBatchStopsBeforeTheNextDraft() async throws {
    let began = expectation(description: "First send is awaiting its response")
    let gate = ModelResponseGate()
    let fixture = Fixture { request, _ in
      if request.httpMethod == "POST" {
        began.fulfill()
        await gate.wait()
      }
    }
    let scope = try setup(fixture)
    await scope.batch.load()
    let operation = Task { await scope.batch.send(ids: Array(Fixture.ids.prefix(2))) }
    cleanUp(operation, in: scope, gates: [gate])
    await fulfillment(of: [began], timeout: 3)
    scope.batch.cancelSending()
    gate.open()
    await operation.value
    XCTAssertFalse(scope.batch.isWorking)
    XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
    let untouched = try await fixture.http.client.mailDraft(id: Fixture.ids[1])
    XCTAssertEqual(untouched?.status, .draft)
  }

  func testRetiringRegistryCancelsOriginalSendAndCannotResumeTheRemainingBatch() async throws {
    for closes in [false, true] {
      let began = expectation(description: "First provider write began")
      let cancelled = expectation(description: "Retirement cancelled original HTTP")
      let gate = ModelResponseGate()
      let fixture = Fixture { request, _ in
        if request.httpMethod == "POST" {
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
      let operation = Task { await scope.batch.send(ids: Array(Fixture.ids.prefix(2))) }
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
        XCTAssertEqual(fresh[0].draft?.status, .sent)
        XCTAssertEqual(fresh[1].draft?.status, .draft)
      }
      XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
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

  private func setup(_ fixture: Fixture) throws -> Scope {
    let graph = makeTestWorkspaceGraph()
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(switches: try features(true), revision: 1))
    let featureSwitches = Computed { try $0(switches) }
    let registry = ApprovalCardRegistry(
      thread: thread(), commands: commands, sync: sync, graph: graph,
      featureSwitches: featureSwitches, didFail: { _ in }, didContinue: {})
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
    try JSONDecoder().decode(
      SidebarFeatureSwitches.self,
      from: Data("{\"effectiveSwitches\":{\"mailBatchSend\":\(enabled)}}".utf8))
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
