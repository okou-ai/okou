import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatProjectStoreTests: XCTestCase {
  private static let project = "30000000-0000-4000-8000-000000000071"
  private static let thread = "30000000-0000-4000-8000-000000000001"

  func testExplicitRenameRetryKeepsItsIdentityAndPublishesTheConfirmedName() async throws {
    struct Server: Sendable {
      var name = "Launch"
      var writes: [String] = []
    }
    let server = Mutex(Server())
    let projectID = Self.project
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      }
      let record: @Sendable (String) -> String = { name in
        "{\"id\":\"\(projectID)\",\"name\":\"\(name)\",\"createdAt\":\"2026-11-09T01:00:00Z\",\"updatedAt\":\"2026-11-09T01:00:00Z\"}"
      }
      if request.httpMethod == "PATCH", request.url?.path == "/api/projects/\(projectID)" {
        let body = try JSONDecoder().decode(RenameBody.self, from: chatRequestBody(request))
        let fail = server.withLock {
          $0.writes.append(body.eventId)
          if $0.writes.count == 1 { return true }
          $0.name = body.name
          return false
        }
        if fail {
          return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Try again\"}}")
        }
        return ChatHTTPResponse(body: record(body.name))
      }
      guard request.httpMethod == "GET", request.url?.path == "/api/projects/snapshot" else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(
        body:
          "{\"latestEventId\":null,\"latestSeqId\":0,\"projects\":[\(record(server.withLock { $0.name }))]}"
      )
    }
    let resources = WorkspaceResources(
      client: fixture.client, sync: ChatSync(client: fixture.client), sleep: { _ in })
    let store = ChatProjectStore(
      client: fixture.client, resources: resources,
      sync: ChatSync(client: fixture.client), didFail: { _ in }, didChangeMembership: {})
    defer {
      store.close()
      resources.close()
    }
    await store.activate()
    let failed = await store.rename(Self.project, name: "Release")
    XCTAssertFalse(failed)
    XCTAssertEqual(store.projects.first?.name, "Launch")
    XCTAssertEqual(server.withLock { $0.writes.count }, 1)
    // The sidebar and the picker read the failure and the settled action from the graph.
    let afterFailure = try store.stateStore.get(store.presentation)
    XCTAssertNotNil(afterFailure.actionError)
    XCTAssertTrue(afterFailure.pending.isEmpty)
    XCTAssertEqual(afterFailure.projects.first?.name, "Launch")
    let saved = await store.rename(Self.project, name: "Release")
    XCTAssertTrue(saved)
    XCTAssertEqual(store.projects.first?.name, "Release")
    let writes = server.withLock { $0.writes }
    XCTAssertEqual(writes.count, 2)
    XCTAssertEqual(writes.first, writes.last)
    XCTAssertNil(store.actionError)
    XCTAssertEqual(
      try store.stateStore.get(store.presentation),
      ChatProjectStore.Presentation(projects: store.projects))
  }

  func testALateReadCannotOverwriteARenameOrItsPersistedConfirmation() async throws {
    struct Server: Sendable {
      var name = "Launch"
      var holdRead = false
    }
    let directory = CacheTestDirectory(owner: self)
    let projectID = Self.project
    let server = Mutex(Server())
    let gate = HTTPResponseGate()
    let began = expectation(description: "The older Project read is pending")
    let returned = expectation(description: "The older HTTP handler completed")
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
        let response = server.withLock { ($0.name, $0.holdRead) }
        if response.1 {
          server.withLock { $0.holdRead = false }
          began.fulfill()
          await gate.wait()
          returned.fulfill()
        }
        return try projectTail(request, name: response.0)
      }
      if request.httpMethod == "PATCH", request.url?.path == "/api/projects/\(projectID)" {
        let body = try JSONDecoder().decode(RenameBody.self, from: chatRequestBody(request))
        server.withLock { $0.name = body.name }
        return ChatHTTPResponse(body: projectRecord(name: body.name))
      }
      guard request.httpMethod == "GET", request.url?.path == "/api/projects/snapshot" else {
        throw URLError(.unsupportedURL)
      }
      return projectList(name: server.withLock { $0.name })
    }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "project-writer", workspaceID: "project-workspace")
    let workspace = WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: directory.cache(scope: scope))
    await workspace.projects.activate()
    server.withLock { $0.holdRead = true }
    let oldRead = Task { await workspace.projects.refresh() }
    addTeardownBlock { @MainActor in
      let closing = workspace.close()
      oldRead.cancel()
      gate.open()
      await oldRead.value
      await closing.value
    }
    await fulfillment(of: [began], timeout: 3)
    let renamed = await workspace.projects.rename(Self.project, name: "Release")
    XCTAssertTrue(renamed)
    gate.open()
    await fulfillment(of: [returned], timeout: 3)
    await oldRead.value
    XCTAssertEqual(workspace.projects.projects.first?.name, "Release")
    let reader = directory.cache(scope: scope)
    let committed = try await reader.loadProjects()
    XCTAssertEqual(committed?.first?.name, "Release")
    await reader.close()
  }

  func testWorkspaceCloseCancelsProjectIOAndRejectsFutureReads() async throws {
    let gate = HTTPResponseGate()
    let began = expectation(description: "Project HTTP read started")
    let cancelled = expectation(description: "Original Project HTTP read was cancelled")
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      }
      guard request.url?.path == "/api/projects/snapshot" else { throw URLError(.unsupportedURL) }
      began.fulfill()
      await withTaskCancellationHandler {
        await gate.wait()
      } onCancel: {
        cancelled.fulfill()
      }
      return projectList(name: "Retired project")
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    let pending = Task { await workspace.projects.activate() }
    defer {
      let closing = workspace.close()
      pending.cancel()
      gate.open()
      await pending.value
      await closing.value
    }
    let original = try workspace.projects.stateStore.get(workspace.projects.listValue)
    await fulfillment(of: [began], timeout: 3)
    let closing = workspace.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    await pending.value
    await closing.value
    guard case .failure = await original.result else {
      return XCTFail("A retired workspace must reject late Project success")
    }
    XCTAssertTrue(workspace.projects.projects.isEmpty)
    XCTAssertThrowsError(try workspace.projects.stateStore.get(workspace.projects.listValue))
  }

  func testDeletingAProjectClearsOnlyItsMatchingNewChatContextAndKeepsTheDraft() async throws {
    let projectID = Self.project
    let other = "30000000-0000-4000-8000-000000000072"
    let deleted = Mutex(Set<String>())
    let gate = HTTPResponseGate()
    let began = expectation(description: "The first deletion is pending")
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      }
      if request.httpMethod == "DELETE" {
        guard let url = request.url,
          url.path == "/api/projects/\(projectID)" || url.path == "/api/projects/\(other)"
        else { throw URLError(.unsupportedURL) }
        let id = url.lastPathComponent
        if id == projectID {
          began.fulfill()
          await gate.wait()
        }
        deleted.withLock { $0.insert(id) }
        return ChatHTTPResponse(status: 204, body: "")
      }
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        let records = [(projectID, "Launch"), (other, "Release")]
          .filter { id, _ in !deleted.withLock { $0.contains(id) } }
          .map { id, name in projectRecord(name: name, id: id) }
        return ChatHTTPResponse(
          body:
            "{\"latestEventId\":null,\"latestSeqId\":0,\"projects\":[\(records.joined(separator: ","))]}"
        )
      case "/api/chat-threads/snapshot":
        return ChatHTTPResponse(
          body: #"{"chatThreads":[],"latestEventId":null,"latestSeqId":null}"#)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    await workspace.projects.activate()
    workspace.startNewChat(projectID: Self.project)
    workspace.newChatDraft = "Keep this draft"
    let deleting = Task { await workspace.deleteProject(Self.project) }
    addTeardownBlock { @MainActor in
      let closing = workspace.close()
      deleting.cancel()
      gate.open()
      await deleting.value
      await closing.value
    }
    await fulfillment(of: [began], timeout: 3)
    workspace.startNewChat(projectID: other)
    gate.open()
    await deleting.value
    XCTAssertEqual(workspace.newChatProjectID, other)
    XCTAssertEqual(workspace.newChatDraft, "Keep this draft")

    await workspace.deleteProject(other)
    XCTAssertNil(workspace.newChatProjectID)
    XCTAssertEqual(workspace.newChatDraft, "Keep this draft")
    XCTAssertTrue(workspace.projects.projects.isEmpty)
  }

  func testDeniedProjectReadsRemainFailuresAndUpgradeRetiresWorkspaceReads() async throws {
    for status in [401, 403, 426] {
      let denied = Mutex(false)
      let fixture = ChatHTTPFixture.api { request in
        if request.httpMethod == "GET", request.url?.path == "/api/projects/events" {
          return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
        }
        guard request.url?.path == "/api/projects/snapshot" else { throw URLError(.unsupportedURL) }
        if denied.withLock({ $0 }) {
          return ChatHTTPResponse(status: status, body: #"{"error":{"message":"Denied"}}"#)
        }
        return projectList(name: "Confirmed project")
      }
      let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
      defer { await workspace.close().value }
      await workspace.projects.activate()
      denied.withLock { $0 = true }
      await workspace.projects.refresh()
      XCTAssertEqual(workspace.projects.projects.first?.name, "Confirmed project")
      if status == 426 {
        XCTAssertTrue(workspace.needsUpgrade)
        XCTAssertThrowsError(try workspace.projects.stateStore.get(workspace.projects.listValue))
      } else {
        let current = try workspace.projects.stateStore.get(workspace.projects.listValue)
        guard case .failure(let error) = await current.result else {
          return XCTFail("Cached names must not authorize a denied Project read")
        }
        XCTAssertEqual((error as? APIClientError)?.statusCode, status)
      }
    }
  }

  private func thread(_ id: String) -> ChatThread {
    ChatThread(id: id, title: id, createdAt: .now, updatedAt: .now, sortAt: .now)
  }

  private struct RenameBody: Decodable {
    let eventId: String
    let name: String
  }
}

private func projectRecord(
  name: String, id: String = "30000000-0000-4000-8000-000000000071"
) -> String {
  """
  {"id":"\(id)","name":"\(name)","createdAt":"2026-11-09T01:00:00Z","updatedAt":"2026-11-09T01:00:00Z"}
  """
}

private func projectList(name: String) -> ChatHTTPResponse {
  ChatHTTPResponse(
    body: "{\"latestEventId\":null,\"latestSeqId\":0,\"projects\":[\(projectRecord(name: name))]}")
}

private func projectTail(_ request: URLRequest, name: String) throws -> ChatHTTPResponse {
  let since = try listEventsCursor(request, path: "/api/projects/events")
  guard name != "Launch", since == 0 else {
    return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
  }
  return ChatHTTPResponse(
    body: """
      {"events":[{"id":"30000000-0000-4000-8000-000000000081","seqId":1,
      "projectId":"30000000-0000-4000-8000-000000000071","kind":"renamed",
      "name":"\(name)","createdAt":"2026-11-09T02:00:00Z"}],"hasMore":false}
      """)
}
