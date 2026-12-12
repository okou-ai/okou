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
    XCTAssertEqual(readPaths, [Fixture.batchPath(Fixture.batchID), Fixture.path(Fixture.ids[0])])
    XCTAssertTrue(review.fixture.postedIDs.isEmpty)
    await batch.send(ids: batch.readyIDs)
    XCTAssertEqual(review.fixture.postedIDs, [Fixture.ids[0]])
  }
}

@MainActor
final class MailDraftBatchTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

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
    let reviewedRequests = fixture.state.withLock { $0.requests }
    await scope.batch.refresh()
    await scope.batch.refresh(id: Fixture.ids[0])
    await scope.batch.send(ids: Fixture.ids)
    await scope.batch.discard(id: Fixture.ids[0])
    await scope.registry.refreshMailDrafts()
    XCTAssertEqual(fixture.state.withLock { $0.requests }, reviewedRequests)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testAuthorizationOrUpgradeFailureStopsTheRestOfTheConfirmedQueue() async throws {
    for status in [401, 403, 426] {
      let siblingReadBegan = expectation(description: "Sibling read began before auth failure")
      let firstPosted = expectation(description: "First POST reached the provider")
      let rejected = expectation(description: "HTTP \(status) reached the conversation")
      let rejectionGate = HTTPResponseGate()
      let gates = [Fixture.path(Fixture.ids[1]): HTTPResponseGate()]
      let armed = Mutex(false)
      let fixture = Fixture { request, _ in
        guard armed.withLock({ $0 }) else { return }
        if request.httpMethod == "GET", let path = request.url?.path, let gate = gates[path] {
          siblingReadBegan.fulfill()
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
      await fulfillment(of: [siblingReadBegan, firstPosted], timeout: 3)
      rejectionGate.open()
      await fulfillment(of: [rejected], timeout: 3)
      armed.withLock { $0 = false }
      for gate in gates.values { gate.open() }
      await operation.value
      XCTAssertFalse(scope.batch.isWorking)
      XCTAssertEqual(fixture.postedIDs, [Fixture.ids[0]])
      for id in Fixture.ids.suffix(2) {
        XCTAssertEqual(fixture.readCount(id), 1, "Queued items after stop must not start")
      }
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
      let receipt = try await fixture.http.client.mailDraft(id: id)
      XCTAssertEqual(receipt?.status, .sent)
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
      XCTAssertTrue(single.requiresReadback)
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

  func testCancellingConfirmedBatchStopsBeforeTheNextDraft() async throws {
    let began = expectation(description: "First 2 concurrent sends are awaiting their responses")
    began.expectedFulfillmentCount = 2
    let gates = Dictionary(
      uniqueKeysWithValues: Fixture.ids.prefix(2).map { id in
        (Fixture.path(id) + "/send", HTTPResponseGate())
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
    XCTAssertEqual(Set(fixture.postedIDs), Set(Fixture.ids.prefix(2)))
    XCTAssertEqual(fixture.postedIDs.count, 2)
    for id in Fixture.ids.suffix(2) {
      let untouched = try await fixture.http.client.mailDraft(id: id)
      XCTAssertEqual(untouched?.status, .draft)
    }
  }

  func testRetiringRegistryCancelsOriginalSendAndCannotResumeTheRemainingBatch() async throws {
    for closes in [false, true] {
      let began = expectation(description: "First 2 provider writes began")
      began.expectedFulfillmentCount = 2
      let cancelled = expectation(description: "Retirement cancelled in-flight HTTP writes")
      cancelled.expectedFulfillmentCount = 2
      let gates = Dictionary(
        uniqueKeysWithValues: Fixture.ids.prefix(2).map { id in
          (Fixture.path(id) + "/send", HTTPResponseGate())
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
        for index in 0..<2 {
          XCTAssertEqual(fresh[index].draft?.status, .sent)
        }
        for index in 2..<4 {
          XCTAssertEqual(fresh[index].draft?.status, .draft)
        }
      }
      XCTAssertEqual(Set(fixture.postedIDs), Set(Fixture.ids.prefix(2)))
      XCTAssertEqual(fixture.postedIDs.count, 2)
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
    return try Scope(
      graph: graph, switches: switches, registry: registry,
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
