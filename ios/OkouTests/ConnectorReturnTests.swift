import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ConnectorReturnTests: XCTestCase {
  private typealias API = ConnectorHTTPFixtures
  private let poll = HTTPResponseGate()
  private let action = ChatConnectorAction.configuration(target: .builtin("slack"), threadID: nil)
  private let ticket = String(repeating: "t", count: 43)

  func testExistingBrowserConfirmationKeepsTheAccountHintAndExactAttempt() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let path = "/actions/01aa2222-1111-4111-8111-333333333333"
    let url = origin.absoluteString + path
    let markdown = MessageMarkdownCache(baseURL: origin)
    let content = await markdown.content(
      for: "[Choose **Drive** account second@example.invalid](\(url))")
    let blocks = MessageActionBody.blocks(
      content, webURL: origin, threadID: storeThreadID)
    guard case .markdown(let hint) = blocks.first,
      case .chatAction(let actionID, let destination) = blocks.last
    else { return XCTFail("Expected an account hint followed by a browser confirmation") }
    XCTAssertEqual(String(hint.characters), "Choose Drive account second@example.invalid")
    XCTAssertEqual(destination.absoluteString, url)
    XCTAssertNil(hint.runs.first?.link)
    XCTAssertEqual(actionID.uuidString.lowercased(), "01aa2222-1111-4111-8111-333333333333")
  }

  func testStreamingConfirmationWaitsForTheEndOfABareURL() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let id = "01aa2222-1111-4111-8111-333333333333"
    let path = "/actions/\(id)"
    let url = try XCTUnwrap(URL(string: origin.absoluteString + path))
    let markdown = MessageMarkdownCache(baseURL: origin)
    func destination(_ source: String, streaming: Bool) async throws -> URL? {
      let plan = await markdown.renderPlan(
        for: source,
        context: .init(
          webURL: origin, action: .init(threadID: storeThreadID, isStreaming: streaming),
          artifacts: nil))
      guard case .group(let parts, _) = try XCTUnwrap(plan).root else {
        XCTFail("Expected a rendered reply")
        return nil
      }
      for case .chatAction(_, let destination) in parts { return destination }
      return nil
    }
    for source in [path, path + ".", url.absoluteString] {
      let partial = try await destination(source, streaming: true)
      XCTAssertNil(partial)
      let final = try await destination(source, streaming: false)
      XCTAssertEqual(final, url)
    }
    let terminated = try await destination(path + ". Next", streaming: true)
    XCTAssertEqual(terminated, url)
    let labeled = try await destination("[Choose Drive](\(url.absoluteString))", streaming: true)
    XCTAssertEqual(labeled, url)
  }

  func testGroupedApprovalRespectsRequiredReview() async throws {
    let id = try XCTUnwrap(UUID(uuidString: API.threadID))
    for required in [true, false] {
      let http = ChatHTTPFixture.api { request in
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/chat/actions/\(API.threadID)",
            query: ["details": "grouped"])
        else { throw URLError(.unsupportedURL) }
        return .init(
          body: """
            {"actionId":"\(API.threadID)","schemaVersion":1,"status":"pending","continued":false,
             "request":{"actionType":"remote.access"},
             "dialog":{"title":"Access","description":"Inspect","details":[],"reviewRequired":\(required),
               "groups":[{"type":"group","title":"Machines","previewCount":0,"items":[{"label":"Mac"}]}],
               "actions":[{"id":"approve","durations":["1h"]}]}}
            """)
      }
      let api = ChatActionClient(client: http.client, id: id, threadID: storeThreadID)
      let view = try await api.read()
      XCTAssertFalse(view.allowsInlineApproval)
      XCTAssertEqual(view.dialog.groups?.first?.items.first?.label, "Mac")
    }
  }

  func testPermissionDescriptionsUseOnlyTheRequestedService() async throws {
    let id = try XCTUnwrap(UUID(uuidString: API.threadID))
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat/actions/\(API.threadID)",
        query: ["details": "grouped"])
      {
        return .init(
          body: """
            {"actionId":"\(API.threadID)","schemaVersion":1,"status":"approved","continued":true,
             "request":{"actionType":"connector.permission",
               "arguments":{"items":[{"connectorSlug":"slack","permission":"files:read"}]}},
             "dialog":{"title":"Permissions","description":"Review","details":[],"actions":[],
               "groups":[{"type":"group","title":"github","previewCount":0,"items":[{"label":"files:read"}]}]}}
            """)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-catalog/slack/permissions")
      {
        return .init(
          body: """
            {"permissions":{"connectorSlug":"slack","label":"Slack",
             "permissions":[{"name":"files:read","description":"Read shared files."}],
             "defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}
            """)
      }
      XCTFail("Task context must not select a catalog")
      throw URLError(.unsupportedURL)
    }
    let api = ChatActionClient(client: http.client, id: id, threadID: storeThreadID)
    let view = try await api.read()
    let permission = try XCTUnwrap(view.permissions.first)
    let catalog = try await api.permissionMetadata(for: view, slug: permission.slug)
    XCTAssertEqual(catalog?.permissions.first?.name, permission.name)
    XCTAssertEqual(catalog?.permissions.first?.description, "Read shared files.")
    let other = try await api.permissionMetadata(for: view, slug: "github")
    XCTAssertNil(other)
  }

  func testConfirmationIconsReadOnlyTheAuthenticatedActionsTarget() async throws {
    let actionID = try XCTUnwrap(UUID(uuidString: API.threadID))
    let catalogReads = Mutex(0)
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat/actions/\(API.threadID)",
        query: ["details": "grouped"])
      {
        return .init(
          body: """
            {"actionId":"\(API.threadID)","schemaVersion":1,"status":"pending","continued":false,
             "request":{"actionType":"connector.authorize","arguments":{"attemptId":"\(API.attemptID)"}},
             "dialog":{"title":"Connect account","description":"Review","details":[],"actions":[],
               "connectorTarget":{"kind":"builtin","connectorSlug":"google-workspace-drive-mcp"}}}
            """)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-catalog/google-workspace-drive-mcp")
      {
        catalogReads.withLock { $0 += 1 }
        return .init(body: API.catalog(slug: "google-workspace-drive-mcp"))
      }
      XCTFail("Loading a logo must not start authorization")
      throw URLError(.unsupportedURL)
    }
    let chat = http.approvalConversation(threadID: storeThreadID)
    defer {
      chat.close()
      http.session.invalidateAndCancel()
    }
    let approvals = chat.approvals
    approvals.activate()
    let first = approvals.chatAction(id: actionID)
    let second = approvals.chatAction(id: actionID)
    for card in [first, second] {
      await card.load()
      let view = try XCTUnwrap(card.current.view)
      XCTAssertTrue(view.isConnectorAuthorization)
      XCTAssertNil(view.approval)
      let icon = try await approvals.stateStore.get(card.confirmationIcon).value
      guard case .catalog(let image) = icon else { return XCTFail("Expected the Drive logo") }
      XCTAssertEqual(image.url.lastPathComponent, "google-workspace-drive-mcp.svg")
    }
    XCTAssertEqual(catalogReads.withLock { $0 }, 1)
  }

  func testCustomConfirmationRejectsTheWrongConnectorAndSkipsExpiredTargets() async throws {
    let actionID = try XCTUnwrap(UUID(uuidString: API.threadID))
    for status in ["pending", "expired"] {
      let http = ChatHTTPFixture.api { request in
        if matchesChatRequest(
          request, method: "GET", path: "/api/chat/actions/\(API.threadID)",
          query: ["details": "grouped"])
        {
          return .init(
            body: """
              {"actionId":"\(API.threadID)","schemaVersion":1,"status":"\(status)","continued":false,
               "request":{"actionType":"connector.authorize","arguments":{"attemptId":"\(API.attemptID)"}},
               "dialog":{"title":"Connect account","description":"Review","details":[],"actions":[],
                 "connectorTarget":{"kind":"custom","customConnectorId":"\(API.accountID)"}}}
              """)
        }
        XCTAssertEqual(status, "pending")
        XCTAssertTrue(
          matchesChatRequest(
            request, method: "GET", path: "/api/custom-connectors/\(API.accountID)"))
        return .init(
          body: """
            {"id":"\(API.threadID)","iconDataUrl":"data:image/png;base64,iVBORw0KGgo="}
            """)
      }
      let api = ChatActionClient(client: http.client, id: actionID, threadID: storeThreadID)
      let view = try await api.read()
      let icon = try await api.confirmationIcon(for: view)
      XCTAssertNil(icon)
    }
  }

  func testRepairReviewsScopesForTheNamedAccountBeforeBrowserLaunch() async throws {
    let http = ChatHTTPFixture.api { request in
      let accountPath = "/api/connector-accounts/\(API.accountID)"
      if matchesChatRequest(
        request, method: "GET", path: accountPath,
        query: ["kind": "builtin", "connectorSlug": "slack"])
      {
        return .init(body: API.account(isDefault: false, label: "Personal", scopeMismatch: true))
      }
      if matchesChatRequest(
        request, method: "GET", path: "\(accountPath)/scope-diff", query: ["connectorSlug": "slack"]
      ) {
        let current = ["read:org"]
        let stored = ["repo"]
        return try .init(json: [
          "currentScopes": current, "storedScopes": stored,
          "addedScopes": current, "removedScopes": stored
        ])
      }
      if request.url?.path == "/api/connector-catalog/slack" {
        return .init(body: API.catalog(grantKind: "auth-code"))
      }
      XCTFail("Unexpected request before consent")
      throw URLError(.unsupportedURL)
    }
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: http.client), graph: makeTestWorkspaceGraph(),
      didContinue: { XCTFail("Cannot continue before consent") }, didFail: { XCTFail("\($0)") })
    defer { store.close() }
    store.activate(
      .configuration(target: .builtin("slack"), threadID: nil, connectionID: API.accountID))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    let flow = try XCTUnwrap(store.active)
    XCTAssertEqual(flow.status.account?.label, "Personal")
    XCTAssertFalse(flow.status.connected)
    XCTAssertTrue(flow.presentsForm)
    XCTAssertEqual(flow.scopeChanges?.addedScopes, ["read:org"])
    XCTAssertEqual(flow.scopeChanges?.removedScopes, ["repo"])
  }

  func testRepairUsesSavedMethodEvenWhenNewAccountsCanChooseAToken() async throws {
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(
        request, method: "GET", path: "/api/connector-accounts/\(API.accountID)",
        query: ["kind": "builtin", "connectorSlug": "slack"])
      {
        return .init(body: API.account(connected: false, isDefault: false))
      }
      if request.url?.path == "/api/connector-catalog/slack" {
        return .init(body: API.catalog(grantKind: "auth-code", withManualAlternative: true))
      }
      throw URLError(.unsupportedURL)
    }
    let service = ChatConnectorService(client: http.client)
    let repair = ChatConnectorAction.configuration(
      target: .builtin("slack"), threadID: nil, connectionID: API.accountID)
    let selected = try await service.status(repair)
    let reconnect = ConnectorAuthorizationFlow(action: repair, status: try XCTUnwrap(selected))
    XCTAssertEqual(reconnect.availableMethods.map(\.id), ["oauth"])
    XCTAssertTrue(reconnect.startsWithoutForm)
    let initial = try await service.status(action)
    let first = ConnectorAuthorizationFlow(action: action, status: try XCTUnwrap(initial))
    XCTAssertEqual(first.availableMethods.map(\.id), ["oauth", "token"])
    XCTAssertFalse(first.startsWithoutForm)
  }

  private func start() async throws -> ConnectorActionStore {
    let expected = ticket
    let submitted = Mutex(false)
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "POST", path: "/api/connectors/slack/oauth/start") {
        return .init(
          body: """
            {"authorizationUrl":"https://provider.invalid/oauth","oauthAttemptId":"\(API.attemptID)"}
            """)
      }
      if matchesChatRequest(request, method: "POST", path: "/api/connector-oauth/complete") {
        struct Return: Decodable {
          let attemptId: String
          let ticket: String
        }
        let body = try JSONDecoder().decode(Return.self, from: chatRequestBody(request))
        XCTAssertEqual(body.attemptId, API.attemptID)
        XCTAssertEqual(body.ticket, expected)
        submitted.withLock {
          XCTAssertFalse($0, "A repeated link cannot submit the grant twice")
          $0 = true
        }
        return .init(body: #"{"status":"success","username":null}"#)
      }
      if API.matchesBuiltinRead(
        request, path: "/api/connector-accounts/oauth-completions/\(API.attemptID)", slug: "slack")
      {
        guard submitted.withLock({ $0 }) else {
          return .init(status: 404, errorCode: "NOT_FOUND", message: "No receipt")
        }
        return .init(body: #"{"connectionId":"\#(API.accountID)"}"#)
      }
      guard
        let response = try API.response(
          request, connected: submitted.withLock { $0 }, grantKind: "auth-code")
      else { throw URLError(.unsupportedURL) }
      return response
    }
    let gate = poll
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: http.client), graph: makeTestWorkspaceGraph(),
      didContinue: {}, didFail: { XCTFail("\($0)") }, pollSleep: { _ in await gate.wait() })
    addTeardownBlock { @MainActor in
      store.close()
      gate.open()
    }
    store.activate(action)
    // The workspace graph publishes the attempt before its observable URL exists.
    try await waitForBusinessResult(watching: store) { store.active != nil }
    let flow = try XCTUnwrap(store.active)
    try await waitForBusinessResult { flow.browserURL != nil }
    return store
  }

  private func link(_ attempt: String) throws -> URL {
    let host = try XCTUnwrap(
      Bundle.main.object(forInfoDictionaryKey: "ConnectorCallbackHost") as? String)
    return try XCTUnwrap(
      URL(
        string:
          "https://\(host)/native/connector-authorization?attemptId=\(attempt)#ticket=\(ticket)"))
  }

  func testOnlyTheActiveAttemptCanConnectAndDuplicateLinksSubmitOnce() async throws {
    let store = try await start()
    store.receiveProviderReturn(try link(API.siblingID))
    XCTAssertNotNil(store.active?.browserURL)
    let url = try link(API.attemptID)
    store.receiveProviderReturn(url)
    store.receiveProviderReturn(url)
    poll.open()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(store.notices[action.id]?.message, String(localized: "Account connected."))
    XCTAssertEqual(store.notices[action.id]?.confirmed, true)
  }

  func testAttemptOnlyReturnWithoutAReceiptEndsAsCanceled() async throws {
    let store = try await start()
    let recovery = try XCTUnwrap(
      URL(string: "ai.okou.ios://connector-authorization/\(API.attemptID)"))
    store.receiveProviderReturn(recovery)
    poll.open()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(store.notices[action.id]?.message, String(localized: "Authorization canceled."))
    XCTAssertEqual(store.notices[action.id]?.confirmed, false)
  }

  func testLeavingTheWorkspaceDiscardsThePendingReturn() async throws {
    let store = try await start()
    let url = try link(API.attemptID)
    store.receiveProviderReturn(url)
    store.close()
    poll.open()
    store.receiveProviderReturn(url)
    XCTAssertNil(store.active)
    XCTAssertEqual(store.notices[action.id]?.message, String(localized: "Authorization canceled."))
    XCTAssertEqual(store.notices[action.id]?.confirmed, false)
  }

  func testStravaReturnDuringReceiptCancellationAllowsRetryAfterDenial() async throws {
    let reading = HTTPResponseGate()
    let release = HTTPResponseGate()
    let ticks = AsyncStream<Void>.makeStream()
    let denied = "Connector authorization cancelled"
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/connector-catalog/strava") {
        return .init(body: API.catalog(grantKind: "auth-code", slug: "strava"))
      }
      if matchesChatRequest(request, method: "POST", path: "/api/connectors/strava/oauth/start") {
        return .init(
          body: """
            {"authorizationUrl":"https://www.strava.com/oauth/mobile/authorize?state=opaque&response_type=code",
             "nativeAppAuthorization":{"provider":"strava"},"oauthAttemptId":"\(API.attemptID)"}
            """)
      }
      if API.matchesBuiltinRead(
        request, path: "/api/connector-accounts/oauth-completions/\(API.attemptID)", slug: "strava")
      {
        reading.open()
        await release.wait()
        return .init(status: 404, errorCode: "NOT_FOUND", message: "No receipt")
      }
      if matchesChatRequest(request, method: "POST", path: "/api/connector-oauth/complete") {
        return .init(body: #"{"status":"error","message":"\#(denied)"}"#)
      }
      throw URLError(.unsupportedURL)
    }
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: http.client), graph: makeTestWorkspaceGraph(),
      didContinue: { XCTFail("A denial must not continue the chat") },
      didFail: { XCTAssertEqual($0.localizedDescription, denied) },
      providerApplication: StravaApplication(),
      pollSleep: { _ in
        for await _ in ticks.stream { return }
      })
    defer {
      store.close()
      release.open()
      ticks.continuation.finish()
    }
    store.activate(.configuration(target: .builtin("strava"), threadID: nil))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    let flow = try XCTUnwrap(store.active)
    store.submit()
    ticks.continuation.yield(())
    await reading.wait()
    store.authorizationSceneChanged(isActive: false, isBackground: true)
    store.receiveProviderReturn(try link(API.attemptID))
    store.authorizationSceneChanged(isActive: true, isBackground: false)
    release.open()
    try await waitForBusinessResult { !flow.checking }
    ticks.continuation.yield(())
    try await waitForBusinessResult { flow.error != nil }
    XCTAssertEqual(flow.error, denied)
    XCTAssertTrue(flow.canSubmit)
  }
}

private struct StravaApplication: ConnectorProviderApplication {
  var dropboxAppKey: String? { nil }
  func supports(_ target: ChatConnectorTarget) -> Bool { target == .builtin("strava") }
  func authorize(_ request: ConnectorProviderRequest) async throws -> ConnectorProviderLaunch {
    .opened
  }
}
