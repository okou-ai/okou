import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

final class ConnectorPollingClock: Sendable {
  private struct Sleeper: Sendable {
    let duration: Duration
    let tick: AsyncStream<Void>.Continuation
  }
  private let sleepers = Mutex<[UUID: Sleeper]>([:])
  private let didSchedule: @Sendable (Duration) -> Void
  private let didCancel: @Sendable (Duration) -> Void

  init(
    didSchedule: @escaping @Sendable (Duration) -> Void,
    didCancel: @escaping @Sendable (Duration) -> Void = { _ in }
  ) {
    self.didSchedule = didSchedule
    self.didCancel = didCancel
  }

  func sleep(_ duration: Duration) async throws {
    try Task.checkCancellation()
    let id = UUID()
    let ticks = AsyncStream<Void>.makeStream()
    sleepers.withLock { $0[id] = Sleeper(duration: duration, tick: ticks.continuation) }
    defer {
      _ = sleepers.withLock { $0.removeValue(forKey: id) }
      ticks.continuation.finish()
      if Task.isCancelled { didCancel(duration) }
    }
    didSchedule(duration)
    for await _ in ticks.stream { break }
    try Task.checkCancellation()
  }

  func advance(_ duration: Duration) {
    let ready = sleepers.withLock { value in
      let ready = value.filter { $0.value.duration == duration }
      for id in ready.keys { value.removeValue(forKey: id) }
      return ready.values.map(\.tick)
    }
    for tick in ready {
      tick.yield(())
      tick.finish()
    }
  }
}

struct ConnectorCardHarness: View {
  let action: ChatConnectorAction
  let store: ConnectorActionStore
  var body: some View {
    // The authorization presentation reads the session Store the store writes to.
    StoreProvider(store.graph) {
      ConnectorActionCard(action: action, store: store, loadsState: false)
        .connectorAuthorization(store: store, failureTitle: "Unable to open connection")
    }
  }
}

@MainActor
extension XCTestCase {
  func descriptor(
    _ fixture: ChatHTTPFixture, reconnect: Bool = false, custom: Bool = false,
    callbackQuery: String = "Continue"
  ) throws -> ChatConnectorAction {
    let path =
      reconnect
      ? "/connectors/\(custom ? "custom:" + ConnectorHTTPFixtures.customID : "slack")/reconnect/\(ConnectorHTTPFixtures.accountID)"
      : "/connectors/\(custom ? "_internal" : "slack")/connect"
    return try XCTUnwrap(
      ChatConnectorAction.parse(
        path
          + "?threadId=\(ConnectorHTTPFixtures.threadID)&callbackPrompt=\(callbackQuery)",
        webURL: fixture.baseURL, threadID: ConnectorHTTPFixtures.threadID))
  }
  func store(
    _ fixture: ChatHTTPFixture,
    pollSleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    }
  ) -> ConnectorActionStore {
    let sync = ChatSync(client: fixture.client)
    let commands = ChatCommands(client: fixture.client, sync: sync)
    let thread = ChatThread(
      id: ConnectorHTTPFixtures.threadID, title: "Connector test",
      selectedModel: nil,
      createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast, pinnedAt: nil,
      pinOrder: nil, modelSettings: [:], serviceTier: nil, indicator: nil)
    return ConnectorActionStore(
      service: commands.connectorActions, graph: makeTestWorkspaceGraph(),
      commands: commands, thread: thread, didContinue: {},
      didFail: { _ in }, pollSleep: pollSleep)
  }
}

extension ConnectorHTTPFixtures {
  static func startsSession(_ request: URLRequest, route: String, connectionID: String? = nil)
    throws
    -> Bool
  {
    let path = "/api/connectors/slack/\(route)/sessions"
    guard matchesChatRequest(request, method: "POST", path: path) else { return false }
    struct Account: Decodable {
      let intent: String
      let connectionId: String?
    }
    struct Start: Decodable {
      let account: Account
      let authMethod: String
    }
    guard let body = try? JSONDecoder().decode(Start.self, from: chatRequestBody(request)),
      body.authMethod == "oauth", body.account.connectionId == connectionID,
      body.account.intent == (connectionID == nil ? "add" : "reconnect")
    else { throw URLError(.unsupportedURL) }
    return true
  }

  static func startsCustomAuthorization(_ request: URLRequest) throws -> Bool {
    let path = "/api/custom-connectors/\(customID)/oauth2/start"
    guard matchesChatRequest(request, method: "POST", path: path) else { return false }
    let body = try? JSONDecoder().decode(
      [String: [String: String]].self, from: chatRequestBody(request))
    guard body == ["account": ["intent": "add"]] else { throw URLError(.unsupportedURL) }
    return true
  }

  static func pollsDeviceSession(_ request: URLRequest) throws -> Bool {
    let path = "/api/connectors/slack/oauth/device/sessions/\(attemptID)/poll"
    guard matchesChatRequest(request, method: "POST", path: path) else { return false }
    guard
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
      body == ["sessionToken": "synthetic-session"]
    else { throw URLError(.unsupportedURL) }
    return true
  }

  static func externalSessionCode(_ request: URLRequest) throws -> String? {
    let path = "/api/connectors/slack/external-code/sessions/\(attemptID)/complete"
    guard matchesChatRequest(request, method: "POST", path: path) else { return nil }
    guard
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
      body["sessionToken"] == "synthetic-session", let code = body["code"]
    else { throw URLError(.unsupportedURL) }
    return code
  }

  static func requireCallback(_ request: URLRequest, prompt: String) throws {
    struct Callback: Decodable {
      let threadId: String
      let prompt: String
    }
    guard let event = try? JSONDecoder().decode(Callback.self, from: chatRequestBody(request)),
      event.threadId == threadID, event.prompt == prompt
    else { throw URLError(.unsupportedURL) }
  }
}
