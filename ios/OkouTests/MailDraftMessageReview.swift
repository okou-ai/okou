import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class MailDraftMessageReview {
  struct Opened {
    var batches: [MailDraftBatchStore] = []
    var subjects: [String] = []
    var text = ""
  }

  let fixture = MailDraftBatchHTTPFixture()
  var origin: URL { fixture.http.baseURL }
  private let markdown: MessageMarkdownCache
  private let approvals: ApprovalCardRegistry
  private let connectors: ConnectorActionStore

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
    connectors = ConnectorActionStore(
      service: commands.connectorActions, graph: graph,
      didContinue: {}, didFail: { XCTFail("\($0)") })
    markdown = MessageMarkdownCache(baseURL: fixture.http.baseURL)
    approvals.activate()
  }

  func close() {
    approvals.close()
    connectors.close()
    markdown.clear()
    fixture.http.session.invalidateAndCancel()
  }

  /// Open each review offered by a durable message through the real card registry: read the
  /// stored batch a link names, then review its emails as the opened sheet does.
  func open(_ source: String) async throws -> Opened {
    let content = await markdown.content(for: source)
    let blocks = MessageActionBody.blocks(
      content, webURL: origin,
      threadID: MailDraftBatchHTTPFixture.threadID, permissionMember: nil)
    var opened = Opened()
    for block in blocks {
      switch block {
      case .mailDraftBatch(let action):
        let link = approvals.mailDraftBatchLink(action)
        let stored = try await approvals.stateStore.get(link.batch).value
        let batch = try approvals.mailDraftBatch(action, batch: XCTUnwrap(stored))
        await batch.refresh()
        opened.batches.append(batch)
      case .mailDraft(let id):
        let draft = try await approvals.mailDraft(id).read()
        opened.subjects.append(try XCTUnwrap(draft).subject)
      case .markdown(let text):
        opened.text += String(text.characters)
      default: break
      }
    }
    return opened
  }

  /// Let the production message decide which reviews may demand HTTP in this state.
  func present(_ source: String, streaming: Bool) async throws -> UIWindow {
    let action = MessageActionContext(
      threadID: MailDraftBatchHTTPFixture.threadID, isStreaming: streaming)
    let context = MessageRenderPlan.Context(
      webURL: origin, action: action, permissionMember: nil, artifacts: nil)
    let plan = await markdown.renderPlan(for: source, context: context)
    _ = try XCTUnwrap(plan)
    let host = UIHostingController(
      rootView: MessageBodyView(
        text: source, baseURL: origin, markdown: markdown, actionContext: action,
        connectorActions: connectors, approvals: approvals, loadsActions: true))
    return try await mountNativeHost(host)
  }
}
