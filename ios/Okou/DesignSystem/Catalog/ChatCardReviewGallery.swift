#if DEBUG || STAGING
  import CCState
  import CCStateSwiftUI
  import ChatData
  import ChatDomain
  import SwiftUI

  /// Renders the regular chat timeline against canned responses on a non-routable origin.
  struct ChatCardReviewGallery: View {
    @State private var cases = Result { try ChatCardReviewCase.load() }

    var body: some View {
      Group {
        switch cases {
        case .success(let cases):
          List(cases) { item in
            NavigationLink {
              ChatCardReviewThread(item: item)
            } label: {
              Text(verbatim: item.title)
            }
            .accessibilityIdentifier("chat-card-review-\(item.id)")
          }
        case .failure(let error):
          Text(verbatim: error.localizedDescription)
        }
      }
      .navigationTitle("Chat card review")
    }
  }

  private struct ChatCardReviewThread: View {
    let item: ChatCardReviewCase
    @State private var preview: Result<ChatCardReviewPreview, Error>

    init(item: ChatCardReviewCase) {
      self.item = item
      _preview = State(initialValue: Result { try ChatCardReviewPreview(item) })
    }

    var body: some View {
      Group {
        switch preview {
        case .success(let preview):
          StoreProvider(preview.graph) {
            ChatDetailView(conversation: preview.conversation, workspaceName: "Card review")
          }
          .environment(\.openURL, OpenURLAction { _ in .discarded })
          .task { await preview.loadFeatures() }
        case .failure(let error):
          Text(verbatim: error.localizedDescription)
        }
      }
      .background(OkouColor.background)
      .navigationTitle(Text(verbatim: item.title))
      .navigationBarTitleDisplayMode(.inline)
      .onDisappear { if case .success(let preview) = preview { preview.close() } }
    }
  }

  @MainActor private final class ChatCardReviewPreview {
    let graph: CCState.Store
    let conversation: ConversationStore
    private let workspace: WorkspaceResources?
    private let models: ChatModelStore?
    private let session: URLSession

    init(_ item: ChatCardReviewCase) throws {
      guard let origin = URL(string: "https://\(item.id).chat-card-preview.invalid") else {
        throw APIClientError.invalidURL
      }
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [ChatCardReviewTransport.self]
      session = URLSession(configuration: configuration)
      let client = APIClient(
        baseURL: origin, clientVersion: "1.0.0", session: session,
        member: WorkspaceMemberID(userID: "user_card_preview", workspaceID: "org_card_preview")
      ) { "local-card-review" }
      let sync = ChatSync(client: client)
      let commands = ChatCommands(client: client, sync: sync)
      let workspace: WorkspaceResources?
      if item.id.hasPrefix("remote") {
        workspace = WorkspaceResources(
          client: client, sync: sync, sleep: { try await Task.sleep(for: $0) })
      } else {
        workspace = nil
      }
      self.workspace = workspace
      let models = workspace.map {
        ChatModelStore(client: client, webURL: origin, resources: $0, didFail: { _ in })
      }
      self.models = models
      let graph = workspace?.store ?? CCState.Store()
      self.graph = graph
      let thread = ChatThread(
        id: item.threadID, title: item.title,
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
      conversation = ConversationStore(
        thread: thread, sync: sync, commands: commands, graph: graph, webURL: origin,
        messageMarkdown: MessageMarkdownCache(baseURL: origin),
        isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {},
        modelSelection: models.map { ChatModelSelectionStore(models: $0, thread: thread) })
    }

    func loadFeatures() async {
      _ = try? await workspace?.featureSnapshot.refresh()
    }

    func close() {
      conversation.close()
      models?.close()
      workspace?.close()
      session.invalidateAndCancel()
    }
  }

  private struct ChatCardReviewCase: Identifiable, Sendable {
    struct Reply: Sendable {
      let status: Int
      let mime: String
      let body: Data
    }

    let id: String
    let title: String
    let threadID: String
    let link: String
    let replies: [String: Reply]

    static func load() throws -> [Self] {
      let fixtureSources = [ChatCardReviewCases.json, ChatCardAccessReviewCases.json]
      let cases = try fixtureSources.flatMap { source in
        let fixtures = try JSONSerialization.jsonObject(with: Data(source.utf8))
        guard let entries = fixtures as? [[String: Any]]
        else { throw APIClientError.invalidResponse }
        return entries
      }
      return try cases.map { item in
        guard let id = item["key"] as? String, let title = item["title"] as? String,
          let threadID = item["threadID"] as? String, let link = item["link"] as? String,
          let routes = item["replies"] as? [[String: Any]]
        else { throw APIClientError.invalidResponse }
        var replies: [String: Reply] = [:]
        for route in routes {
          guard let path = route["path"] as? String, let status = route["status"] as? Int,
            let value = route["body"]
          else { throw APIClientError.invalidResponse }
          let body: Data
          if let text = value as? String {
            body = Data(text.utf8)
          } else {
            body = try JSONSerialization.data(withJSONObject: value)
          }
          replies[path.replacingOccurrences(of: "{thread}", with: threadID)] = Reply(
            status: status, mime: route["mime"] as? String ?? "application/json", body: body)
        }
        return Self(id: id, title: title, threadID: threadID, link: link, replies: replies)
      }
    }

    func rows(since: Int) throws -> Data {
      let date = Date.now.ISO8601Format()
      let run = "74000000-0000-4000-8000-000000000110"
      func row(_ sequence: Int, _ type: String, payload: [String: Any] = [:]) -> [String: Any] {
        [
          "id": "74000000-0000-4000-8000-00000000011\(sequence)",
          "chatThreadId": threadID, "runId": run, "seqId": sequence,
          "createdAt": date, "eventType": type, "payload": payload
        ]
      }
      let prompt = row(
        1, "input.prompt",
        payload: ["userMessage": ["version": 1, "parts": [["type": "text", "text": title]]]])
      let messages: [[String: Any]]
      switch id {
      case "work":
        messages = [
          row(2, "output.message", payload: ["content": "The first intermediate step."]),
          row(3, "output.message", payload: ["content": "The final review summary."]),
          row(4, "run.completed")
        ]
      case "failure":
        var failure = row(2, "run.failed")
        failure["failureReason"] = "execution_timeout"
        messages = [failure]
      default:
        let source = """
          Above the card · design review notes

          [\(title)](\(link))

          Below the card · next steps
          """
        messages = [row(2, "output.message", payload: ["content": source]), row(3, "run.completed")]
      }
      let all = [prompt] + messages
      return try JSONSerialization.data(withJSONObject: [
        "rows": Array(all.dropFirst(since)),
        "cursor": ["lastEventId": all.last?["id"] as? String ?? "", "lastSeqId": all.count],
        "hasMore": false
      ])
    }
  }

  private final class ChatCardReviewTransport: URLProtocol, @unchecked Sendable {
    private static let cases = (try? ChatCardReviewCase.load()) ?? []

    override static func canInit(with request: URLRequest) -> Bool {
      request.url?.host()?.hasSuffix(".chat-card-preview.invalid") == true
    }

    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
      do {
        guard let url = request.url, let key = url.host()?.split(separator: ".").first,
          let item = Self.cases.first(where: { $0.id == String(key) })
        else { throw URLError(.unsupportedURL) }
        let reply = try reply(for: url, item: item)
        guard
          let response = HTTPURLResponse(
            url: url, statusCode: reply.status, httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": reply.mime])
        else { throw APIClientError.invalidResponse }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: reply.body)
        client?.urlProtocolDidFinishLoading(self)
      } catch {
        client?.urlProtocol(self, didFailWithError: error)
      }
    }

    private func reply(for url: URL, item: ChatCardReviewCase) throws -> ChatCardReviewCase.Reply {
      let path = url.path
      let thread = "/api/chat-threads/\(item.threadID)"
      if request.httpMethod != "GET" {
        return json(#"{"error":{"code":"NOT_FOUND","message":"Read-only preview"}}"#, status: 404)
      }
      if let reply = item.replies[path] { return reply }
      switch path {
      case "/api/feature-switches":
        return json(
          #"{"switches":{"remoteDevices":true},"effectiveSwitches":{"remoteDevices":true}}"#)
      case thread + "/event-snapshot":
        return json(
          #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#,
          status: 404)
      case thread + "/event-rows":
        let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems
        let since = query?.first { $0.name == "sinceSeqId" }?.value.flatMap(Int.init) ?? 0
        return .init(status: 200, mime: "application/json", body: try item.rows(since: since))
      case thread:
        return json(#"{"lastReadAt":null,"cancellationRecoveryPending":false}"#)
      case thread + "/metadata":
        return json(
          #"{"id":"\#(item.threadID)","computerUseHostId":null,"cloudBrowserEnabled":false}"#)
      default:
        return json(#"{"error":{"code":"NOT_FOUND","message":"Not in fixture"}}"#, status: 404)
      }
    }

    private func json(_ body: String, status: Int = 200) -> ChatCardReviewCase.Reply {
      .init(status: status, mime: "application/json", body: Data(body.utf8))
    }

    override func stopLoading() {}
  }
#endif
