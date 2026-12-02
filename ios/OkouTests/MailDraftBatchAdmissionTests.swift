import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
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
        switches: try JSONDecoder().decode(
          SidebarFeatureSwitches.self,
          from: Data("{\"effectiveSwitches\":{\"mailBatchSend\":true}}".utf8)),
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
    let batch = registry.mailDraftBatch(action)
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
        switches: try JSONDecoder().decode(
          SidebarFeatureSwitches.self,
          from: Data("{\"effectiveSwitches\":{\"mailBatchSend\":false}}".utf8)),
        revision: 2))
    gate.open()
    await operation.value
    XCTAssertFalse(try graph.get(registry.mailBatchEnabled))
    XCTAssertEqual(fixture.readCount(MailDraftBatchHTTPFixture.ids[0]), 1)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }
}
