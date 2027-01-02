#if DEBUG || STAGING
  import CCState
  import CCStateSwiftUI
  import ChatData
  import ChatDomain
  import SwiftUI

  /// Isolated local preview of all native chat message cards, their detail sheets, and a ZIP
  /// artifact preview.
  struct ChatCardsGallery: View {
    @State private var preview = Result { try ChatCardsPreview() }
    @State private var loadPreviews = !ProcessInfo.processInfo.arguments.contains("--hold-previews")
    @State private var conversation: ConversationStore?

    var body: some View {
      Group {
        switch preview {
        case .success(let preview) where ChatCardsPreviewTransport.showsLateSteer:
          StoreProvider(preview.workspace.graph) {
            if let conversation {
              ChatDetailView(conversation: conversation)
            } else {
              ProgressView()
            }
          }
          .task {
            conversation = preview.workspace.conversation(for: preview.thread.id)
            await conversation?.refresh()
          }
        case .success(let preview):
          StoreProvider(preview.graph) {
            ScrollView {
              VStack(alignment: .leading, spacing: OkouSpace.lg) {
                Text(verbatim: "Local preview · Isolated fixture")
                  .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
                if preview.mediaGallery {
                  Toggle(isOn: $loadPreviews) { Text(verbatim: "Load previews") }
                    .accessibilityIdentifier("gallery-load-previews")
                } else if !preview.gmailDrafts && !preview.oauthActions {
                  StoreProvider(preview.workspace.graph) {
                    ChatCardSearchPreview(workspace: preview.workspace)
                  }
                }
                MessageBodyView(
                  text: preview.cardsMessage, baseURL: preview.origin, markdown: preview.markdown,
                  actionContext: MessageActionContext(threadID: preview.thread.id),
                  approvals: preview.approvals, artifacts: preview.artifacts,
                  loadsActions: !preview.mediaGallery || loadPreviews
                )
                ForEach(Array(preview.tailMessages.enumerated()), id: \.offset) { index, copy in
                  Text(verbatim: copy)
                    .font(.okou(.body))
                    .foregroundStyle(OkouColor.mutedForeground)
                    .accessibilityIdentifier("chat-cards-tail-\(index)")
                }
              }
              .frame(maxWidth: OkouControl.readableWidth, alignment: .leading)
              .padding(OkouControl.pageInset)
              .frame(maxWidth: .infinity)
            }
            .safeAreaInset(edge: .top, spacing: 0) {
              if let input = preview.voiceInput, let voice = preview.composer?.voice {
                VoiceInputPreview(input: input, voice: voice)
              }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
              if let composer = preview.composer {
                ChatComposerView(
                  isBusy: false, showsProgress: false, canStop: false, needsUpgrade: false,
                  error: nil, attachmentURL: preview.origin, draftState: composer,
                  submit: {}, refresh: nil, placeholder: String(localized: "What can I help with?"),
                  recommendedFollowup: "Turn this into a slide deck with detailed speaker notes"
                )
              }
            }
            .messageArtifactPreview(viewer: preview.artifacts, markdown: preview.markdown)
          }
        case .failure(let error):
          Text(verbatim: error.localizedDescription).padding(OkouControl.pageInset)
        }
      }
      .background(OkouColor.background)
      .navigationTitle(
        Text(verbatim: conversation == nil ? "Message cards & sheets" : "Local preview")
      )
      .navigationBarTitleDisplayMode(.inline)
      .modifier(OkouAppearance())
      .onDisappear { if case .success(let preview) = preview { preview.close() } }
    }
  }

  private struct ChatCardSearchPreview: View {
    let workspace: WorkspaceStore
    @ResolvedValue private var presented: Bool?

    init(workspace: WorkspaceStore) {
      self.workspace = workspace
      _presented = ResolvedValue(workspace.search.presented)
    }

    var body: some View {
      Button {
        workspace.search.present()
      } label: {
        Text(verbatim: "Search cards · 简报, Brief, SampleJSON")
      }
      .accessibilityIdentifier("chat-cards-search")
      .sheet(
        isPresented: Binding(
          get: { presented ?? workspace.search.isPresented },
          set: { if !$0 { workspace.search.dismiss() } }
        )
      ) {
        ChatSearchView(workspace: workspace, didOpen: {}, openWorkflow: { _ in })
      }
    }
  }

  @MainActor private final class ChatCardsPreview {
    let workspace: WorkspaceStore
    let origin: URL
    let thread: ChatThread
    let graph: CCState.Store
    let composer: ComposerDraftStore?
    let voiceInput: VoicePreviewInput?
    let approvals: ApprovalCardRegistry
    let artifacts: MessageArtifactStore
    let markdown: MessageMarkdownCache
    let tailMessages: [String]
    let cardsMessage: String
    let oauthActions = ProcessInfo.processInfo.arguments.contains("--oauth-actions")
    let gmailDrafts = ProcessInfo.processInfo.arguments.contains("--gmail-drafts")
    let mediaGallery: Bool
    private let lifecycleTasks = LifecycleTasks()
    private let session: URLSession
    private let host: String

    init() throws {
      mediaGallery = !gmailDrafts && ProcessInfo.processInfo.arguments.contains("--media-gallery")
      host = UUID().uuidString.lowercased() + ".chat-cards.invalid"
      guard let origin = URL(string: "https://" + host) else { throw APIClientError.invalidURL }
      self.origin = origin
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [ChatCardsPreviewTransport.self]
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
        id: ChatCardsPreviewTransport.threadID,
        title: "Chat cards preview",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
      workspace = WorkspaceStore(client: client, webURL: origin)
      workspace.list.insertCreated(thread)
      let graph = CCState.Store()
      self.graph = graph
      let input = VoicePreviewInput.enabled ? VoicePreviewInput() : nil
      voiceInput = input
      if input != nil || ProcessInfo.processInfo.arguments.contains("--composer-preview") {
        composer = ComposerDraftStore(
          target: .thread(thread.id), commands: commands, graph: graph,
          voiceStorage: input == nil ? nil : .ephemeral(), didFail: { _ in },
          voiceCapture: input.map { NativeVoiceAudioCapture(makeEngine: $0.makeEngine) },
          lifecycleTasks: lifecycleTasks)
      } else {
        composer = nil
      }
      let reviewed =
        gmailDrafts && !ProcessInfo.processInfo.arguments.contains("--gmail-review-off")
      let switches = SidebarFeatureSwitches(enabled: reviewed ? ["_googleOAuthRemediation"] : [])
      approvals = ApprovalCardRegistry(
        thread: thread, commands: commands, graph: graph,
        featureSwitches: Computed { _ in .init(switches: switches, revision: 1) },
        didFail: { _ in },
        didContinue: {})
      markdown = MessageMarkdownCache(baseURL: origin)
      artifacts = MessageArtifactStore(
        service: commands.artifacts, webURL: origin, markdown: markdown, graph: graph,
        didFail: { _ in })
      if oauthActions {
        tailMessages = []
        let base = origin.absoluteString + "/actions/75000000-0000-4000-8000-00000000000"
        cardsMessage = [
          "[Use the **second** GitHub account](\(base)1)",
          "Custom connector", "\(base)2",
          "[Missing logo](\(base)3)",
          "[Expired request](\(base)4)",
          "[Success receipt](\(base)5)",
          "[Untrusted source](https://other.example.invalid/actions/75000000-0000-4000-8000-000000000006)"
        ].joined(separator: "\n\n")
      } else if gmailDrafts {
        tailMessages = []
        cardsMessage = ChatCardsPreviewTransport.gmailDraftIDs.map {
          "\(origin.absoluteString)/actions/\($0)"
        }.joined(separator: "\n\n")
      } else if mediaGallery {
        tailMessages = []
        cardsMessage = Self.mediaMessage(host: host)
      } else {
        tailMessages = (1...3).map { index in
          "Follow-up note \(index): Transcript content below the cards should stay anchored after closing a sheet."
        }
        cardsMessage = Self.previewLinks(base: origin.absoluteString).joined(separator: "\n\n")
      }
      approvals.activate()
    }

    /// Launch with --chat-cards --media-gallery to exercise both inline links and a single image
    /// through the real Markdown parser, artifact reader and full-screen viewer, all offline.
    /// Add --hold-previews to compare initial frames with fresh and cached reads on demand.
    private static func mediaMessage(host: String) -> String {
      let assets = ["ForYouCover"] + (0..<8).map { "WorkspaceDefault-\($0)" } + ["ComputerSetup"]
      var images: [String: Data] = [:]
      let links = assets.enumerated().map { index, asset in
        let name = "gallery00\(index).png"
        images[name] = UIImage(named: asset)?.pngData()
        return "[\(index + 1)](https://\(host)/artifacts/\(name))"
      }
      ChatCardsPreviewTransport.install(images: images, host: host)
      return """
        **Nine cover options**

        Try the coastal train for a wide header, or pick a square design for your profile.

        \(links.dropLast().joined(separator: " · "))

        For the setup guide, I’d use this illustration.

        !\(links[9])

        The wide cover also works at its original aspect ratio.

        ![Coastal train](https://\(host)/artifacts/gallery000.png "1024x410")
        """
    }

    private static func previewLinks(base: String) -> [String] {
      let threadID = ChatCardsPreviewTransport.threadID
      func form(_ id: String, _ message: String, _ properties: String, required: String = "[]")
        -> String
      {
        let payload = """
          {"v":1,"source":"Calendar preview","message":"\(message)","requestedSchema":{
            "type":"object","properties":\(properties),"required":\(required)}}
          """
        let encoded = Data(payload.utf8).base64EncodedString()
          .replacingOccurrences(of: "+", with: "-")
          .replacingOccurrences(of: "/", with: "_")
          .replacingOccurrences(of: "=", with: "")
        return "\(base)/elicitation/\(id)?payload=\(encoded)&threadId=\(threadID)"
      }
      let token = "vm0_browser_user_action_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      return [
        form("75000000-0000-4000-8000-000000000071", "Check your availability for Monday?", "{}"),
        form(
          "75000000-0000-4000-8000-000000000072", "How should we share your availability?",
          """
          {"detail":{"type":"string","title":"Calendar details","enum":["busy","all","none"],
            "enumNames":["Free or busy only","Include event titles","Don’t share"]}}
          """, required: #"["detail"]"#),
        form(
          "75000000-0000-4000-8000-000000000073", "Choose a day for the workshop.",
          """
          {"day":{"type":"string","title":"Day","enum":["Monday","Tuesday","Wednesday",
            "Thursday","Friday","Saturday"]}}
          """, required: #"["day"]"#),
        form(
          "75000000-0000-4000-8000-000000000074", "Complete the event details.",
          """
          {"name":{"type":"string","title":"Event name","minLength":2},
           "seats":{"type":"integer","title":"Seats","minimum":1,"default":4},
           "remind":{"type":"boolean","title":"Send a reminder"},
           "rooms":{"type":"array","title":"Rooms","items":{"type":"string","enum":["East","West"]}}}
          """, required: #"["name","seats"]"#),
        "\(base)/browser/actions/\(token)?threadId=\(threadID)&callbackPrompt=Continue+after+sign+in",
        "\(base)/browsers/\(threadID)",
        "\(base)/?settings=billing&billingView=plans",
        "[release-bundle.zip](\(base)/artifacts/previewzip.zip)"
      ]
    }

    func close() {
      _ = workspace.close()
      composer?.close(discardingDraft: voiceInput != nil)
      approvals.close()
      artifacts.close()
      _ = lifecycleTasks.close()
      session.invalidateAndCancel()
      ChatCardsPreviewTransport.retire(host: host)
    }
  }
#endif
