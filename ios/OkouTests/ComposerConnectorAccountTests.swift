import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComposerConnectorAccountTests: XCTestCase {
  private typealias FixtureData = ConnectorHTTPFixtures

  func testDenyInManagementRefreshesTheChatsMemberPolicy() async throws {
    let fixture = AccountPageFixture()
    let composer = await makeComposer(fixture)
    defer { composer.close() }
    let chat = try open(composer)
    await composer.refresh()
    let management = try open(composer, managesAccounts: true)
    await management.apply(.policy(FixtureData.siblingID, .deny))
    let current = try await chat.store.get(chat.page).value
    XCTAssertEqual(current.access.accounts.filter(\.enabled).map(\.id), [FixtureData.accountID])
    XCTAssertEqual(fixture.editedAccounts, [FixtureData.siblingID])
    let disabled = try await management.store.get(management.page).value
    XCTAssertEqual(
      disabled.policies.first { $0.connectionId == FixtureData.siblingID }?.enabled, false)
  }

  func testRejectedAccessChangeRequiresReadbackAndNeverReplaysTheWrite() async throws {
    let fixture = AccountPageFixture()
    fixture.backend.state.withLock { $0.rejectPolicyOnce = true }
    let composer = await makeComposer(fixture)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.apply(.policy(FixtureData.accountID, .deny))
    XCTAssertFalse(composer.canSend)
    await resources.apply(.policy(FixtureData.accountID, .deny))
    XCTAssertEqual(fixture.editedAccounts, [FixtureData.accountID])
    await resources.retry()
    let confirmed = try await resources.store.get(resources.page).value
    XCTAssertEqual(
      confirmed.access.accounts.filter(\.enabled).map(\.id),
      [FixtureData.accountID, FixtureData.siblingID])
    XCTAssertTrue(composer.canSend)
    XCTAssertEqual(fixture.editedAccounts, [FixtureData.accountID])
  }

  func testCustomAccountsKeepTheirOwnTargetAcrossPaginationAndAccessChanges() async throws {
    let fixture = AccountPageFixture(custom: true)
    let composer = await makeComposer(fixture)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.loadMore()
    let value = try await resources.store.get(resources.page).value
    XCTAssertEqual(value.accounts.map(\.id), [FixtureData.accountID, FixtureData.siblingID])
    await resources.apply(.policy(FixtureData.accountID, .deny))
    let selected = try await resources.store.get(resources.page).value
    XCTAssertEqual(selected.access.accounts.filter(\.enabled).map(\.id), [FixtureData.siblingID])
    XCTAssertTrue(
      fixture.pageRequests.allSatisfy {
        AccountPageFixture.query("customConnectorId", $0) == FixtureData.customID
      })
    XCTAssertEqual(fixture.editedAccounts, [FixtureData.accountID])
    let request = try XCTUnwrap(fixture.writes.last)
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
    let target = try XCTUnwrap(body["target"] as? [String: String])
    XCTAssertEqual(target, ["kind": "custom", "customConnectorId": FixtureData.customID])
  }

  private func makeComposer(_ fixture: AccountPageFixture) async
    -> ComposerConnectorStore
  {
    let composer = ComposerConnectorStore(
      service: ChatComposerAccess(client: fixture.http.client),
      authorizationService: ChatConnectorService(client: fixture.http.client),
      webURL: fixture.http.baseURL, graph: makeTestWorkspaceGraph(),
      threadID: FixtureData.threadID, didFail: { _ in })
    await composer.refresh()
    return composer
  }

  private func open(_ composer: ComposerConnectorStore, managesAccounts: Bool = false) throws
    -> ComposerConnectorAccountResources
  {
    let connector = try XCTUnwrap(composer.connectors.first)
    return try XCTUnwrap(composer.openAccounts(connector, managesAccounts: managesAccounts))
  }
}

/// Paginated HTTP in front of the existing stateful external account contract fixture.
final class AccountPageFixture: Sendable {
  private typealias FixtureData = ConnectorHTTPFixtures
  struct State: Sendable {
    var requests: [URLRequest] = []
  }
  final class ServerState: Sendable {
    private let value = Mutex(State())
    func withLock<T>(_ operation: (inout State) throws -> T) rethrows -> T {
      try value.withLock { try operation(&$0) }
    }
  }
  let state = ServerState()
  let backend: ConnectorAccessHTTPFixture
  let http: ChatHTTPFixture
  var pageRequests: [URLRequest] {
    state.withLock { $0.requests.filter { $0.url?.path == "/api/connector-accounts/connections" } }
  }
  var editedAccounts: [String] {
    writes.map { request in
      let id = request.url?.deletingLastPathComponent().lastPathComponent ?? ""
      XCTAssertEqual(request.httpMethod, "PUT")
      XCTAssertEqual(request.url?.path, "/api/connector-account-access/\(id)/policy")
      return id
    }
  }
  var writes: [URLRequest] {
    state.withLock {
      $0.requests.filter { ["PUT", "POST", "DELETE"].contains($0.httpMethod ?? "") }
    }
  }

  init(
    custom: Bool = false,
    before: @escaping @Sendable (URLRequest) async -> Void = { _ in }
  ) {
    var initial = ConnectorAccessHTTPFixture.State()
    initial.custom = custom
    initial.enabled[FixtureData.siblingID] = true
    let backend = ConnectorAccessHTTPFixture(initial: initial, onUnhandledRequest: { XCTFail($0) })
    self.backend = backend
    let state = state
    http = ChatHTTPFixture.api { request in
      var request = request
      request.httpBody = chatRequestBody(request)
      let path = request.url!.path
      if request.httpMethod == "GET",
        path == "/api/connector-accounts/\(FixtureData.accountID)/deletion-impact"
      {
        state.withLock { $0.requests.append(request) }
        await before(request)
        try Task.checkCancellation()
        return ChatHTTPResponse(
          body: """
            {"connectionId":"\(FixtureData.accountID)","explicitSelectionCount":0,"hasSibling":true}
            """)
      }
      if request.httpMethod == "GET", path == "/api/connector-accounts/connections" {
        guard Self.query("kind", request) == (custom ? "custom" : "builtin"),
          Self.query(custom ? "customConnectorId" : "connectorSlug", request)
            == (custom ? FixtureData.customID : "slack")
        else { throw URLError(.unsupportedURL) }
        let cursor = Self.query("cursor", request)
        let search = Self.query("search", request) ?? ""
        guard cursor == nil || (cursor == "second" && search.isEmpty) else {
          throw URLError(.unsupportedURL)
        }
        state.withLock { $0.requests.append(request) }
        await before(request)
        try Task.checkCancellation()
        let defaultID = backend.state.withLock { $0.defaultID }
        let first = FixtureData.account(
          custom: custom, isDefault: defaultID == FixtureData.accountID)
        let second = FixtureData.account(
          id: FixtureData.siblingID, custom: custom, isDefault: defaultID == FixtureData.siblingID,
          label: "Personal account")
        let defaultAccount =
          defaultID.map { $0 == FixtureData.accountID ? first : second } ?? "null"
        let values: [String]
        if !search.isEmpty {
          values = [("Work account", first), ("Personal account", second)].filter {
            $0.0.localizedCaseInsensitiveContains(search)
          }.map(\.1)
        } else {
          values = cursor == nil ? [first] : [second]
        }
        let next = search.isEmpty && cursor == nil ? #""second""# : "null"
        return ChatHTTPResponse(
          body:
            "{\"connections\":[\(values.joined(separator: ","))],\"defaultConnection\":\(defaultAccount),\"nextCursor\":\(next)}"
        )
      }
      var forwarded = request
      forwarded.url = URL(
        string: request.url!.path + (request.url!.query.map { "?" + $0 } ?? ""),
        relativeTo: backend.http.baseURL)!
      let (data, response) = try await backend.http.session.data(for: forwarded)
      state.withLock { $0.requests.append(request) }
      await before(request)
      try Task.checkCancellation()
      return ChatHTTPResponse(
        status: (response as! HTTPURLResponse).statusCode,
        body: try XCTUnwrap(String(data: data, encoding: .utf8)))
    }
  }

  static func query(_ name: String, _ request: URLRequest) -> String? {
    URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first {
      $0.name == name
    }?.value
  }
}
