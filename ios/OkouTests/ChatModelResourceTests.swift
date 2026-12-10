import CCState
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatModelResourceTests: XCTestCase {
  func testSettingsCanDiscoverSubscriptionsBeforeOpeningAChatOrConnectingAnAccount() async throws {
    let enabled = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/feature-switches/enabled" else {
        throw URLError(.unsupportedURL)
      }
      let value = enabled.withLock { $0 }
      return ChatHTTPResponse(
        body: value ? #"{"enabled":["subscriptionLinkingEntry"]}"# : #"{"enabled":[]}"#)
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await workspace.close().value }
    let resources = workspace.settingsResources
    let gate = workspace.modelStore.subscriptionLinkingEnabled
    workspace.prepareSettings()
    let initiallyEnabled = try await resources.store.get(gate).value
    XCTAssertFalse(initiallyEnabled)

    enabled.withLock { $0 = true }
    try resources.invalidate([.reconnected])
    let refreshed = try await resources.store.get(gate).value
    XCTAssertTrue(refreshed)
  }

  func testClosingWorkspaceBeforeAttachmentRetiresItsWaitingReads() async throws {
    let deadline = ModelResponseGate()
    let waiting = expectation(description: "The old workspace is waiting for subscriptions")
    let requests = Mutex<[String: Int]>([:])
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      requests.withLock { $0[path, default: 0] += 1 }
      return try ModelHTTPFixtures.response(request)
    }
    let workspace = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL,
      modelBootstrap: WorkspaceReadBootstrap {
        waiting.fulfill()
        await deadline.wait()
      })
    let pending = Task.immediate { await workspace.newModelSelection.open() }
    addTeardownBlock { @MainActor in
      let closing = workspace.close()
      deadline.open()
      pending.cancel()
      await pending.value
      await closing.value
    }
    await fulfillment(of: [waiting], timeout: 3)
    let closing = workspace.close()
    await pending.value
    XCTAssertNil(workspace.modelStore.configuration)
    XCTAssertEqual(requests.withLock { $0 }, [:])
    deadline.open()
    await closing.value

    let next = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await next.close().value }
    await next.newModelSelection.open()
    XCTAssertEqual(next.newModelSelection.selection.model, "codex-model")
    XCTAssertTrue(next.newModelSelection.canSend)
    XCTAssertEqual(requests.withLock { $0 }, initialRequests)
  }

  func testOverlappingComposersStartupAndUsageShareModelReads() async throws {
    for (reconnects, cancelsWaiter) in [(false, false), (true, false), (false, true)] {
      let gate = ModelResponseGate()
      defer { gate.open() }
      let began = expectation(
        description: "Initial model requests started, reconnect: \(reconnects)")
      began.expectedFulfillmentCount = 2
      let switchRequested =
        reconnects ? expectation(description: "The reconnect switch request is recorded") : nil
      let requests = Mutex<[String: Int]>([:])
      let fixture = ChatHTTPFixture { request in
        guard var result = ModelHTTPFixtures.authenticatedWorkspaceRead(request) else {
          throw URLError(.unsupportedURL)
        }
        let path = request.url!.path
        let count = requests.withLock { counts in
          counts[path, default: 0] += 1
          return counts[path, default: 0]
        }
        if count == 1 { began.fulfill() }
        if path == "/api/feature-switches/enabled", count == 2 { switchRequested?.fulfill() }
        if path == "/api/v2/models" { await gate.wait() }
        if reconnects && path == "/api/v2/models" && count > 1 {
          // This change happened before subscription restoration, so no notification arrives.
          result.body = result.body.replacingOccurrences(
            of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
        }
        return result
      }
      let models = ChatModelStore(
        client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
      let first = ChatModelSelectionStore(models: models)
      let second = ChatModelSelectionStore(models: models)
      defer {
        first.close()
        second.close()
        models.close()
      }
      let initial = Task.immediate { await first.open() }
      defer { initial.cancel() }
      await fulfillment(of: [began], timeout: 3)
      let anotherComposer = Task.immediate { await second.open() }
      let readiness: Task<Void, Never>? =
        reconnects ? Task.immediate { await models.refresh() } : nil
      defer {
        anotherComposer.cancel()
        readiness?.cancel()
      }
      if cancelsWaiter { anotherComposer.cancel() }
      gate.open()
      await initial.value
      await anotherComposer.value
      await readiness?.value
      XCTAssertEqual(first.selection.model, reconnects ? "claude-model" : "codex-model")
      XCTAssertEqual(second.selection.model, reconnects ? "claude-model" : "codex-model")
      XCTAssertEqual(models.configuration?.name("codex-model"), "Codex Example")
      if let switchRequested { await fulfillment(of: [switchRequested], timeout: 3) }
      let observed = requests.withLock { $0 }
      XCTAssertEqual(observed, initialRequests.mapValues { $0 * (reconnects ? 2 : 1) })
    }
  }

  func testRealtimeChangesReloadOnlyTheirModelResources() async throws {
    let requests = Mutex<[String: Int]>([:])
    let changed = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      requests.withLock { $0[path, default: 0] += 1 }
      var result = try ModelHTTPFixtures.response(request)
      if changed.withLock({ $0 }) && path == "/api/v2/models" {
        result.body = result.body.replacingOccurrences(
          of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
      }
      return result
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await workspace.close().value }
    await workspace.newModelSelection.open()
    changed.withLock { $0 = true }
    await workspace.refresh([.modelPreference])
    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    var expected = initialRequests
    expected["/api/v2/models"] = 2
    XCTAssertEqual(requests.withLock { $0 }, expected)
    await workspace.refresh([.runModels])
    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    XCTAssertEqual(
      workspace.modelStore.configuration?.name("claude-model"), "Claude Example")
    expected["/api/v2/models"] = 3
    let observed = requests.withLock { $0 }
    XCTAssertEqual(observed, expected)
  }

  func testTransientPreferenceFailureRetriesWithoutReloadingSuccessfulMetadata() async throws {
    let requests = Mutex<[String: Int]>([:])
    let fixture = ChatHTTPFixture { request in
      let response = try ModelHTTPFixtures.response(request)
      let path = request.url!.path
      let count = requests.withLock { counts in
        counts[path, default: 0] += 1
        return counts[path, default: 0]
      }
      if path == "/api/v2/models" && count == 1 {
        return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Try again\"}}")
      }
      return response
    }
    let models = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, readRetrySleep: { _ in }, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: models)
    defer {
      selection.close()
      models.close()
    }
    await selection.open()
    XCTAssertEqual(selection.selection.model, "codex-model")
    XCTAssertTrue(selection.canSend)
    var expected = initialRequests
    expected["/api/v2/models"] = 2
    let observed = requests.withLock { $0 }
    XCTAssertEqual(observed, expected)
  }

  func testModelSelectionLoadsOnlyItsRequiredResources() async throws {
    let requests = Mutex<[String: Int]>([:])
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      requests.withLock { $0[path, default: 0] += 1 }
      return try ModelHTTPFixtures.response(request)
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    await workspace.newModelSelection.open()
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
    XCTAssertEqual(requests.withLock { $0 }, initialRequests)
  }

  private var initialRequests: [String: Int] {
    ["/api/v2/models": 1, "/api/feature-switches/enabled": 1]
  }
}
