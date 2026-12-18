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
  func testRateLimitedBatchSendKeepsRemainingDraftsReadyForExplicitRetryWithoutReadStorm()
    async throws
  {
    typealias Fixture = MailDraftBatchHTTPFixture
    let fixture = Fixture()
    fixture.state.withLock {
      $0.drafts[Fixture.ids[0]]?.batchSendOutcomeOnce = "sent"
      $0.drafts[Fixture.ids[1]]?.batchSendOutcomeOnce = "rate_limited"
      $0.drafts[Fixture.ids[1]]?.batchSendMessageOnce = "Rate limit exceeded"
      $0.drafts[Fixture.ids[2]]?.batchSendOutcomeOnce = "not_started"
      $0.drafts[Fixture.ids[3]]?.batchSendOutcomeOnce = "not_started"
    }
    let graph = makeTestWorkspaceGraph()
    let registry = batchRegistry(fixture: fixture, graph: graph)
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = try registry.mailDraftBatch(action, batch: Fixture.batch())
    await batch.load()
    await batch.send(ids: Fixture.ids)

    XCTAssertFalse(batch.isWorking)
    XCTAssertEqual(fixture.batchSendPayloads, [Fixture.ids])
    XCTAssertEqual(batch.lastResult, MailDraftBatchResult(succeeded: 1, notStarted: 3))
    for id in Fixture.ids {
      XCTAssertEqual(fixture.readCount(id), 0, "Rate-limited batch send must not trigger GET storm")
    }
    let items = try graph.get(batch.items)
    let rateLimited = try XCTUnwrap(items.first { $0.id == Fixture.ids[1] })
    XCTAssertFalse(rateLimited.attempt.requiresReadback)
    XCTAssertEqual(rateLimited.attempt.error, "Rate limit exceeded")
    XCTAssertEqual(items.filter { $0.summary?.status == .sent }.map(\.id), [Fixture.ids[0]])
    XCTAssertEqual(batch.readyIDs, Array(Fixture.ids.dropFirst()))

    // Explicit re-confirmation submits the remaining 3 drafts in one server batch request.
    await batch.send(ids: Array(Fixture.ids.dropFirst()))
    XCTAssertEqual(fixture.batchSendPayloads, [Fixture.ids, Array(Fixture.ids.dropFirst())])
    let retried = try graph.get(batch.items)
    XCTAssertEqual(retried.map { $0.summary?.status }, [.sent, .sent, .queued, .sent])
  }

  func testConfirmedSelectionStreamsHeadersLazilyLoadsBodyAndSubmitsSingleBatchRequest()
    async throws
  {
    typealias Fixture = MailDraftBatchHTTPFixture
    let allIDs = Fixture.ids + Fixture.extraIDs
    let selectedIDs = [allIDs[0], allIDs[1], allIDs[2], allIDs[3], allIDs[5]]
    let expectedSendIDs = [allIDs[0], allIDs[1], allIDs[3], allIDs[5]]
    let began = expectation(description: "Batch send began")
    let gate = HTTPResponseGate()
    let fixture = Fixture { request, _ in
      if request.httpMethod == "POST", request.url?.path == Fixture.batchSendPath {
        began.fulfill()
        await gate.wait()
      }
    }
    fixture.state.withLock {
      $0.batches[Fixture.batchID] = .init(ids: allIDs)
      $0.drafts[allIDs[2]]?.status = "sent"
    }
    let graph = makeTestWorkspaceGraph()
    let registry = batchRegistry(fixture: fixture, graph: graph)
    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = try registry.mailDraftBatch(action, batch: Fixture.batch(ids: allIDs))
    await batch.load()

    XCTAssertEqual(fixture.batchReviewCount(), 1)
    for id in allIDs { XCTAssertEqual(fixture.readCount(id), 0) }

    // Expanding one row lazily fetches only that row's full draft body.
    await batch.loadDetails(id: allIDs[0])
    XCTAssertEqual(fixture.readCount(allIDs[0]), 1)
    XCTAssertEqual(fixture.readCount(allIDs[1]), 0)
    XCTAssertNotNil(try graph.get(batch.items)[0].draft?.body)

    let operation = Task {
      await batch.send(ids: selectedIDs + [Fixture.outsideID])
    }
    addTeardownBlock { @MainActor in
      operation.cancel()
      gate.open()
      await operation.value
    }
    await fulfillment(of: [began], timeout: 3)
    XCTAssertTrue(batch.isWorking)
    // Duplicate concurrent send while busy is ignored.
    await batch.send(ids: selectedIDs)
    gate.open()
    await operation.value

    XCTAssertFalse(batch.isWorking)
    XCTAssertEqual(fixture.batchSendPayloads, [expectedSendIDs])
    XCTAssertTrue(fixture.postedIDs.isEmpty)
    let items = try graph.get(batch.items)
    XCTAssertEqual(items.map(\.id), allIDs)
    XCTAssertEqual(items[0].summary?.status, .sent)
    XCTAssertEqual(items[1].summary?.status, .queued)
    XCTAssertEqual(items[2].summary?.status, .sent)
    XCTAssertEqual(items[3].summary?.status, .sent)
    XCTAssertEqual(items[3].summary?.provider, "outlook")
    XCTAssertEqual(items[4].summary?.status, .draft)
    XCTAssertEqual(items[5].summary?.status, .queued)
    XCTAssertFalse(
      fixture.state.withLock {
        $0.requests.contains { $0.url?.path.contains(Fixture.outsideID) == true }
      })
  }

  func testBouncedAndQueuedMembersDecodeAcrossStoredBatchAndReviewStream() async throws {
    typealias Fixture = MailDraftBatchHTTPFixture
    let fixture = Fixture()
    fixture.state.withLock {
      $0.drafts[Fixture.ids[0]]?.status = "sent"
      $0.drafts[Fixture.ids[0]]?.bounces = [.init(recipient: "bad@example.invalid")]
      $0.drafts[Fixture.ids[1]]?.status = "queued"
    }
    let graph = makeTestWorkspaceGraph()
    let registry = batchRegistry(
      fixture: fixture, graph: graph, enabled: ["mailBatchSend", "mailBounceStatus"])
    XCTAssertTrue(try graph.get(registry.mailBounceEnabled))
    let fetched = try await fixture.http.client.mailDraftBatch(id: Fixture.batchID)
    let stored = try XCTUnwrap(fetched)
    XCTAssertEqual(stored.drafts[0].bounced, true)
    XCTAssertEqual(stored.drafts[1].status, .queued)

    let action = try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(), webURL: fixture.http.baseURL))
    let batch = registry.mailDraftBatch(action, batch: stored)
    await batch.load()
    let items = try graph.get(batch.items)
    XCTAssertEqual(items[0].summary?.bounces?.map(\.recipient), ["bad@example.invalid"])
    XCTAssertEqual(items[0].summary?.bounces?.first?.reason, .addressNotFound)
    XCTAssertEqual(items[1].summary?.status, .queued)
    XCTAssertFalse(items[1].isReady)
  }

  func testLeavingTheConversationDropsQueuedReadsAndReturnsTheWholeBudget() async throws {
    typealias Fixture = MailDraftBatchHTTPFixture
    let firstVisit = expectation(description: "The first visit fills the read budget")
    firstVisit.expectedFulfillmentCount = 8
    let secondVisit = expectation(description: "Re-entry fills the whole read budget again")
    secondVisit.expectedFulfillmentCount = 8
    let firstGates = Dictionary(
      uniqueKeysWithValues: Fixture.readBudgetIDs.map { id in (id, HTTPResponseGate()) })
    let secondGates = Dictionary(
      uniqueKeysWithValues: Fixture.readBudgetIDs.map { id in (id, HTTPResponseGate()) })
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

  private func batchRegistry(
    fixture: MailDraftBatchHTTPFixture, graph: CCState.Store,
    enabled: Set<String> = ["mailBatchSend"]
  ) -> ApprovalCardRegistry {
    let switches = CCState.State(
      WorkspaceFeatureSwitches.Confirmed(
        switches: SidebarFeatureSwitches(enabled: enabled), revision: 1))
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
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    return registry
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
