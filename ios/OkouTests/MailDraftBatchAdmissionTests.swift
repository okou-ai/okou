import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MailDraftBatchAdmissionTests: XCTestCase {
  func testSingleDraftWithBatchOffAcceptsCcOrBccOnlyButRejectsNoRecipients() async throws {
    let fixture = MailDraftBatchHTTPFixture()
    let ids = Array(MailDraftBatchHTTPFixture.ids.prefix(3))
    fixture.state.withLock {
      for id in ids { $0.drafts[id]?.to = [] }
      $0.drafts[ids[0]]?.cc = ["cc@example.invalid"]
      $0.drafts[ids[1]]?.bcc = ["bcc@example.invalid"]
    }
    let graph = makeTestWorkspaceGraph()
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: MailDraftBatchHTTPFixture.threadID, title: "Single mail recipient review",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: commands, sync: sync, graph: graph, didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    XCTAssertFalse(try graph.get(registry.mailBatchEnabled))
    for (index, id) in ids.enumerated() {
      let card = registry.mailDraft(id)
      let loaded = try await card.read()
      let draft = try XCTUnwrap(loaded)
      XCTAssertTrue(draft.to.isEmpty)
      XCTAssertEqual(draft.cc, index == 0 ? ["cc@example.invalid"] : [])
      XCTAssertEqual(draft.bcc, index == 1 ? ["bcc@example.invalid"] : [])
      await card.send()
      let result = try await fixture.http.client.mailDraft(id: id)
      XCTAssertEqual(result?.status, index < 2 ? .sent : .draft)
    }
    XCTAssertEqual(fixture.postedIDs, Array(ids.prefix(2)))
  }

  func testDisablingBatchDuringDiscardReadCannotSubmitDelete() async throws {
    let began = expectation(description: "Discard is waiting for its initial GET")
    let gate = ModelResponseGate()
    let fixture = MailDraftBatchHTTPFixture { request, _ in
      if request.httpMethod == "GET" {
        began.fulfill()
        await gate.wait()
      }
    }
    let graph = makeTestWorkspaceGraph()
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(
        switches: SidebarFeatureSwitches(enabled: ["mailBatchSend"]),
        revision: 1))
    let featureSwitches = Computed { try $0(switches) }
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: MailDraftBatchHTTPFixture.threadID, title: "Batch mail review",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: commands, sync: sync, graph: graph, featureSwitches: featureSwitches,
      didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      gate.open()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(
        value: MailDraftBatchHTTPFixture.link(), webURL: fixture.http.baseURL))
    let batch = try registry.mailDraftBatch(action, batch: MailDraftBatchHTTPFixture.batch())
    let operation = Task { await batch.discard(id: MailDraftBatchHTTPFixture.ids[0]) }
    addTeardownBlock { @MainActor in
      registry.close()
      operation.cancel()
      gate.open()
      await operation.value
    }
    await fulfillment(of: [began], timeout: 3)
    try graph.set(
      switches,
      WorkspaceFeatureSwitches.Confirmed(
        switches: SidebarFeatureSwitches(enabled: []),
        revision: 2))
    gate.open()
    await operation.value
    XCTAssertFalse(try graph.get(registry.mailBatchEnabled))
    XCTAssertEqual(fixture.readCount(MailDraftBatchHTTPFixture.ids[0]), 1)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testRateLimitedSendStopsFurtherDispatchesAndKeepsDraftsReadyForExplicitRetry() async throws {
    typealias Fixture = MailDraftBatchHTTPFixture
    let secondPosted = expectation(description: "Second POST reached the provider")
    let rejected = expectation(description: "The rate limit reached the conversation")
    let thirdReading = expectation(description: "Third draft is still in readFresh")
    let thirdReadGate = ModelResponseGate()
    let rejectionGate = ModelResponseGate()
    let armed = Mutex(false)
    // Draft 1 completes first, so its slot starts draft 3 while draft 2's POST is pending.
    let fixture = Fixture { request, _ in
      guard armed.withLock({ $0 }) else { return }
      if request.httpMethod == "POST",
        request.url?.path == Fixture.path(Fixture.ids[1]) + "/send"
      {
        secondPosted.fulfill()
        await rejectionGate.wait()
      } else if request.httpMethod == "GET", request.url?.path == Fixture.path(Fixture.ids[2]) {
        thirdReading.fulfill()
        await thirdReadGate.wait()
      }
    }
    fixture.state.withLock {
      $0.drafts[Fixture.ids[1]]?.sendErrorOnce = 400
      $0.drafts[Fixture.ids[1]]?.sendErrorCodeOnce = "MAIL_RATE_LIMITED"
    }
    let graph = makeTestWorkspaceGraph()
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(
        switches: SidebarFeatureSwitches(enabled: ["mailBatchSend"]),
        revision: 1))
    let featureSwitches = Computed { try $0(switches) }
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: Fixture.threadID, title: "Batch mail review",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: commands, sync: sync, graph: graph, featureSwitches: featureSwitches,
      didFail: { error in
        XCTAssertEqual((error as? APIClientError)?.statusCode, 400)
        XCTAssertEqual((error as? APIClientError)?.serverCode, "MAIL_RATE_LIMITED")
        rejected.fulfill()
      }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      thirdReadGate.open()
      rejectionGate.open()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = try registry.mailDraftBatch(action, batch: Fixture.batch())
    await batch.load()
    armed.withLock { $0 = true }
    let operation = Task { await batch.send(ids: Fixture.ids) }
    addTeardownBlock { @MainActor in
      operation.cancel()
      thirdReadGate.open()
      rejectionGate.open()
      await operation.value
    }
    await fulfillment(of: [secondPosted, thirdReading], timeout: 3)
    rejectionGate.open()
    await fulfillment(of: [rejected], timeout: 3)
    armed.withLock { $0 = false }
    thirdReadGate.open()
    await operation.value
    XCTAssertFalse(batch.isWorking)
    XCTAssertEqual(Set(fixture.postedIDs), Set([Fixture.ids[0], Fixture.ids[1]]))
    XCTAssertEqual(fixture.postedIDs.count, 2)
    XCTAssertEqual(
      fixture.readCount(Fixture.ids[1]), 2, "Rate-limited send must not trigger readback")
    XCTAssertEqual(fixture.readCount(Fixture.ids[3]), 1, "Unstarted draft must not be read")
    let items = try graph.get(batch.items)
    let rateLimited = try XCTUnwrap(items.first { $0.id == Fixture.ids[1] })
    XCTAssertFalse(rateLimited.attempt.requiresReadback)
    XCTAssertEqual(items.filter { $0.draft?.status == .sent }.map(\.id), [Fixture.ids[0]])
    XCTAssertEqual(batch.readyIDs.sorted(), Fixture.ids.dropFirst().sorted())

    // Explicit re-confirmation sends the remaining 3 drafts cleanly.
    await batch.send(ids: [Fixture.ids[1], Fixture.ids[2], Fixture.ids[3]])
    let retryPosts = Array(fixture.postedIDs.dropFirst(2))
    XCTAssertEqual(retryPosts.sorted(), Array(Fixture.ids.dropFirst()).sorted())
    let retried = try graph.get(batch.items)
    XCTAssertTrue(retried.allSatisfy { $0.draft?.status == .sent })
  }

  func testConfirmedSelectionSendsWithRollingConcurrencyOfTwoAndSkipsSentAndUnselectedDrafts()
    async throws
  {
    typealias Fixture = MailDraftBatchHTTPFixture
    let allIDs = Fixture.ids + Fixture.extraIDs
    let selectedIDs = [allIDs[0], allIDs[1], allIDs[2], allIDs[3], allIDs[5]]
    let expectedSendIDs = [allIDs[0], allIDs[1], allIDs[3], allIDs[5]]
    let began = Dictionary(
      uniqueKeysWithValues: expectedSendIDs.map { id in
        (id, expectation(description: "Send \(id) started"))
      })
    let gates = Dictionary(
      uniqueKeysWithValues: expectedSendIDs.map { id in (id, ModelResponseGate()) })
    let concurrency = Mutex((inFlight: 0, peak: 0))
    let fixture = Fixture { request, _ in
      guard request.httpMethod == "POST",
        let id = request.url?.deletingLastPathComponent().lastPathComponent,
        let gate = gates[id]
      else { return }
      concurrency.withLock { value in
        value.inFlight += 1
        value.peak = max(value.peak, value.inFlight)
      }
      began[id]?.fulfill()
      await gate.wait()
      concurrency.withLock { $0.inFlight -= 1 }
    }
    let graph = makeTestWorkspaceGraph()
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(
        switches: SidebarFeatureSwitches(enabled: ["mailBatchSend"]),
        revision: 1))
    let featureSwitches = Computed { try $0(switches) }
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: Fixture.threadID, title: "Batch mail review",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: commands, sync: sync, graph: graph, featureSwitches: featureSwitches,
      didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      for gate in gates.values { gate.open() }
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = try registry.mailDraftBatch(action, batch: Fixture.batch(ids: allIDs))
    await batch.load()
    let reviewedCount = fixture.state.withLock { $0.requests.count }
    fixture.state.withLock { $0.drafts[allIDs[2]]?.status = "sent" }
    let operation = Task {
      await batch.send(ids: selectedIDs + [Fixture.outsideID])
    }
    addTeardownBlock { @MainActor in
      operation.cancel()
      for gate in gates.values { gate.open() }
      await operation.value
    }
    await fulfillment(of: [began[allIDs[0]]!, began[allIDs[1]]!], timeout: 3)
    XCTAssertTrue(batch.isWorking)
    await batch.send(ids: selectedIDs)
    XCTAssertEqual(concurrency.withLock { $0.peak }, 2)
    XCTAssertEqual(Set(fixture.postedIDs), Set([allIDs[0], allIDs[1]]))

    // Releasing draft #2 while draft #1 is still blocked skips the externally sent draft #3
    // and backfills draft #4 immediately.
    gates[allIDs[1]]!.open()
    await fulfillment(of: [began[allIDs[3]]!], timeout: 3)
    XCTAssertEqual(concurrency.withLock { $0.peak }, 2)
    XCTAssertEqual(Set(fixture.postedIDs), Set([allIDs[0], allIDs[1], allIDs[3]]))

    // Unselected draft #5 is skipped, so releasing draft #4 backfills draft #6.
    gates[allIDs[3]]!.open()
    await fulfillment(of: [began[allIDs[5]]!], timeout: 3)
    XCTAssertEqual(concurrency.withLock { $0.peak }, 2)
    gates[allIDs[0]]!.open()
    gates[allIDs[5]]!.open()
    await operation.value
    XCTAssertFalse(batch.isWorking)
    XCTAssertEqual(Set(fixture.postedIDs), Set(expectedSendIDs))
    XCTAssertEqual(fixture.postedIDs.count, expectedSendIDs.count)
    let items = try graph.get(batch.items)
    XCTAssertEqual(items.map(\.id), allIDs)
    XCTAssertEqual(items[2].draft?.status, .sent)
    XCTAssertEqual(items[4].draft?.status, .draft)
    XCTAssertEqual(items[3].draft?.provider, "outlook")
    let requests = fixture.state.withLock { $0.requests }
    let afterReview = Array(requests.dropFirst(reviewedCount))
    XCTAssertEqual(
      Set(afterReview.filter { $0.httpMethod == "GET" }.compactMap { $0.url?.path }),
      Set(selectedIDs.map { Fixture.path($0) }))
    XCTAssertFalse(requests.contains { $0.url?.path.contains(Fixture.outsideID) == true })
  }

  func testStandaloneCardsShareTheConversationReadBudgetOfEight() async throws {
    typealias Fixture = MailDraftBatchHTTPFixture
    let budgetFilled = expectation(description: "Eight draft reads are in flight")
    budgetFilled.expectedFulfillmentCount = 8
    let backfilled = expectation(description: "A finished read admits one waiting card")
    let gates = Dictionary(
      uniqueKeysWithValues: Fixture.readBudgetIDs.map { id in (id, ModelResponseGate()) })
    let reads = Mutex((inFlight: 0, peak: 0, began: [String]()))
    let fixture = Fixture { request, _ in
      guard request.httpMethod == "GET", let id = request.url?.lastPathComponent,
        let gate = gates[id]
      else { return }
      let began = reads.withLock { value in
        value.inFlight += 1
        value.peak = max(value.peak, value.inFlight)
        value.began.append(id)
        return value.began.count
      }
      if began <= 8 {
        budgetFilled.fulfill()
      } else if began == 9 {
        backfilled.fulfill()
      }
      await gate.wait()
      reads.withLock { $0.inFlight -= 1 }
    }
    let registry = activeRegistry(fixture)
    let cards = Fixture.readBudgetIDs.map { registry.mailDraft($0) }
    let loads = loadTogether(cards)
    addTeardownBlock { @MainActor in
      loads.cancel()
      for gate in gates.values { gate.open() }
      await loads.value
    }
    await fulfillment(of: [budgetFilled], timeout: 3)
    let first = try XCTUnwrap(reads.withLock { $0.began.first })
    gates[first]?.open()
    await fulfillment(of: [backfilled], timeout: 3)
    XCTAssertEqual(reads.withLock { $0.peak }, 8)
    for gate in gates.values { gate.open() }
    await loads.value
    XCTAssertEqual(reads.withLock { $0.peak }, 8)
    XCTAssertEqual(
      Fixture.readBudgetIDs.map(fixture.readCount),
      Array(repeating: 1, count: Fixture.readBudgetIDs.count))
    for card in cards {
      XCTAssertEqual(try registry.stateStore.get(card.review).draft?.status, .draft)
    }
  }

  func testLeavingTheConversationDropsQueuedReadsAndReturnsTheWholeBudget() async throws {
    typealias Fixture = MailDraftBatchHTTPFixture
    let firstVisit = expectation(description: "The first visit fills the read budget")
    firstVisit.expectedFulfillmentCount = 8
    let secondVisit = expectation(description: "Re-entry fills the whole read budget again")
    secondVisit.expectedFulfillmentCount = 8
    let firstGates = Dictionary(
      uniqueKeysWithValues: Fixture.readBudgetIDs.map { id in (id, ModelResponseGate()) })
    let secondGates = Dictionary(
      uniqueKeysWithValues: Fixture.readBudgetIDs.map { id in (id, ModelResponseGate()) })
    let began = Mutex(0)
    let fixture = Fixture { request, _ in
      guard request.httpMethod == "GET", let id = request.url?.lastPathComponent else { return }
      let count = began.withLock { value in
        value += 1
        return value
      }
      if count <= 8 {
        firstVisit.fulfill()
        await firstGates[id]?.wait()
      } else if count <= 16 {
        secondVisit.fulfill()
        await secondGates[id]?.wait()
      }
    }
    let registry = activeRegistry(fixture)
    let cards = Fixture.readBudgetIDs.map { registry.mailDraft($0) }
    let firstLoads = loadTogether(cards)
    addTeardownBlock { @MainActor in
      firstLoads.cancel()
      for gate in firstGates.values { gate.open() }
      await firstLoads.value
    }
    await fulfillment(of: [firstVisit], timeout: 3)
    registry.deactivate()
    await firstLoads.value
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.count }, 8,
      "Cards still waiting for the budget must not read after the conversation is left")

    registry.activate()
    let secondLoads = loadTogether(cards)
    addTeardownBlock { @MainActor in
      secondLoads.cancel()
      for gate in secondGates.values { gate.open() }
      await secondLoads.value
    }
    await fulfillment(of: [secondVisit], timeout: 3)
    for gate in secondGates.values { gate.open() }
    await secondLoads.value
    XCTAssertEqual(fixture.state.withLock { $0.requests.count }, 28)
    for card in cards {
      XCTAssertEqual(try registry.stateStore.get(card.review).draft?.status, .draft)
    }
  }

  private func activeRegistry(_ fixture: MailDraftBatchHTTPFixture) -> ApprovalCardRegistry {
    let sync = ChatSync(client: fixture.http.client)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: MailDraftBatchHTTPFixture.threadID, title: "Mail draft read budget",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: ChatCommands(client: fixture.http.client, sync: sync), sync: sync,
      graph: makeTestWorkspaceGraph(), didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    return registry
  }

  /// Loads every card at once, as the transcript's rows do when the conversation appears.
  private func loadTogether(_ cards: [MailDraftCardStore]) -> Task<Void, Never> {
    Task {
      await withTaskGroup(of: Void.self) { group in
        for card in cards { group.addTask { await card.load() } }
      }
    }
  }
}
