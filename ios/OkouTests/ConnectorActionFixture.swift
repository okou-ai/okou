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
