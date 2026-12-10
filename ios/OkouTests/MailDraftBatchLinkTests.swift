import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

/// A batch card reads only the stored batch: its title, members, and their recorded statuses.
@MainActor
final class MailDraftBatchLinkTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

  func testOnlyCanonicalBatchReadsReachTheResponseAndReadCount() async throws {
    let rejected = Mutex<[String]>([])
    let responses = Mutex<[String]>([])
    let fixture = Fixture(
      onUnhandledRequest: { message in rejected.withLock { $0.append(message) } },
      beforeResponse: { request, _ in responses.withLock { $0.append(request.url!.path) } })
    let client = fixture.http.client
    let path = Fixture.batchPath(Fixture.batchID)
    for (method, target) in [
      ("POST", path), ("GET", Fixture.batchPath("not-a-uuid")), ("GET", path + "/extra")
    ] {
      do {
        _ = try await client.data(target, method: method)
        XCTFail("Expected \(method) \(target) to be rejected")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
      }
    }
    XCTAssertEqual(rejected.withLock { $0.count }, 3)
    XCTAssertTrue(responses.withLock { $0.isEmpty })
    XCTAssertEqual(fixture.batchReadCount(), 0)

    let missing = try await client.mailDraftBatch(id: Fixture.otherBatchID)
    let stored = try await client.mailDraftBatch(id: Fixture.batchID)
    XCTAssertNil(missing)
    XCTAssertEqual(stored?.drafts.map(\.mailDraftId), Fixture.ids)
    XCTAssertEqual(responses.withLock { $0 }, [Fixture.batchPath(Fixture.otherBatchID), path])
    XCTAssertEqual(fixture.batchReadCount(), 1)
  }

  func testCardReadsOnlyTheStoredBatchAndReadsItAgainWhenReactivated() async throws {
    let fixture = Fixture()
    fixture.state.withLock { $0.drafts[Fixture.ids[1]]?.status = "sent" }
    let registry = activeRegistry(fixture)
    let link = try registry.mailDraftBatchLink(action(fixture))
    let read = try await registry.stateStore.get(link.batch).value
    let stored = try XCTUnwrap(read)
    XCTAssertEqual(stored.title, "Batch email")
    XCTAssertEqual(stored.drafts.map(\.mailDraftId), Fixture.ids)
    XCTAssertEqual(stored.drafts.map(\.status), [.draft, .sent, .draft, .draft])
    XCTAssertEqual(stored.drafts.map(\.provider), ["gmail", "gmail", "gmail", "outlook"])
    // Every observer shares that read until the conversation reactivates the card.
    _ = try await registry.stateStore.get(link.batch).value
    XCTAssertEqual(fixture.batchReadCount(), 1)

    fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.status = "sent" }
    registry.deactivate()
    registry.activate()
    let reread = try await registry.stateStore.get(link.batch).value
    XCTAssertEqual(reread?.drafts.map(\.status), [.sent, .sent, .draft, .draft])
    XCTAssertEqual(fixture.batchReadCount(), 2)
    XCTAssertEqual(Fixture.ids.map(fixture.readCount), [0, 0, 0, 0], "The card reads no email")
  }

  func testMissingBatchIsUnavailableWhileOtherFailuresStayRetryable() async throws {
    let fixture = Fixture()
    fixture.state.withLock { $0.batches = [Fixture.otherBatchID: .init(ids: [], readStatus: 503)] }
    let registry = activeRegistry(fixture)
    let missing = try registry.mailDraftBatchLink(action(fixture))
    let unavailable = try await registry.stateStore.get(missing.batch).value
    XCTAssertNil(unavailable)

    let failing = try registry.mailDraftBatchLink(action(fixture, batch: Fixture.otherBatchID))
    do {
      _ = try await registry.stateStore.get(failing.batch).value
      XCTFail("A failed batch read must stay an error")
    } catch {
      XCTAssertEqual((error as? APIClientError)?.statusCode, 503)
    }
    let gone = Fixture.ids[1]
    fixture.state.withLock {
      $0.drafts[gone] = nil
      $0.batches[Fixture.otherBatchID] = .init(title: "Retried", ids: [Fixture.ids[0], gone])
    }
    failing.refresh()
    let retried = try await registry.stateStore.get(failing.batch).value
    XCTAssertEqual(retried?.title, "Retried")
    // A member whose draft is gone keeps its place without a provider or status.
    XCTAssertEqual(retried?.drafts.map(\.mailDraftId), [Fixture.ids[0], gone])
    XCTAssertEqual(retried?.drafts.map(\.provider), ["gmail", nil])
    XCTAssertEqual(retried?.drafts.map(\.status), [.draft, nil])
    XCTAssertEqual(fixture.batchReadCount(Fixture.otherBatchID), 2)
  }

  func testMailNotificationsReadAgainOnlyTheBatchesHoldingTheChangedDraft() async throws {
    let fixture = Fixture()
    fixture.state.withLock {
      $0.batches[Fixture.batchID] = .init(ids: Array(Fixture.ids.prefix(2)))
      $0.batches[Fixture.otherBatchID] = .init(ids: Array(Fixture.ids.suffix(2)))
    }
    let registry = activeRegistry(fixture)
    let links = try [Fixture.batchID, Fixture.otherBatchID].map {
      try registry.mailDraftBatchLink(action(fixture, batch: $0))
    }
    func readAll() async throws -> [Int] {
      for link in links { _ = try await registry.stateStore.get(link.batch).value }
      return [Fixture.batchID, Fixture.otherBatchID].map(fixture.batchReadCount)
    }
    let initial = try await readAll()
    XCTAssertEqual(initial, [1, 1])

    await registry.refreshMailDrafts(ids: [Fixture.ids[0].uppercased()])
    let scoped = try await readAll()
    XCTAssertEqual(scoped, [2, 1])
    await registry.refreshMailDrafts()
    let full = try await readAll()
    XCTAssertEqual(full, [3, 2])
    XCTAssertEqual(Fixture.ids.map(fixture.readCount), [0, 0, 0, 0], "Batch reads read no email")
  }

  private func action(
    _ fixture: Fixture, batch: String = Fixture.batchID
  ) throws -> ChatMailDraftBatchAction {
    try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(batch: batch), webURL: fixture.http.baseURL))
  }

  private func activeRegistry(_ fixture: Fixture) -> ApprovalCardRegistry {
    let sync = ChatSync(client: fixture.http.client)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: Fixture.threadID, title: "Batch mail links",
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
}
