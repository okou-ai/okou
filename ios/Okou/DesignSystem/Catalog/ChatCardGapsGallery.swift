#if DEBUG || STAGING
  import CCState
  import CCStateSwiftUI
  import ChatData
  import ChatDomain
  import SwiftUI

  /// Isolated local preview of all migrated and newly added native chat cards, a ZIP artifact,
  /// and a multi-screen transcript for scroll-position acceptance.
  struct ChatCardGapsGallery: View {
    @State private var preview = Result { try ChatCardGapsPreview() }

    var body: some View {
      Group {
        switch preview {
        case .success(let preview):
          StoreProvider(preview.graph) {
            ScrollView {
              VStack(alignment: .leading, spacing: OkouSpace.lg) {
                Text("Local preview · Isolated fixture")
                  .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
                ForEach(Array(preview.leadMessages.enumerated()), id: \.offset) { index, copy in
                  Text(verbatim: copy)
                    .font(.okou(.body))
                    .accessibilityIdentifier("long-transcript-lead-\(index)")
                }
                MessageBodyView(
                  text: preview.cardsMessage, baseURL: preview.origin, markdown: preview.markdown,
                  actionContext: MessageActionContext(threadID: preview.thread.id),
                  connectorActions: preview.connectors, permissionActions: preview.permissions,
                  approvals: preview.approvals, artifacts: preview.artifacts, loadsActions: true
                )
                ForEach(Array(preview.tailMessages.enumerated()), id: \.offset) { index, copy in
                  Text(verbatim: copy)
                    .font(.okou(.body))
                    .accessibilityIdentifier("long-transcript-tail-\(index)")
                }
              }
              .padding(OkouControl.pageInset)
            }
            .messageArtifactPreview(viewer: preview.artifacts, markdown: preview.markdown)
            .connectorAuthorization(
              store: preview.connectors, failureTitle: "Unable to open connector")
          }
        case .failure(let error):
          Text(verbatim: error.localizedDescription).padding(OkouControl.pageInset)
        }
      }
      .background(OkouColor.background)
      .navigationTitle("Chat cards preview")
      .navigationBarTitleDisplayMode(.inline)
      .onDisappear { if case .success(let preview) = preview { preview.close() } }
    }
  }

  @MainActor private final class ChatCardGapsPreview {
    let origin: URL
    let thread: ChatThread
    let graph: CCState.Store
    let approvals: ApprovalCardRegistry
    let connectors: ConnectorActionStore
    let permissions: PermissionActionRegistry
    let artifacts: MessageArtifactStore
    let markdown: MessageMarkdownCache
    let leadMessages: [String]
    let tailMessages: [String]
    let cardsMessage: String
    private let remoteDevices: RemoteDeviceResources
    private let remoteLifetime = CCState.State(true)
    private let lifecycleTasks = LifecycleTasks()
    private let session: URLSession
    private let host: String

    init() throws {
      host = UUID().uuidString.lowercased() + ".card-gaps.invalid"
      guard let origin = URL(string: "https://" + host) else { throw APIClientError.invalidURL }
      self.origin = origin
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [ChatCardGapsTransport.self]
      session = URLSession(configuration: configuration)
      let member = WorkspaceMemberID(userID: "user_preview", workspaceID: "org_preview")
      let client = APIClient(
        baseURL: origin, clientVersion: "1.0.0", session: session, member: member
      ) {
        "local-preview"
      }
      let sync = ChatSync(client: client)
      let commands = ChatCommands(client: client, sync: sync)
      thread = ChatThread(
        id: ChatCardGapsTransport.threadID,
        title: "Card gaps preview",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
      let graph = CCState.Store()
      self.graph = graph
      let featureSwitches = try JSONDecoder().decode(
        SidebarFeatureSwitches.self,
        from: Data("{\"effectiveSwitches\":{\"remoteDevices\":true}}".utf8))
      let confirmedSwitches = CCState.State(
        WorkspaceFeatureSwitches.Confirmed(switches: featureSwitches, revision: 1))
      let switchesComputed = Computed { try $0(confirmedSwitches) }
      remoteDevices = RemoteDeviceResources(
        client: client, graph: graph, switches: switchesComputed, lifetime: remoteLifetime,
        lifecycleTasks: lifecycleTasks, sleep: { _ in })
      approvals = ApprovalCardRegistry(
        thread: thread, commands: commands, sync: sync, graph: graph,
        remoteDevices: remoteDevices, didFail: { _ in }, didContinue: {})
      connectors = ConnectorActionStore(
        service: commands.connectorActions, graph: graph, commands: commands, thread: thread,
        didContinue: {}, didFail: { _ in })
      permissions = PermissionActionRegistry(
        commands: commands, sync: sync, graph: graph, didFail: { _ in }, didContinue: {})
      markdown = MessageMarkdownCache(baseURL: origin)
      artifacts = MessageArtifactStore(
        service: commands.artifacts, webURL: origin, markdown: markdown, graph: graph,
        didFail: { _ in })
      leadMessages = (1...6).map { index in
        "Update \(index): Completed step \(index) of the release checklist and verified all intermediate build artifacts before requesting native approval."
      }
      tailMessages = (1...6).map { index in
        "Follow-up note \(index): Transcript anchor below the approval cards should remain at the exact same scroll offset after closing a sheet."
      }
      cardsMessage = Self.previewLinks(base: origin.absoluteString).joined(separator: "\n\n")
      permissions.activate(owner: UUID())
      approvals.activate()
    }

    private static func previewLinks(base: String) -> [String] {
      let threadID = ChatCardGapsTransport.threadID
      let token = "vm0_browser_user_action_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      let batchItems =
        "%5B%7B%22connectorSlug%22%3A%22github%22%2C%22permission%22%3A%22pull_request%3Awrite%22%7D%2C%7B%22connectorSlug%22%3A%22slack%22%2C%22permission%22%3A%22message%3Awrite%22%7D%5D"
      return [
        // Previously existing cards migrated to Scheme A
        "\(base)/mail/drafts/75000000-0000-4000-8000-000000000041",
        "\(base)/connectors/permissions?orgId=org_preview&userId=user_preview&connectorSlug=github&permission=pull_request%3Awrite&action=allow&expiresIn=24h&method=POST&path=%2Frepos%2Fokou-ai%2Fokou%2Fpulls&reason=Create+PR+for+iOS+chat+card+updates&threadId=\(threadID)&callbackPrompt=Continue+after+allowing+GitHub",
        "\(base)/connectors/permissions/batch?orgId=org_preview&userId=user_preview&action=allow&expiresIn=24h&items=\(batchItems)&threadId=\(threadID)&callbackPrompt=Continue+after+allowing+batch",
        "\(base)/chats/\(threadID)?remoteDeviceApproval=75000000-0000-4000-8000-000000000051&actionId=75000000-0000-4000-8000-000000000052&reason=Run+iOS+build+verification+and+inspect+simulator+logs+on+your+MacBook+Pro&threadId=\(threadID)&callbackPrompt=Continue+after+device+approval",
        "\(base)/computer-use/shell/authorize/75000000-0000-4000-8000-000000000061?threadId=\(threadID)&callbackPrompt=Continue+after+shell+approval",
        "\(base)/connectors/github/connect?threadId=\(threadID)&callbackPrompt=Continue+after+connecting+GitHub",
        "\(base)/ssh/authorize/75000000-0000-4000-8000-000000000001",
        // Newly added native cards + ZIP artifact
        "\(base)/vnc/authorize/75000000-0000-4000-8000-000000000002",
        "\(base)/browser/actions/\(token)?threadId=\(threadID)&callbackPrompt=Continue+after+sign+in",
        "\(base)/browsers/\(threadID)",
        "\(base)/banking/access?reason=Inspect+recent+cloud+invoices&threadId=\(threadID)&callbackPrompt=Continue+banking+check",
        "https://app.link.com/approve/sp_preview_123",
        "\(base)/subscriptions/75000000-0000-4000-8000-000000000009/reset?idempotencyKey=75000000-0000-4000-8000-000000000010",
        "\(base)/?settings=billing&billingView=plans",
        "[release-bundle.zip](\(base)/artifacts/previewzip.zip)"
      ]
    }

    func close() {
      approvals.close()
      permissions.close()
      artifacts.close()
      _ = lifecycleTasks.close()
      try? graph.set(remoteLifetime, false)
      session.invalidateAndCancel()
      ChatCardGapsTransport.retire(host: host)
    }
  }
#endif
