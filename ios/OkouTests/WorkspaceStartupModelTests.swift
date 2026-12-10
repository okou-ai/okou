import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceStartupModelTests: XCTestCase {
  func testUnavailableRealtimeDoesNotBlockHTTPAndRestartRevalidatesTheWorkspace() async throws {
    let deadline = ModelResponseGate()
    let indicatorsDeadline = ModelResponseGate()
    let switchArrival = ModelResponseGate()
    let fixture = WorkspaceStartupFixture()
    let workspace = fixture.workspace(
      modelBootstrap: WorkspaceReadBootstrap {
        await deadline.wait()
      },
      indicatorsBootstrap: WorkspaceReadBootstrap {
        await indicatorsDeadline.wait()
      })
    let models = Task.immediate { await workspace.newModelSelection.open() }
    let startup = Task.immediate {
      await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    }
    addTeardownBlock { @MainActor in
      let closing = workspace.close()
      deadline.open()
      indicatorsDeadline.open()
      switchArrival.open()
      models.cancel()
      startup.cancel()
      await models.value
      await startup.value
      await closing.value
    }
    await startup.value
    await models.value
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
    XCTAssertTrue(workspace.newModelSelection.canSend)
    XCTAssertEqual(fixture.modelRequests, fixture.expectedModelRequests(rounds: 1))
    XCTAssertEqual(
      fixture.history.requests.values.withLock {
        $0.filter { $0 == "GET /api/indicators" }.count
      }, 1)

    fixture.setRemoteModel("claude-model")
    let switchRequested = fixture.expectFeatureSwitchRequest(
      in: self, beforeRecording: switchArrival)
    let restarted = expectation(description: "The workspace restarts with the switch request held")
    let restart = Task {
      await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
      restarted.fulfill()
    }
    defer { restart.cancel() }
    await fulfillment(of: [restarted], timeout: 3)

    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    XCTAssertEqual(
      fixture.modelRequests, ["/api/v2/models": 2, "/api/feature-switches/enabled": 1])
    switchArrival.open()
    await restart.value
    await fulfillment(of: [switchRequested], timeout: 3)
    XCTAssertEqual(fixture.modelRequests, fixture.expectedModelRequests(rounds: 2))
    XCTAssertEqual(
      fixture.history.requests.values.withLock {
        $0.filter { $0 == "GET /api/indicators" }.count
      }, 2)
  }

  func testStartupReadsSettingsChangedWhileIndicatorsWerePending() async throws {
    let release = ModelResponseGate()
    defer { release.open() }
    let indicatorsPending = expectation(
      description: "Indicators are pending while startup resources refresh")
    let fixture = WorkspaceStartupFixture(beforeIndicatorsRead: {
      indicatorsPending.fulfill()
      await release.wait()
    })
    let workspace = fixture.workspace()
    await workspace.newModelSelection.open()
    let startup = Task {
      await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    }
    addTeardownBlock { @MainActor in
      release.open()
      startup.cancel()
      let closing = workspace.close()
      await startup.value
      await closing.value
    }
    await fulfillment(of: [indicatorsPending], timeout: 3)
    fixture.setRemoteModel("claude-model")
    workspace.requestRefresh(.modelPreference)
    try await waitForBusinessResult(watching: workspace.newModelSelection) {
      workspace.newModelSelection.selection.model == "claude-model"
    }
    release.open()
    await startup.value

    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
  }

  func testStartupPresentsMessagesWhileInitialModelReadIsPending() async throws {
    let release = ModelResponseGate()
    defer { release.open() }
    let began = expectation(description: "The initial model read is pending")
    let modelReads = Mutex(0)
    let fixture = WorkspaceStartupFixture(beforeModelRead: { path in
      guard path == "/api/v2/models" else { return }
      let count = modelReads.withLock { value in
        value += 1
        return value
      }
      if count == 1 {
        began.fulfill()
        await release.wait()
      }
    })
    let workspace = fixture.workspace(modelBootstrap: WorkspaceReadBootstrap())
    workspace.selectedThreadID = ConversationHistoryFixture.threadID
    let models = Task.immediate { await workspace.newModelSelection.open() }
    let startup = Task {
      await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    }
    addTeardownBlock { @MainActor in
      release.open()
      startup.cancel()
      let closing = workspace.close()
      models.cancel()
      await startup.value
      await models.value
      await closing.value
    }
    await fulfillment(of: [began], timeout: 3)
    try await waitForBusinessResult(
      watching: workspace.selectedConversationValue, in: workspace.graph
    ) { workspace.selectedConversation != nil }
    let selected = try XCTUnwrap(workspace.selectedConversation)
    try await waitForBusinessResult(watching: selected) { selected.messages.count == 2 }
    XCTAssertEqual(workspace.list.threads.map(\.id), [ConversationHistoryFixture.threadID])
    release.open()
    await startup.value
    await models.value
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
  }

  func testSubscriptionCatchUpStillReadsAChangeMissedDuringStartup() async throws {
    let fixture = WorkspaceStartupFixture()
    let workspace = fixture.workspace()
    defer { await workspace.close().value }
    await workspace.newModelSelection.open()
    let startupSwitchRequested = fixture.expectFeatureSwitchRequest(in: self)
    await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    await fulfillment(of: [startupSwitchRequested], timeout: 3)
    fixture.setRemoteModel("claude-model")

    let catchUpSwitchRequested = fixture.expectFeatureSwitchRequest(in: self)
    await workspace.refresh([.reconnected])

    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    await fulfillment(of: [catchUpSwitchRequested], timeout: 3)
    XCTAssertEqual(fixture.modelRequests, fixture.expectedModelRequests(rounds: 3))
  }

  func testRestartRevalidatesAnExistingWorkspaceConfiguration() async throws {
    let fixture = WorkspaceStartupFixture()
    let workspace = fixture.workspace()
    defer { await workspace.close().value }
    await workspace.newModelSelection.open()
    let startupSwitchRequested = fixture.expectFeatureSwitchRequest(in: self)
    await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    await fulfillment(of: [startupSwitchRequested], timeout: 3)
    fixture.setRemoteModel("claude-model")

    let restartSwitchRequested = fixture.expectFeatureSwitchRequest(in: self)
    await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")

    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    await fulfillment(of: [restartSwitchRequested], timeout: 3)
    XCTAssertEqual(fixture.modelRequests, fixture.expectedModelRequests(rounds: 3))
  }
}

/// Canonical HTTP responses for the real workspace startup and composer consumers.
final class WorkspaceStartupFixture: Sendable {
  let history: ConversationHistoryFixture
  private let state = WorkspaceStartupState()

  init(
    beforeModelRead: (@Sendable (String) async throws -> Void)? = nil,
    beforeIndicatorsRead: (@Sendable () async throws -> Void)? = nil,
    beforeRealtimeToken: (@Sendable () async throws -> Void)? = nil,
    realtimeToken: String? = nil,
    indicators: ChatHTTPFixture.Handler? = nil
  ) {
    let state = state
    history = ConversationHistoryFixture(
      count: 2,
      additional: { request in
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        let path = request.url!.path
        if var response = ModelHTTPFixtures.authenticatedWorkspaceRead(request) {
          var switchRequest: WorkspaceStartupState.SwitchRequest?
          if path == "/api/feature-switches/enabled" {
            switchRequest = state.nextFeatureSwitchRequest.withLock { next in
              defer { next = nil }
              return next
            }
          }
          await switchRequest?.beforeRecording?.wait()
          state.requests.withLock { $0[path, default: 0] += 1 }
          switchRequest?.recorded.fulfill()
          try await beforeModelRead?(path)
          if path == "/api/v2/models" {
            response.body = response.body.replacingOccurrences(
              of: "\"selectedModel\":\"codex-model\"",
              with: "\"selectedModel\":\"\(state.remoteModel.withLock { $0 })\"")
          }
          return response
        }
        switch path {
        case "/api/indicators":
          try await beforeIndicatorsRead?()
          return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
        case "/api/chat-drafts/composer",
          "/api/chat-threads/\(ConversationHistoryFixture.threadID)/composer-draft":
          return ChatHTTPResponse(
            body: #"{"revision":"0","document":null,"clientMutationId":null}"#)
        case "/api/realtime/token":
          try await beforeRealtimeToken?()
          if let realtimeToken { return ChatHTTPResponse(body: realtimeToken) }
          // Exercise startup's HTTP fallback without connecting the SDK to a live service.
          return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Fixture offline"}}"#)
        default: throw URLError(.unsupportedURL)
        }
      }, indicators: indicators)
  }

  @MainActor
  func workspace(
    modelBootstrap: WorkspaceReadBootstrap? = nil,
    indicatorsBootstrap: WorkspaceReadBootstrap? = nil,
    createRealtime: RealtimeService.ClientFactory? = nil
  ) -> WorkspaceStore {
    WorkspaceStore(
      client: history.http.client, webURL: history.http.baseURL, modelBootstrap: modelBootstrap,
      indicatorsBootstrap: indicatorsBootstrap,
      createRealtime: createRealtime)
  }

  var modelRequests: [String: Int] { state.requests.withLock { $0 } }

  // A warm model can publish before the new switch request is recorded.
  @MainActor
  func expectFeatureSwitchRequest(
    in owner: XCTestCase, beforeRecording gate: ModelResponseGate? = nil
  ) -> XCTestExpectation {
    let requested = owner.expectation(description: "The feature-switch request is recorded")
    state.nextFeatureSwitchRequest.withLock {
      $0 = (recorded: requested, beforeRecording: gate)
    }
    return requested
  }

  func setRemoteModel(_ value: String) { state.remoteModel.withLock { $0 = value } }

  func expectedModelRequests(rounds: Int) -> [String: Int] {
    ["/api/v2/models": rounds, "/api/feature-switches/enabled": rounds]
  }
}

private final class WorkspaceStartupState: Sendable {
  typealias SwitchRequest = (recorded: XCTestExpectation, beforeRecording: ModelResponseGate?)

  let remoteModel = Mutex("codex-model")
  let requests = Mutex<[String: Int]>([:])
  let nextFeatureSwitchRequest = Mutex<SwitchRequest?>(nil)
}
