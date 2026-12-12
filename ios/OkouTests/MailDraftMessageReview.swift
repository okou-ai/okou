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

  init() throws {
    let client = fixture.http.client
    let sync = ChatSync(client: client)
    let commands = ChatCommands(client: client, sync: sync)
    let graph = makeTestWorkspaceGraph()
    let features = SidebarFeatureSwitches(enabled: ["mailBatchSend"])
    let switches = WorkspaceFeatureSwitches.Confirmed(switches: features, revision: 1)
    approvals = ApprovalCardRegistry(
      thread: ChatThread(
        id: MailDraftBatchHTTPFixture.threadID, title: "Review drafts",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: commands, sync: sync, graph: graph, featureSwitches: Computed { _ in switches },
      didFail: { XCTFail("\($0)") }, didContinue: {})
    markdown = MessageMarkdownCache(baseURL: fixture.http.baseURL)
    approvals.activate()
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
      case .mailDraftBatch(let action):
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
