import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class MailDraftMessageReview {
  let fixture = MailDraftBatchHTTPFixture()
  var origin: URL { fixture.http.baseURL }
  private let markdown: MessageMarkdownCache
  private let approvals: ApprovalCardRegistry

  init() {
    approvals = fixture.makeRegistry { XCTFail("\($0)") }
    markdown = MessageMarkdownCache(baseURL: fixture.http.baseURL)
  }

  func close() {
    approvals.close()
    markdown.clear()
    fixture.http.session.invalidateAndCancel()
  }

  /// Open each review offered by a durable message through the real card registry: read the
  /// stored batch a link names, then review its emails as the opened sheet does.
  func open(_ source: String) async throws -> [MailDraftBatchStore] {
    let content = await markdown.content(for: source)
    let blocks = MessageActionBody.blocks(
      content, webURL: origin,
      threadID: MailDraftBatchHTTPFixture.threadID, permissionMember: nil)
    var opened: [MailDraftBatchStore] = []
    for block in blocks {
      switch block {
      case .chatAction(let id, let url):
        let view = try await approvals.chatAction(id: id).read()
        guard case .batch(let batchID) = view.mailReview else {
          XCTFail("Expected a verified batch review")
          continue
        }
        let action = ChatMailDraftBatchAction(batchID: batchID, url: url)
        let link = approvals.mailDraftBatchLink(action)
        let stored = try await approvals.stateStore.get(link.batch).value
        let batch = try approvals.mailDraftBatch(action, batch: XCTUnwrap(stored))
        await batch.refresh()
        opened.append(batch)
      case .mailDraft:
        XCTFail("A batch link must not open a separate single-message review")
      default: break
      }
    }
    return opened
  }
}

extension MailDraftBatchHTTPFixture {
  @MainActor
  fileprivate func makeRegistry(
    reviewedGmail: Bool = false, didFail: @escaping @MainActor (Error) -> Void
  ) -> ApprovalCardRegistry {
    let client = http.client
    let sync = ChatSync(client: client)
    let switches = SidebarFeatureSwitches(enabled: reviewedGmail ? ["_googleOAuthRemediation"] : [])
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: Self.threadID, title: "Mail review", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: client, sync: sync), sync: sync,
      graph: makeTestWorkspaceGraph(),
      featureSwitches: Computed { _ in .init(switches: switches, revision: 1) },
      didFail: didFail, didContinue: {})
    registry.activate()
    return registry
  }
}

@MainActor
struct MailReviewScope {
  let registry: ApprovalCardRegistry
  let batch: MailDraftBatchStore
  var graph: CCState.Store { registry.stateStore }
}

extension XCTestCase {
  @MainActor
  func mailRegistry(
    _ fixture: MailDraftBatchHTTPFixture, reviewedGmail: Bool = false,
    didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) -> ApprovalCardRegistry {
    let registry = fixture.makeRegistry(reviewedGmail: reviewedGmail, didFail: didFail)
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    return registry
  }

  @MainActor
  func mailReview(
    _ fixture: MailDraftBatchHTTPFixture, reviewedGmail: Bool = false,
    ids: [String] = MailDraftBatchHTTPFixture.ids,
    didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) throws -> MailReviewScope {
    let registry = mailRegistry(fixture, reviewedGmail: reviewedGmail, didFail: didFail)
    let action = ChatMailDraftBatchAction(
      batchID: MailDraftBatchHTTPFixture.batchID,
      url: try XCTUnwrap(
        ChatActionLink(MailDraftBatchHTTPFixture.link(), webURL: fixture.http.baseURL)
      ).url)
    let batch = try registry.mailDraftBatch(
      action, batch: MailDraftBatchHTTPFixture.batch(ids: ids))
    return MailReviewScope(registry: registry, batch: batch)
  }
}
