import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RemoteConsentTests: XCTestCase {
  private let device = UUID().uuidString.lowercased()
  private let requestID = UUID().uuidString.lowercased()

  func testOnlyCanonicalCompletedApprovalLinksBecomeCards() throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let path = "/actions/" + requestID
    let absolute = origin.absoluteString + path
    let id = try XCTUnwrap(UUID(uuidString: requestID))
    let url = try XCTUnwrap(URL(string: absolute))
    func blocks(_ text: String, streaming: Bool = false) -> [MessageActionBody.Block] {
      MessageActionBody.blocks(
        AttributedString(text), webURL: origin, threadID: storeThreadID,
        permissionMember: nil, isStreaming: streaming)
    }
    XCTAssertEqual(blocks(path), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute), [.chatAction(id, url)])
    XCTAssertEqual(blocks(absolute, streaming: true), [.markdown(AttributedString(absolute))])
    for text in [
      "https://app.okou.ai.evil.test" + path, "https://user@app.okou.ai" + path,
      "." + path, absolute + "?duration=24h", absolute + "#allow", path + "/", "/actions/invalid",
      "/actions/00000000-0000-0000-0000-000000000000",
      "/chats/\(storeThreadID)?remoteConnectionApproval=\(device)&actionId=\(requestID)",
      "/mail/drafts/" + requestID, "/connectors/github/connect?threadId=" + storeThreadID,
      "/chats/\(storeThreadID)#gmail-attachment"
    ] {
      XCTAssertEqual(blocks(text), [.markdown(AttributedString(text))], text)
    }
  }

  private func review(
    projection: ConversationProjection, graph: CCState.Store, expectStatusRead: Bool
  ) throws -> RemoteDeviceApprovalStore {
    let computer = device
    let request = requestID
    let http = ChatHTTPFixture.api { call in
      if matchesChatRequest(call, method: "GET", path: "/api/remote-devices/directory") {
        return .init(
          body: """
            {"devices":[{"id":"\(computer)","displayName":"Office","connections":[],
            "services":[{"service":"exec","action":"allow","expiresAt":null},
            {"service":"forward","action":"ask","expiresAt":null}]}]}
            """)
      }
      guard expectStatusRead,
        matchesChatRequest(
          call, method: "GET", path: "/api/chat-threads/\(storeThreadID)/inputs/\(request)/status")
      else {
        XCTFail("A terminal receipt cannot grant access or send another input")
        throw URLError(.unsupportedURL)
      }
      return .init(
        body: """
          {"threadId":"\(storeThreadID)","eventId":"\(request)","status":"rejected",
          "input":{"eventId":"\(request)","seqId":1,"createdAt":"2026-11-01T12:00:00Z"},
          "replacement":{"eventId":"\(storeEventID(3))","seqId":3,"createdAt":"2026-11-01T12:00:02Z"},
          "runId":null,"terminal":null}
          """)
    }
    let url =
      "/chats/\(storeThreadID)?remoteConnectionApproval=\(device)&remoteService=control"
      + "&reason=Package&actionId=\(requestID)&callbackPrompt=Continue+packaging&threadId=\(storeThreadID)"
    let action = try XCTUnwrap(
      ChatRemoteDeviceApprovalAction.parse(url, webURL: http.baseURL, threadID: storeThreadID))
    let tasks = LifecycleTasks()
    let resources = RemoteDeviceResources(
      client: http.client, graph: graph, lifetime: CCState.State(true), lifecycleTasks: tasks,
      sleep: { _ in throw CancellationError() })
    let client = http.client
    let chat = ChatThread(
      id: storeThreadID, title: "Package", createdAt: .now, updatedAt: .now, sortAt: .now)
    let card = RemoteDeviceApprovalStore(
      action: action, resources: resources, graph: graph, thread: chat,
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      inputReceipts: projection.inputReceipts, didContinue: { XCTFail("Unexpected continuation") },
      didFail: { XCTFail("\($0)") }, didInteract: { _ in })
    addTeardownBlock { @MainActor in
      card.deactivate()
      resources.close()
      projection.close()
      await tasks.close().value
      http.session.invalidateAndCancel()
    }
    card.activate()
    return card
  }

  func testChatLinksKeepExternalDestinationsAndShowRetiredRequestsAsText() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let path = "/computer-use/shell/authorize/\(requestID)"
    let address = origin.absoluteString + path
    let external = "https://example.org\(path)"
    let markdown = "[Review](\(path)) \(address) [More](\(external))"
    let content = await MessageMarkdownCache(baseURL: origin).content(for: markdown)
    XCTAssertEqual(String(content.characters), "Review \(address) More")
    XCTAssertEqual(content.runs.compactMap { $0.link?.absoluteString }, [external])

    let text = "\(address) \(external)"
    let user = UserMessageInlineText.linkedText(
      for: .init(type: "text", text: text), webURL: origin)
    XCTAssertEqual(String(user.characters), text)
    XCTAssertEqual(user.runs.compactMap { $0.link?.absoluteString }, [external])
  }

  func testBankingGrantSavesOnlySelectedAccountsAndWaitsForContinue() async throws {
    let account = UUID().uuidString.lowercased()
    let other = UUID().uuidString.lowercased()
    let connection = UUID().uuidString.lowercased()
    let granted = Mutex(false)
    let prompts = Mutex<[String]>([])
    let http = ChatHTTPFixture.api { request in
      let save = matchesChatRequest(request, method: "POST", path: "/api/banking/workspace/grant")
      if save
        || matchesChatRequest(request, method: "GET", path: "/api/banking/access-requests/current")
      {
        if save {
          let body = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
          XCTAssertEqual(body["accountIds"], .array([.string(account)]))
          XCTAssertEqual(body["purpose"], .string("Budget"))
          XCTAssertEqual(body["duration"], .string("7d"))
          granted.withLock { $0 = true }
        }
        let grant =
          granted.withLock { $0 }
          ? #"{"status":"active","accountIds":["\#(account)"],"purpose":"Budget","expiresAt":null}"#
          : "null"
        return .init(
          body: """
            {"connection":{"id":"\(connection)","status":"active","accounts":[
            {"id":"\(account)","name":"Checking","institutionName":null,"type":"checking","last4":null,"repairRequired":false},
            {"id":"\(other)","name":"Savings","institutionName":null,"type":"savings","last4":null,"repairRequired":false}
            ],"repairInstitutions":[]},"session":null,"grant":\(grant)}
            """)
      }
      try requireChatEventTarget(request, threadID: storeThreadID)
      let event = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
      let prompt = try XCTUnwrap(event["prompt"]?.string)
      prompts.withLock { $0.append(prompt) }
      return .init(status: 201, body: #"{"threadId":"\#(storeThreadID)"}"#)
    }
    defer { http.session.invalidateAndCancel() }
    let link =
      "/banking/access?reason=Budget&threadId=\(storeThreadID)&callbackPrompt=Continue+budget"
    let action = try XCTUnwrap(
      ChatBankingAction.parse(link, webURL: http.baseURL, threadID: storeThreadID))
    let graph = makeTestWorkspaceGraph()
    let client = http.client
    let sync = ChatSync(client: client)
    let owner = ApprovalCardRegistry(
      thread: ChatThread(
        id: storeThreadID, title: "Budget", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: client, sync: sync), sync: sync, graph: graph,
      didFail: { XCTFail("\($0)") }, didContinue: {})
    defer { owner.close() }
    owner.activate()
    let card = owner.banking(action)
    let initial = try await graph.get(card.status).value
    XCTAssertTrue(initial.selectedAccountIDs().isEmpty)
    let selection = initial.selectedAccountIDs(edits: [account])
    await card.saveGrant(accountIDs: Array(selection), duration: .sevenDays)
    let confirmed = try await graph.get(card.status).value
    XCTAssertEqual(confirmed.selectedAccountIDs(), [account])
    XCTAssertTrue(prompts.withLock { $0.isEmpty })
    await card.continueChat()
    XCTAssertEqual(prompts.withLock { $0 }, ["Continue budget"])
  }

  func testWorkspaceBrowserAvailabilityStillRequiresChatApproval() async throws {
    let approved = Mutex(false)
    let id = requestID
    let path = "/api/browser/authorization-requests/\(id)"
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/connector-account-access") {
        return .init(body: "[]")
      }
      if matchesChatRequest(request, method: "GET", path: "/api/remotes/overview") {
        return .init(
          body: """
            {"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":true,
            "sshHosts":[],"vncHosts":[]}
            """)
      }
      if matchesChatRequest(request, method: "GET", path: path) {
        let completed = approved.withLock { $0 } ? #""2026-11-01T00:00:00Z""# : "null"
        return .init(
          body: """
            {"id":"\(id)","chatThreadId":"\(storeThreadID)","expiresAt":"2099-01-01T00:00:00Z",
            "completedAt":\(completed),"cloudBrowserEnabled":true}
            """)
      }
      guard matchesChatRequest(request, method: "POST", path: path + "/apply") else {
        throw URLError(.unsupportedURL)
      }
      approved.withLock { $0 = true }
      return .init(body: #"{"ok":true,"cloudBrowserEnabled":true}"#)
    }
    defer { http.session.invalidateAndCancel() }
    let graph = makeTestWorkspaceGraph()
    let client = http.client
    let sync = ChatSync(client: client)
    let commands = ChatCommands(client: client, sync: sync)
    for threadID in [nil, storeThreadID] {
      let composer = ComposerConnectorStore(
        service: ChatComposerAccess(client: client),
        authorizationService: commands.connectorActions,
        webURL: http.baseURL, graph: graph, threadID: threadID, didFail: { XCTFail("\($0)") })
      defer { composer.close() }
      await composer.refresh()
      XCTAssertEqual(composer.snapshot.remotes?.cloudBrowserAvailable, true)
    }

    let action = try XCTUnwrap(
      ChatComputerAuthorizationAction.parse(
        "/browser/authorize/\(id)", webURL: http.baseURL, threadID: storeThreadID))
    let chat = ChatThread(
      id: storeThreadID, title: "Trip", createdAt: .now, updatedAt: .now, sortAt: .now)
    let card = ComputerAuthorizationStore(
      action: action, thread: chat, commands: commands, sync: sync, graph: graph,
      didFail: { XCTFail("\($0)") }, didContinue: {})
    defer { card.close() }
    card.activate()
    let pending = try await card.read()
    XCTAssertEqual(pending.status, .pending)
    await card.approve()
    let confirmed = try await card.read()
    XCTAssertEqual(confirmed.status, .approved)
  }

  func testComputerAccessDoesNotOverrideARejectedContinuation() async throws {
    let graph = makeTestWorkspaceGraph()
    let projection = ConversationProjection(store: graph)
    let card = try review(projection: projection, graph: graph, expectStatusRead: true)
    let shown = try await graph.get(card.outcome).value
    XCTAssertEqual(shown, .rejected)
    await card.confirm(.allowed)
    let refreshed = try await graph.get(card.outcome).value
    XCTAssertEqual(refreshed, .rejected)
  }

  func testWithdrawingAnAcceptedContinuationOnAnotherDeviceRetiresTheButton() async throws {
    let graph = makeTestWorkspaceGraph()
    let projection = ConversationProjection(store: graph)
    let sent = ChatEvent(
      id: requestID, createdAt: .now, eventType: .inputPrompt,
      payload: .init(userMessage: .init(parts: [.init(type: "text", text: "Continue packaging")])))
    projection.confirmHistory(try ChatEventProjection.history(rows: [sent]))
    let card = try review(projection: projection, graph: graph, expectStatusRead: false)
    let before = try await graph.get(card.outcome).value
    XCTAssertEqual(before, .continued)
    let withdrawal = ChatEvent(
      id: storeEventID(9), revokesEventId: requestID, createdAt: .now, eventType: .controlRevoke,
      payload: nil)
    projection.confirmHistory(try ChatEventProjection.history(rows: [sent, withdrawal]))
    await card.confirm(.allowed)
    let after = try await graph.get(card.outcome).value
    XCTAssertEqual(after, .revoked)
  }

  func testMentionSuggestionsIncludeLinkedAndroidDevices() throws {
    let phoneID = UUID().uuidString.lowercased()
    let unlinkedID = UUID().uuidString.lowercased()
    let data = Data(
      """
      [
        {"id":"\(phoneID)","displayName":"Pixel","connections":[
          {"id":"\(phoneID)","kind":"android","displayName":"Pixel"}
        ]},
        {"id":"\(unlinkedID)","displayName":"Pixel Draft","connections":[]}
      ]
      """.utf8)
    let devices = try JSONDecoder().decode([ChatRemoteDevice].self, from: data)
    let source = ComposerMentionSource(threads: [])
    let suggestions = source.suggestions(for: "Pix", devices: devices)
    XCTAssertEqual(
      suggestions,
      [ComposerMentionSuggestion(referenceID: phoneID, title: "Pixel", kind: .computer)])
  }
}
