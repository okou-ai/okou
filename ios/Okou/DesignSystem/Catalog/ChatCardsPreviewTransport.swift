#if DEBUG || STAGING
  import Foundation
  import Synchronization

  /// Isolated local HTTP fixture backing `ChatCardsGallery` (`.chat-cards.invalid` only).
  final class ChatCardsPreviewTransport: URLProtocol, @unchecked Sendable {
    static let threadID = "75000000-0000-4000-8000-000000000000"
    private static let states = Mutex<[String: [String: String]]>([:])

    private static let pictures = Mutex<[String: [String: Data]]>([:])

    static func install(images: [String: Data], host: String) {
      pictures.withLock { $0[host] = images }
    }

    static func retire(host: String) {
      _ = states.withLock { $0.removeValue(forKey: host) }
      _ = pictures.withLock { $0.removeValue(forKey: host) }
    }

    override static func canInit(with request: URLRequest) -> Bool {
      request.url?.host()?.hasSuffix(".chat-cards.invalid") == true
    }

    override static func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
      guard let url = request.url, let host = url.host() else {
        client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
        return
      }
      if url.path.hasPrefix("/download/"),
        let picture = Self.pictures.withLock({ $0[host]?[url.lastPathComponent] })
      {
        sendBinary(url: url, contentType: "image/png", data: picture)
        return
      }
      if url.path == "/artifacts/previewzip.zip" || url.path == "/download/previewzip.zip" {
        sendBinary(url: url, contentType: "application/zip", data: Self.sampleZipData())
        return
      }
      if sendLateSteerHistory(url) || sendGmailFailureIfNeeded(url: url, host: host) { return }
      let json = responseJSON(for: url, host: host)
      sendJSON(url: url, body: json)
    }

    override func stopLoading() {}

    private func responseJSON(for url: URL, host: String) -> String {
      let parts = url.path.split(separator: "/").map(String.init)
      guard parts.first == "api" else { return "{}" }
      let segments = Array(parts.dropFirst())
      if let action = accountConfirmationJSON(segments) { return action }
      if segments == ["chat", "search"] { return searchResponse(url) }
      if segments == ["workflows"] { return "[]" }
      if segments == ["artifacts", "catalog"] { return #"{"artifacts":[]}"# }
      if segments.count == 5, segments[0] == "chat-threads", segments[1] == Self.threadID,
        segments[2] == "inputs", UUID(uuidString: segments[3]) != nil, segments[4] == "status"
      {
        return """
          {"threadId":"\(Self.threadID)","eventId":"\(segments[3])","status":"unavailable",
           "input":null,"replacement":null,"runId":null,"terminal":null}
          """
      }
      if segments == ["chat", "events"], request.httpMethod == "POST" {
        return #"{"threadId":"\#(Self.threadID)"}"#
      }
      if let computer = computerAuthorizationResponseJSON(segments: segments, host: host) {
        return computer
      }
      if let existing = existingCardsResponseJSON(url: url, segments: segments, host: host) {
        return existing
      }
      if let remote = remoteAccessResponseJSON(segments: segments, host: host) { return remote }
      return accountAndArtifactResponseJSON(url: url, segments: segments, host: host)
    }

    /// Mirror the search API's UTF-16 hits on raw messages, including hidden card fields.
    private func searchResponse(_ url: URL) -> String {
      guard
        let keyword = URLComponents(url: url, resolvingAgainstBaseURL: false)?
          .queryItems?.first(where: { $0.name == "keyword" })?.value, !keyword.isEmpty
      else { return #"{"results":[]}"# }
      let messages = [
        """
        ```workflow-recap
        {"version":1,"workflowId":"75000000-0000-4000-8000-000000000801","name":"daily","displayName":"🗞️ 晨间简报","recap":{"steps":[{"title":"汇总简报","description":"Review overnight updates"}],"outputs":["Summary"],"mermaid":"flowchart LR; A[HiddenChart]-->B"}}
        ```
        """,
        """
        ```okou-options
        {"title":"📋 Choose a plan","options":[{"id":"Brief","label":"Brief","preview":"HiddenDraft"},{"id":"two","label":"Detailed","preview":"Internal sample"}],"actions":[{"type":"confirm","label":"Use it"}],"note":"Review today"}
        ```
        """,
        """
        ```json
        {"name":"SampleJSON","value":"Visible example"}
        ```
        """
      ]
      let term = Regex<Substring>(verbatim: keyword).ignoresCase()
      var results: [String] = []
      for (index, message) in messages.enumerated() {
        let ranges = message.ranges(of: term).map { match in
          let range = NSRange(match, in: message)
          return #"{"start":\#(range.location),"end":\#(NSMaxRange(range))}"#
        }
        guard !ranges.isEmpty, let data = try? JSONEncoder().encode(message),
          let content = String(bytes: data, encoding: .utf8)
        else { continue }
        results.append(
          """
          {"chatThreadId":"\(Self.threadID)","matchedMessage":{"chatThreadId":"\(Self.threadID)",
          "seqId":\(index + 1),"role":"assistant","createdAt":"2026-12-01T08:00:00Z",
          "content":\(content)},"matchedRanges":[\(ranges.joined(separator: ","))]}
          """)
      }
      return #"{"results":[\#(results.joined(separator: ","))]}"#
    }

    private func computerAuthorizationResponseJSON(segments: [String], host: String) -> String? {
      guard segments.count >= 3, segments[0] == "browser", segments[1] == "authorization-requests"
      else { return nil }
      let key = "browser-auth"
      let status = Self.states.withLock { map -> String in
        if request.httpMethod == "POST" {
          map[host, default: [:]][key] = "approved"
        }
        return map[host]?[key] ?? "pending"
      }
      let completion = status == "approved" ? "\"2026-12-01T08:00:00Z\"" : "null"
      return """
        {"id":"75000000-0000-4000-8000-000000000062","chatThreadId":"\(Self.threadID)",
        "expiresAt":"2099-01-01T00:00:00Z","completedAt":\(completion),
        "cloudBrowserEnabled":\(status == "approved")}
        """
    }

    private func existingCardsResponseJSON(url: URL, segments: [String], host: String) -> String? {
      if segments == ["mail", "drafts", "send"], request.httpMethod == "POST" {
        return mailDraftBatchSendJSON(host: host)
      }
      if segments.count >= 3, segments[0] == "mail", segments[1] == "drafts" {
        if Self.gmailDraftIDs.contains(segments[2]) {
          return gmailDraftJSON(
            id: segments[2], host: host, trash: segments.last == "trash-reviewed")
        }
        return mailDraftJSON(id: segments[2], isSend: segments.last == "send", host: host)
      }
      if segments.count == 4, segments[0] == "mail", segments[1] == "batches",
        segments[3] == "review"
      {
        return mailDraftBatchReviewNDJSON(host: host)
      }
      if segments.count == 3, segments[0] == "mail", segments[1] == "batches" {
        return mailDraftBatchJSON(host: host)
      }
      if segments == ["connector-permissions"] {
        let slug =
          URLComponents(url: url, resolvingAgainstBaseURL: false)?
          .queryItems?.first(where: { $0.name == "connectorSlug" })?.value ?? "github"
        return """
          {"target":{"kind":"builtin","connectorSlug":"\(slug)","customConnectorId":null},
          "grants":[]}
          """
      }
      if segments.count == 3, segments[0] == "connector-catalog", segments[2] == "permissions" {
        return permissionMetadataJSON(slug: segments[1])
      }
      if segments == ["connector-catalog", "github"] {
        return githubCatalogJSON()
      }
      if segments == ["connector-accounts", "connections"] {
        return "{\"connections\":[],\"nextCursor\":null,\"defaultConnection\":null}"
      }
      if segments == ["remote-devices", "directory"] {
        return """
          {"devices":[{"id":"75000000-0000-4000-8000-000000000051",
          "displayName":"Ethan’s MacBook Pro","accessAllowed":false,"accessExpiresAt":null,
          "connections":[
            {"id":"75000000-0000-4000-8000-000000000051","kind":"desktop","displayName":"MacBook Pro Desktop","lastSeenAt":"2026-12-01T08:00:00Z"}
          ]}]}
          """
      }
      if segments == ["chat-threads", Self.threadID, "metadata"] {
        return """
          {"id":"\(Self.threadID)","title":"Chat cards preview","selectedModel":null,
          "computerUseHostId":null,"cloudBrowserEnabled":true,"modelSettings":null,"serviceTier":null}
          """
      }
      return nil
    }

    // --chat-cards --gmail-drafts exercises the native review with no signed-in account.
    static let gmailDraftIDs = (44...46).map { "75000000-0000-4000-8000-0000000000\($0)" }

    private func gmailDraftJSON(id: String, host: String, trash: Bool) -> String {
      let status = Self.states.withLock { map -> String in
        if request.httpMethod == "POST" {
          map[host, default: [:]][id] = trash ? "deleted" : "sent"
        }
        return map[host]?[id] ?? "draft"
      }
      let subject: String
      let body: String
      let metadata: String
      switch id {
      case Self.gmailDraftIDs[0]:
        subject = "Friday walkthrough"
        body =
          "Hi Alex,\\n\\nCan we meet at 10 on Friday to walk through the new layout?\\n\\nThanks,\\nSam"
        metadata = #""gmailAttachmentMetadata":[],"#
      case Self.gmailDraftIDs[1]:
        subject = "Workshop agenda and materials"
        body = (1...12).map {
          "Session \($0)\\nWe’ll review the proposals, compare notes and leave time for questions."
        }.joined(separator: "\\n\\n")
        metadata =
          #""gmailAttachmentMetadata":[{"filename":"Agenda.pdf"},{"filename":"Floor plan.png"},{"id":"part-3"}],"#
      default:
        subject = "Train times"
        body = "The last train leaves at 8. Shall we take the earlier one?"
        metadata = ""
      }
      return """
        {"mailDraftId":"\(id)","mailDraft":{"provider":"gmail","from":"sam@example.invalid",
        "to":["alex@example.invalid"],"cc":[],"bcc":[],"subject":"\(subject)","body":"\(body)",
        "status":"\(status)","detailAvailable":true,"attachments":[],\(metadata)
        "gmailMessageId":"message-\(id)","gmailReview":"\(status == "deleted" ? "trashed" : "ready")"}}
        """
    }

    private func mailDraftJSON(id: String, isSend: Bool, host: String) -> String {
      let status = Self.states.withLock { map -> String in
        if request.httpMethod == "POST", isSend {
          map[host, default: [:]][id] = "sent"
        } else if request.httpMethod == "DELETE" {
          map[host, default: [:]][id] = "deleted"
        }
        return map[host]?[id] ?? "draft"
      }
      let outlook = id == "75000000-0000-4000-8000-000000000042"
      let provider = outlook ? "outlook" : "gmail"
      let sender = outlook ? "review@example.invalid" : "ethan@okou.ai"
      let link = outlook ? "\"https://outlook.office.com/mail/deeplink/compose/preview\"" : "null"
      return """
        {"mailDraft":{"provider":"\(provider)","from":"\(sender)","fromName":"Ethan Zhang",
        "to":["design@okou.ai","ios@okou.ai"],"cc":["pm@okou.ai"],"bcc":[],
        "subject":"iOS Chat Cards & Scheme A Approval Sheet Review",
        "body":"Hi team,\\n\\nAll iOS chat approval drawers now use Scheme A with inset grouped rows and a pinned concentric capsule CTA.\\n\\nBest,\\nEthan",
        "status":"\(status)","detailAvailable":true,"accessStatus":null,
        "attachments":[{"filename":"scheme-a-spec.pdf","size":245760}],
        "outlookWebLink":\(link),"gmailThreadId":null}}
        """
    }

    private func mailDraftBatchJSON(host: String) -> String {
      let members = [
        ("75000000-0000-4000-8000-000000000041", "gmail"),
        ("75000000-0000-4000-8000-000000000042", "outlook")
      ]
      .map { id, provider in
        let status = Self.states.withLock { $0[host]?[id] ?? "draft" }
        return "{\"mailDraftId\":\"\(id)\",\"provider\":\"\(provider)\",\"status\":\"\(status)\"}"
      }
      return "{\"title\":\"Batch email\",\"drafts\":[\(members.joined(separator: ","))]}"
    }

    private func mailDraftBatchReviewNDJSON(host: String) -> String {
      let members = [
        ("75000000-0000-4000-8000-000000000041", "gmail"),
        ("75000000-0000-4000-8000-000000000042", "outlook")
      ]
      return members.map { id, provider in
        let status = Self.states.withLock { $0[host]?[id] ?? "draft" }
        return """
          {"mailDraftId":"\(id)","draft":{"provider":"\(provider)","to":["design@okou.ai","ios@okou.ai"],"cc":["pm@okou.ai"],"bcc":[],"subject":"iOS Chat Cards & Scheme A Approval Sheet Review","accessStatus":"ready","status":"\(status)","detailAvailable":true}}
          """
      }.joined(separator: "\n") + "\n"
    }

    private func mailDraftBatchSendJSON(host: String) -> String {
      let ids = [
        "75000000-0000-4000-8000-000000000041",
        "75000000-0000-4000-8000-000000000042"
      ]
      Self.states.withLock { map in
        for id in ids { map[host, default: [:]][id] = "sent" }
      }
      let items = ids.map { id in
        "{\"mailDraftId\":\"\(id)\",\"outcome\":\"sent\"}"
      }
      return "{\"results\":[\(items.joined(separator: ","))]}"
    }

    private func permissionMetadataJSON(slug: String) -> String {
      if slug == "slack" {
        return """
          {"permissions":{"connectorSlug":"slack","label":"Slack",
          "permissions":[{"name":"message:write","description":"Post messages and thread replies in authorized Slack channels."}],
          "defaultPolicy":{"permissionDefault":"ask","permissionOverrides":null,"unknownPolicy":"ask"},
          "categories":null}}
          """
      }
      return """
        {"permissions":{"connectorSlug":"github","label":"GitHub",
        "permissions":[{"name":"pull_request:write","description":"Create and update pull requests in authorized repositories."}],
        "defaultPolicy":{"permissionDefault":"ask","permissionOverrides":null,"unknownPolicy":"ask"},
        "categories":null}}
        """
    }

    private func githubCatalogJSON() -> String {
      """
      {"connector":{"slug":"github","label":"GitHub","category":"Development",
      "permissionSummary":{"hasPermissions":false},
      "icon":{"url":"https://static.vm0.io/platform/views/zero-page/components/settings/icons/github-4a739019d805.svg","invertInDarkMode":true},
      "description":"Read repositories, create pull requests, and review CI checks.",
      "authMethods":[
        {"id":"oauth","label":"OAuth","description":"Sign in with your GitHub account.",
        "grantKind":"oauth","manualFields":[],"startOptions":[]},
        {"id":"pat","label":"Personal access token","description":"Connect with a fine-grained token.",
        "grantKind":"manual",
        "manualFields":[{"id":"token","label":"Personal access token","required":true,"placeholder":"github_pat_...","inputType":"password"}],
        "startOptions":[]}
      ],
      "connectNotice":"Connect GitHub to let Okou inspect pull requests and CI runs."}}
      """
    }

    private func remoteAccessResponseJSON(segments: [String], host: String) -> String? {
      if segments.count >= 3, segments[0] == "browser", segments[1] == "user-actions" {
        let token = segments[2]
        let state = Self.states.withLock { map -> String in
          if segments.last == "apply" { map[host, default: [:]][token] = "succeeded" }
          if segments.last == "cancel" { map[host, default: [:]][token] = "cancelled" }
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
      if segments.count >= 3, segments[0] == "chat-threads", segments[2] == "browser" {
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

    private func accountAndArtifactResponseJSON(url: URL, segments: [String], host: String)
      -> String
    {
      if segments.first == "banking" {
        let active = Self.states.withLock { map in
          if request.httpMethod == "POST" && segments == ["banking", "workspace", "grant"] {
            map[host, default: [:]]["banking"] = "active"
          } else if segments == ["banking", "workspace", "grant", "revoke"] {
            map[host]?["banking"] = nil
          }
          return map[host]?["banking"] == "active"
        }
        let grant =
          active
          ? """
          {"status":"active","accountIds":["75000000-0000-4000-8000-000000000032"],
          "purpose":"Inspect recent cloud invoices","expiresAt":null}
          """
          : "null"
        return """
          {"connection":{"id":"75000000-0000-4000-8000-000000000031","status":"active",
          "accounts":[{"id":"75000000-0000-4000-8000-000000000032","name":"Operating Checking","institutionName":"Mercury","type":"checking","last4":"4821","repairRequired":false}],
          "repairInstitutions":[]},"session":null,"grant":\(grant)}
          """
      }
      if segments == ["wallet", "spend", "status"] { return "{\"status\":\"pending\"}" }
      if segments.count >= 3, segments[0] == "me", segments[1] == "subscriptions" {
        return """
          {"id":"75000000-0000-4000-8000-000000000009","type":"codex-oauth-token",
          "accountEmail":"ethan@okou.ai","planType":"pro","needsReconnect":false,
          "subscriptionResetSupported":true,"subscriptionResetCredits":2,
          "subscriptionUsage":{"fiveHour":{"remainingPercent":20,"resetAt":"2099-01-01T00:00:00Z"}}}
          """
      }
      if segments == ["billing", "status"] {
        return "{\"canBuyCredits\":true,\"credits\":420.5,\"tier\":\"pro\"}"
      }
      if segments == ["artifacts", "by-url"] {
        let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems
        if let link = query?.first(where: { $0.name == "url" })?.value,
          let name = URL(string: link)?.lastPathComponent,
          let data = Self.pictures.withLock({ $0[host]?[name] })
        {
          return """
            {"filename":"\(name)","contentType":"image/png","size":\(data.count),
            "preview":{"kind":"image","imageUrl":null}}
            """
        }
        return """
          {"filename":"release-bundle.zip","contentType":"application/zip",
          "size":\(Self.sampleZipData().count),"preview":{"kind":"zip","imageUrl":null}}
          """
      }
      if segments.first == "artifact-references" {
        let name = url.lastPathComponent
        if Self.pictures.withLock({ $0[host]?[name] != nil }) {
          let address = "https://\(host)/download/\(name)"
          return """
            {"url":"\(address)","downloadUrl":"\(address)","filename":"\(name)","contentType":"image/png",
            "previewImageUrl":null,"expiresAt":null,"target":null}
            """
        }
        return """
          {"url":"https://\(host)/download/previewzip.zip",
          "downloadUrl":"https://\(host)/download/previewzip.zip",
          "filename":"release-bundle.zip","contentType":"application/zip",
          "previewImageUrl":null,"expiresAt":null,"target":null}
          """
      }
      return "{}"
    }

    private func sendJSON(url: URL, body: String, status: Int = 200) {
      guard
        let response = HTTPURLResponse(
          url: url, statusCode: status, httpVersion: "HTTP/1.1",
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

    static func sampleZipData() -> Data {
      let files: [(String, Data)] = [
        ("README.md", Data("# Release Bundle\n\nScheme A native approval sheets verified.\n".utf8)),
        ("metrics.csv", Data("card,height_pt,status\nDesktop,81,verified\n".utf8)),
        ("config.json", Data("{\"scheme\":\"A\",\"capsule\":true}".utf8))
      ]
      var output = Data()
      var central = Data()
      for (name, content) in files {
        let nameData = Data(name.utf8)
        let localOffset = UInt32(output.count)
        let size = UInt32(content.count)
        appendUInt32(&output, 0x0403_4b50)
        appendUInt16(&output, 20)
        appendUInt16(&output, 0)
        appendUInt16(&output, 0)
        appendUInt16(&output, 0)
        appendUInt16(&output, 0)
        appendUInt32(&output, 0)
        appendUInt32(&output, size)
        appendUInt32(&output, size)
        appendUInt16(&output, UInt16(nameData.count))
        appendUInt16(&output, 0)
        output.append(nameData)
        output.append(content)
        appendUInt32(&central, 0x0201_4b50)
        appendUInt16(&central, 20)
        appendUInt16(&central, 20)
        appendUInt16(&central, 0)
        appendUInt16(&central, 0)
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

  extension ChatCardsPreviewTransport {
    private func accountConfirmationJSON(_ segments: [String]) -> String? {
      if segments.count == 3, segments.prefix(2) == ["chat", "actions"] {
        let id = segments[2]
        let attempt = id.replacingOccurrences(of: "75000000-", with: "76000000-")
        let status = id.hasSuffix("4") ? "expired" : id.hasSuffix("5") ? "completed" : "pending"
        let target =
          id.hasSuffix("2")
          ? #"{"kind":"custom","customConnectorId":"75000000-0000-4000-8000-000000000010"}"#
          : id.hasSuffix("3") ? "null" : #"{"kind":"builtin","connectorSlug":"github"}"#
        return """
          {"actionId":"\(id)","schemaVersion":1,"threadId":"\(Self.threadID)",
           "request":{"actionType":"connector.authorize","arguments":{"attemptId":"\(attempt)"}},
           "dialog":{"title":"Connect account","description":"Review","details":[],"actions":[],
                     "connectorTarget":\(target)},
           "status":"\(status)","continued":false}
          """
      }
      if segments == ["custom-connectors", "75000000-0000-4000-8000-000000000010"] {
        return """
          {"id":"\(segments[1])","iconDataUrl":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAgUlEQVR4nO3WMQ7AIAwDQN7Q13bh7XTqUhUSm0CIFEuMOIdAastV7+a5SgISEBrwxgXwzVZAL1sAUpYCtFkCQGMKkIbMIESAtpxFDAFoKYPoAtgTofvOBbhfwRGPUFvODlcDRkNmhkMABIF0xvoYWdy5CeAPwfbE/SWzWglIgDvgAU1leYC8S7EDAAAAAElFTkSuQmCC"}
          """
      }
      return nil
    }
  }

  extension ChatCardsPreviewTransport {
    /// Opt-in failures for the three local drafts shown by --gmail-drafts.
    private func sendGmailFailureIfNeeded(url: URL, host: String) -> Bool {
      guard request.httpMethod == "POST", url.lastPathComponent == "send-reviewed",
        ProcessInfo.processInfo.arguments.contains("--gmail-send-failures")
      else { return false }
      let id = url.deletingLastPathComponent().lastPathComponent
      let message: String
      switch id {
      case Self.gmailDraftIDs[0]:
        message = "Gmail could not verify the draft. Review it in Gmail."
      case Self.gmailDraftIDs[1]:
        sendJSON(
          url: url,
          body: #"{"error":{"code":"CONFLICT","message":"This draft is no longer available"}}"#,
          status: 409)
        return true
      case Self.gmailDraftIDs[2]:
        // The next status check sees a send completed elsewhere.
        Self.states.withLock { $0[host, default: [:]][id] = "sent" }
        message = "This review expired or the message changed. Refresh it before continuing."
      default:
        return false
      }
      sendJSON(
        url: url, body: #"{"error":{"code":"BAD_REQUEST","message":"\#(message)"}}"#, status: 400)
      return true
    }
  }

  // --chat-cards --late-steer replays the four-millisecond confirmation race through ChatSync.
  extension ChatCardsPreviewTransport {
    static let showsLateSteer = ProcessInfo.processInfo.arguments.contains("--late-steer")

    private func sendLateSteerHistory(_ url: URL) -> Bool {
      guard Self.showsLateSteer, request.httpMethod == "GET",
        url.deletingLastPathComponent().pathComponents == [
          "/", "api", "chat-threads", Self.threadID
        ]
      else { return false }
      let prefix = "75000000-0000-4000-8000-00000000000"
      if url.lastPathComponent == "followup" {
        sendJSON(
          url: url,
          body: #"{"userEventId":"\#(prefix)5","followup":null,"status":"unavailable"}"#)
        return true
      }
      if url.lastPathComponent == "event-snapshot" {
        sendJSON(
          url: url,
          body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#,
          status: 404)
        return true
      }
      guard url.lastPathComponent == "event-rows" else { return false }
      let since = URLComponents(url: url, resolvingAgainstBaseURL: false)?
        .queryItems?.first { $0.name == "sinceSeqId" }?.value
      func prompt(_ text: String) -> String {
        #"{"userMessage":{"version":1,"parts":[{"type":"text","text":"\#(text)"}]}}"#
      }
      let question = prompt("Which train should I take?")
      let steer = prompt("Only nonstop trains, please.")
      func row(_ id: Int, _ time: String, _ type: String, _ payload: String, replaces: Int? = nil)
        -> String
      {
        let run = id == 1 || id == 3 ? "null" : "\"\(prefix)2\""
        let target = replaces.map { "\"\(prefix)\($0)\"" } ?? "null"
        return """
          {"id":"\(prefix)\(id)","seqId":\(id),"chatThreadId":"\(Self.threadID)",
           "createdAt":"2026-12-26T10:\(time)Z","eventType":"\(type)","runId":\(run),
           "revokesEventId":\(target),"payload":\(payload)}
          """
      }
      let rows = [
        row(1, "00:00.000", "input.prompt", question),
        row(2, "00:00.000", "input.prompt", question, replaces: 1),
        row(3, "00:03.019", "input.prompt", steer),
        row(4, "01:36.663", "output.message", #"{"content":"Take the 10:45 nonstop express."}"#),
        row(5, "01:36.667", "input.prompt", steer, replaces: 3),
        row(6, "01:37.119", "run.completed", "null")
      ]
      let tail = rows.dropFirst(max(0, Int(since ?? "") ?? 0)).joined(separator: ",")
      sendJSON(
        url: url,
        body: """
          {"rows":[\(tail)],"cursor":{"lastEventId":"\(prefix)6","lastSeqId":6},"hasMore":false}
          """)
      return true
    }
  }
#endif
