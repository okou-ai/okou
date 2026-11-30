#if DEBUG || STAGING
  import CCState
  import CCStateSwiftUI
  import ChatData
  import ChatDomain
  import Foundation
  import SwiftUI

  struct ForYouDeckGallery: View {
    @State private var preview = Preview()
    var body: some View {
      StoreProvider(preview.graph) {
        ChatDetailView(conversation: preview.conversation, topContentInset: 60)
      }
      .task { await preview.conversation.refresh() }
    }
  }

  @MainActor private final class Preview {
    let graph: CCState.Store
    let conversation: ConversationStore

    init() {
      let graph = CCState.Store()
      self.graph = graph
      let origin = URL.temporaryDirectory.appending(path: "chat-preview")
      var components = URLComponents()
      components.scheme = "https"
      components.host = "chat-preview.invalid"
      let base = components.url ?? origin
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [PreviewTransport.self]
      let client = APIClient(
        baseURL: base, clientVersion: "1.0.0", session: URLSession(configuration: configuration)
      ) { "local-preview" }
      let sync = ChatSync(client: client)
      conversation = ConversationStore(
        thread: ChatThread(
          id: "60000000-0000-4000-8000-000000000001", title: "Chat", createdAt: .now,
          updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
        sync: sync, commands: ChatCommands(client: client, sync: sync), graph: graph,
        webURL: base, messageMarkdown: MessageMarkdownCache(baseURL: base),
        isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {})
    }
  }

  private final class PreviewTransport: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool {
      request.url?.host == "chat-preview.invalid"
    }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
      guard let url = request.url else { return }
      let env = ProcessInfo.processInfo.environment
      var status = 200
      var body = "{}"
      switch url.lastPathComponent {
      case "event-rows":
        if env["QA_UNAVAILABLE"] == "1" { status = 503 }
        let since = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
          .first { $0.name == "sinceSeqId" }?.value
        body = (since == nil || since == "0" ? env["QA_ROWS"] : env["QA_EMPTY"]) ?? "{}"
      case "event-snapshot":
        status = 404
        body = #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#
      case "by-url":
        body = #"{"filename":"Launch review","contentType":"text/html","preview":{"kind":"website"}}"#
      case "preview":
        body = #"{"url":"https://chat-preview.invalid/preview.html"}"#
      case "status": body = env["QA_BILLING"] ?? #"{"credits":0,"canBuyCredits":true}"#
      case "org": body = env["QA_ORG"] ?? #"{"role":"admin"}"#
      case "3rd-party-subscriptions": body = #"{"subscriptions":[]}"#
      case "selections": body = #"{"selections":[]}"#
      case "events":
        if request.httpMethod == "POST" {
          Thread.sleep(forTimeInterval: 6)
          status = 503
          body = #"{"error":{"message":"Delivery unavailable"}}"#
        }
      case "usage": body = env["QA_USAGE"] ?? #"{"runs":[]}"#
      case "activity-summary":
        body = env["QA_ACTIVITY"] ?? "{}"
      case "mark-read": body = #"{"lastReadAt":"2026-11-30T00:00:00Z"}"#
      default:
        body =
          env["QA_RECOVERY"] == "1"
          ? #"{"cancellationRecoveryPending":true}"# : #"{"cancellationRecoveryPending":false}"#
      }
      guard
        let response = HTTPURLResponse(
          url: url, statusCode: status, httpVersion: nil,
          headerFields: ["Content-Type": "application/json"])
      else { return }
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(body.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
  }
#endif
