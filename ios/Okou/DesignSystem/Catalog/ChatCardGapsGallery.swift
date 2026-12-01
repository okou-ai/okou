#if DEBUG || STAGING
  import CCState
  import CCStateSwiftUI
  import ChatData
  import ChatDomain
  import SwiftUI
  import Synchronization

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
                  connectorActions: preview.connectors, approvals: preview.approvals,
                  artifacts: preview.artifacts, loadsActions: true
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
    let artifacts: MessageArtifactStore
    let markdown: MessageMarkdownCache
    let leadMessages: [String]
    let tailMessages: [String]
    let cardsMessage: String
    private let session: URLSession
    private let host: String

    init() throws {
      host = UUID().uuidString.lowercased() + ".card-gaps.invalid"
      guard let origin = URL(string: "https://" + host) else { throw APIClientError.invalidURL }
      self.origin = origin
      let configuration = URLSessionConfiguration.ephemeral
      configuration.protocolClasses = [ChatCardGapsTransport.self]
      session = URLSession(configuration: configuration)
      let client = APIClient(baseURL: origin, clientVersion: "1.0.0", session: session) {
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
      approvals = ApprovalCardRegistry(
        thread: thread, commands: commands, sync: sync, graph: graph,
        didFail: { _ in }, didContinue: {})
      connectors = ConnectorActionStore(
        service: commands.connectorActions, graph: graph, commands: commands, thread: thread,
        didContinue: {}, didFail: { _ in })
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
      let base = origin.absoluteString
      let token = "vm0_browser_user_action_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      let links = [
        "\(base)/ssh/authorize/75000000-0000-4000-8000-000000000001",
        "\(base)/vnc/authorize/75000000-0000-4000-8000-000000000002",
        "\(base)/browser/actions/\(token)?threadId=\(ChatCardGapsTransport.threadID)&callbackPrompt=Continue+after+sign+in",
        "\(base)/browsers/\(ChatCardGapsTransport.threadID)",
        "\(base)/banking/access?reason=Inspect+recent+cloud+invoices&threadId=\(ChatCardGapsTransport.threadID)&callbackPrompt=Continue+banking+check",
        "https://app.link.com/approve/sp_preview_123",
        "\(base)/subscriptions/75000000-0000-4000-8000-000000000009/reset?idempotencyKey=75000000-0000-4000-8000-000000000010",
        "\(base)/?settings=billing&billingView=plans",
        "[release-bundle.zip](\(base)/artifacts/previewzip.zip)"
      ]
      cardsMessage = links.joined(separator: "\n\n")
      approvals.activate()
    }

    func close() {
      approvals.close()
      artifacts.close()
      session.invalidateAndCancel()
      ChatCardGapsTransport.retire(host: host)
    }
  }

  private final class ChatCardGapsTransport: URLProtocol, @unchecked Sendable {
    static let threadID = "75000000-0000-4000-8000-000000000000"
    private static let states = Mutex<[String: [String: String]]>([:])

    static func retire(host: String) { _ = states.withLock { $0.removeValue(forKey: host) } }

    override static func canInit(with request: URLRequest) -> Bool {
      request.url?.host()?.hasSuffix(".card-gaps.invalid") == true
    }

    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
      guard let url = request.url, let host = url.host() else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      if url.path == "/artifacts/previewzip.zip" || url.path == "/download/previewzip.zip" {
        sendBinary(url: url, contentType: "application/zip", data: Self.sampleZipData())
        return
      }
      let json = responseJSON(for: url, host: host)
      sendJSON(url: url, body: json)
    }

    override func stopLoading() {}

    private func responseJSON(for url: URL, host: String) -> String {
      let path = url.path
      if let remote = remoteAccessResponseJSON(path: path, host: host) { return remote }
      return accountAndArtifactResponseJSON(path: path, host: host)
    }

    private func remoteAccessResponseJSON(path: String, host: String) -> String? {
      if path.hasPrefix("/api/ssh/authorizations/") {
        let id = String(path.split(separator: "/")[3])
        let status = Self.states.withLock { map -> String in
          if request.httpMethod == "POST" {
            map[host, default: [:]][id] = path.hasSuffix("/revoke") ? "revoked" : "approved"
          }
          return map[host]?[id] ?? "pending"
        }
        return """
          {"id":"\(id)","chatThreadId":"\(Self.threadID)",
          "connectionId":"75000000-0000-4000-8000-000000000011",
          "displayName":"staging Mac","username":"staging","host":"mac.example.com","port":22,
          "reason":"Compile the iOS app and run lint and regression tests on staging Mac.",
          "status":"\(status)","requestExpiresAt":"2099-01-01T00:00:00Z",
          "enabled":\(status == "approved"),"continuationPending":false,
          "approvalBlockedReason":null,"requiredPermissions":[]}
          """
      }
      if path.hasPrefix("/api/vnc/authorizations/") {
        let id = String(path.split(separator: "/")[3])
        let status = Self.states.withLock { map -> String in
          if request.httpMethod == "POST" {
            map[host, default: [:]][id] = path.hasSuffix("/revoke") ? "revoked" : "approved"
          }
          return map[host]?[id] ?? "pending"
        }
        return """
          {"id":"\(id)","chatThreadId":"\(Self.threadID)",
          "connectionId":"75000000-0000-4000-8000-000000000012",
          "displayName":"design Mac Studio","host":"studio.example.com","port":5900,
          "reason":"Inspect iOS Simulator layout and capture Scheme A verification screenshots.",
          "status":"\(status)","requestExpiresAt":"2099-01-01T00:00:00Z",
          "enabled":\(status == "approved"),"continuationPending":false,
          "approvalBlockedReason":null,"requiredPermissions":[],
          "requiredSshHosts":[{"connectionId":"75000000-0000-4000-8000-000000000011","displayName":"staging Mac","enabled":true}]}
          """
      }
      if path.hasPrefix("/api/browser/user-actions/") {
        let token = String(path.split(separator: "/")[3])
        let state = Self.states.withLock { map -> String in
          if path.hasSuffix("/apply") { map[host, default: [:]][token] = "succeeded" }
          if path.hasSuffix("/cancel") { map[host, default: [:]][token] = "cancelled" }
          return map[host]?[token] ?? "pending"
        }
        return """
          {"requestToken":"\(token)","state":"\(state)","completedAt":null,
          "threadId":"\(Self.threadID)",
          "callbackIds":{"success":{"clientEventId":"75000000-0000-4000-8000-000000000021","chatThreadSortEventId":"75000000-0000-4000-8000-000000000022"},
          "cancellation":{"clientEventId":"75000000-0000-4000-8000-000000000023","chatThreadSortEventId":"75000000-0000-4000-8000-000000000024"}},
          "callbackDelivered":\(state != "pending"),"kind":"input",
          "title":"Sign in to Stripe Billing","reason":"Enter your billing credentials to download Q4 invoices.",
          "siteOrigin":"https://billing.stripe.com",
          "fields":[
            {"key":"email","label":"Work email","description":"Account used for Okou billing","fieldKind":"username","required":true,"control":{"tagName":"INPUT","inputType":"email"}},
            {"key":"password","label":"Password","fieldKind":"password","required":true,"control":{"tagName":"INPUT","inputType":"password"}}
          ]}
          """
      }
      if path.hasPrefix("/api/chat-threads/") && path.contains("/browser") {
        return """
          {"browser":{"threadId":"\(Self.threadID)","name":"Release verification",
          "status":"active","viewerUrl":"https://\(host)/browsers/\(Self.threadID)",
          "liveUrl":"https://\(host)/browsers/\(Self.threadID)","screenshotUrl":null,
          "timeoutMinutes":10,"idleExpiresAt":"2099-01-01T00:00:00Z",
          "suspendedAt":null,"suspensionReason":null,
          "createdAt":"2026-12-01T00:00:00Z","updatedAt":"2026-12-01T00:00:00Z"}}
          """
      }
      return nil
    }

    private func accountAndArtifactResponseJSON(path: String, host: String) -> String {
      if path.hasPrefix("/api/banking/") {
        return """
          {"connection":{"id":"75000000-0000-4000-8000-000000000031","status":"active",
          "accounts":[{"id":"75000000-0000-4000-8000-000000000032","name":"Operating Checking","institutionName":"Mercury","type":"checking","last4":"4821","repairRequired":false}],
          "repairInstitutions":[]},"session":null,"grant":null}
          """
      }
      if path == "/api/wallet/spend/status" {
        return "{\"status\":\"pending\"}"
      }
      if path.hasPrefix("/api/me/subscriptions/") {
        return """
          {"id":"75000000-0000-4000-8000-000000000009","type":"codex-oauth-token",
          "accountEmail":"ethan@okou.ai","planType":"pro","needsReconnect":false,
          "subscriptionResetSupported":true,"subscriptionResetCredits":2,
          "subscriptionUsage":{"fiveHour":{"remainingPercent":20,"resetAt":"2099-01-01T00:00:00Z"}}}
          """
      }
      if path == "/api/billing/status" {
        return "{\"canBuyCredits\":true,\"credits\":420.5,\"tier\":\"pro\"}"
      }
      if path == "/api/artifacts/by-url" {
        return """
          {"filename":"release-bundle.zip","contentType":"application/zip",
          "size":\(Self.sampleZipData().count),"preview":{"kind":"zip","imageUrl":null}}
          """
      }
      if path.hasPrefix("/api/artifact-references/") {
        return """
          {"url":"https://\(host)/download/previewzip.zip",
          "downloadUrl":"https://\(host)/download/previewzip.zip",
          "filename":"release-bundle.zip","contentType":"application/zip",
          "previewImageUrl":null,"expiresAt":null,"target":null}
          """
      }
      return "{}"
    }

    private func sendJSON(url: URL, body: String) {
      guard
        let response = HTTPURLResponse(
          url: url, statusCode: 200, httpVersion: "HTTP/1.1",
          headerFields: ["Content-Type": "application/json"])
      else { return }
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: Data(body.utf8))
      client?.urlProtocolDidFinishLoading(self)
    }

    private func sendBinary(url: URL, contentType: String, data: Data) {
      guard
        let response = HTTPURLResponse(
          url: url, statusCode: 200, httpVersion: "HTTP/1.1",
          headerFields: ["Content-Type": contentType])
      else { return }
      client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
      client?.urlProtocol(self, didLoad: data)
      client?.urlProtocolDidFinishLoading(self)
    }

    /// Builds a valid uncompressed (STORED) ZIP archive in memory for offline ZIP preview QA.
    static func sampleZipData() -> Data {
      let files: [(String, Data)] = [
        ("README.md", Data("# Release Bundle\n\nScheme A native approval sheets verified.\n".utf8)),
        ("metrics.csv", Data("card,height_pt,status\nSSH,81,verified\nVNC,81,verified\n".utf8)),
        ("config.json", Data("{\"scheme\":\"A\",\"capsule\":true}".utf8))
      ]
      var output = Data()
      var central = Data()
      for (name, content) in files {
        let nameData = Data(name.utf8)
        let localOffset = UInt32(output.count)
        let size = UInt32(content.count)
        // Local file header
        appendUInt32(&output, 0x0403_4b50)
        appendUInt16(&output, 20)
        appendUInt16(&output, 0)
        appendUInt16(&output, 0)  // stored
        appendUInt16(&output, 0)
        appendUInt16(&output, 0)
        appendUInt32(&output, 0)
        appendUInt32(&output, size)
        appendUInt32(&output, size)
        appendUInt16(&output, UInt16(nameData.count))
        appendUInt16(&output, 0)
        output.append(nameData)
        output.append(content)
        // Central directory header
        appendUInt32(&central, 0x0201_4b50)
        appendUInt16(&central, 20)
        appendUInt16(&central, 20)
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)  // stored
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)
        appendUInt32(&central, 0)
        appendUInt32(&central, size)
        appendUInt32(&central, size)
        appendUInt16(&central, UInt16(nameData.count))
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)
        appendUInt32(&central, 0)
        appendUInt32(&central, localOffset)
        central.append(nameData)
      }
      let centralOffset = UInt32(output.count)
      output.append(central)
      // End of central directory
      appendUInt32(&output, 0x0605_4b50)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt16(&output, UInt16(files.count))
      appendUInt16(&output, UInt16(files.count))
      appendUInt32(&output, UInt32(central.count))
      appendUInt32(&output, centralOffset)
      appendUInt16(&output, 0)
      return output
    }

    private static func appendUInt16(_ data: inout Data, _ value: UInt16) {
      data.append(UInt8(value & 0xff))
      data.append(UInt8((value >> 8) & 0xff))
    }

    private static func appendUInt32(_ data: inout Data, _ value: UInt32) {
      data.append(UInt8(value & 0xff))
      data.append(UInt8((value >> 8) & 0xff))
      data.append(UInt8((value >> 16) & 0xff))
      data.append(UInt8((value >> 24) & 0xff))
    }
  }
#endif
