import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatModelCommandTests: XCTestCase {
  func testFirstMessageKeepsItsChoiceWhenDefaultsChangeDuringCreation() async throws {
    for explicit in [false, true] {
      let model = explicit ? "claude-model" : "codex-model"
      let nextDefault = explicit ? "codex-model" : "claude-model"
      let gate = HTTPResponseGate()
      let creationStarted = expectation(description: "Creation captured \(model)")
      let changed = Mutex(false)
      let sends = Mutex<[Data]>([])
      let creations = Mutex<[Data]>([])
      let fixture = ChatHTTPFixture.api { request in
        let path = request.url!.path
        switch path {
        case "/api/chat-threads" where request.httpMethod == "POST":
          creations.withLock { $0.append(chatRequestBody(request)) }
          creationStarted.fulfill()
          await gate.wait()
          return ChatHTTPResponse(
            body:
              "{\"id\":\"\(ModelHTTPFixtures.threadID)\",\"createdAt\":\"2026-10-20T00:00:00Z\",\"selectedModel\":\"\(model)\"}"
          )
        case "/api/chat-threads/snapshot" where request.httpMethod == "GET":
          return ChatHTTPResponse(
            body: """
              {"chatThreads":[{"id":"\(ModelHTTPFixtures.threadID)","title":null,"selectedModel":"\(model)","createdAt":"2026-10-20T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z","sortAt":"2026-10-20T00:00:00Z"}],"latestEventId":null,"latestSeqId":null}
              """)
        case "/api/chat-threads/events" where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
        case "/api/indicators" where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"threads\":{}}")
        case "/api/chat/events" where request.httpMethod == "POST":
          sends.withLock { $0.append(chatRequestBody(request)) }
          return ChatHTTPResponse(body: "{\"threadId\":\"\(ModelHTTPFixtures.threadID)\"}")
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/connector-selections"
        where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"selections\":[]}")
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/event-snapshot"
        where request.httpMethod == "GET":
          return ChatHTTPResponse(
            status: 404,
            body:
              "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}"
          )
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/event-rows"
        where request.httpMethod == "GET":
          return try chatEventRowsResponse(request, threadID: ModelHTTPFixtures.threadID, rows: [])
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)" where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
        default:
          var response = try ModelHTTPFixtures.response(request)
          if path == "/api/v2/models", changed.withLock({ $0 }) {
            response.body = response.body.replacingOccurrences(
              of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"\(nextDefault)\"")
          }
          return response
        }
      }
      let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
      defer {
        gate.open()
        await workspace.close().value
        withExtendedLifetime(fixture) {}
      }
      await workspace.newModelSelection.open()
      if explicit {
        await workspace.newModelSelection.choose(model: model)
        await workspace.newModelSelection.choose(effort: "extra")
      }
      workspace.newChatDraft = "Use this selection for the very first message"
      let sendTask = Task { await workspace.sendNewChat() }
      await fulfillment(of: [creationStarted], timeout: 3)
      changed.withLock { $0 = true }
      await workspace.modelStore.refresh()
      XCTAssertEqual(workspace.newModelSelection.selection.model, model)
      gate.open()
      await sendTask.value
      // Sending also refreshes navigation; finish that owned HTTP read before retiring its fixture.
      await workspace.list.refresh(waitForCurrent: true)
      XCTAssertTrue(workspace.newChatDraft.isEmpty)
      XCTAssertEqual(workspace.selectedThreadID, ModelHTTPFixtures.threadID)
      let creation = try XCTUnwrap(
        JSONSerialization.jsonObject(with: XCTUnwrap(creations.withLock { $0.first }))
          as? [String: Any])
      let send = try XCTUnwrap(
        JSONSerialization.jsonObject(with: XCTUnwrap(sends.withLock { $0.first })) as? [String: Any]
      )
      XCTAssertEqual(creation["model"] as? String, model)
      XCTAssertEqual(creation["reasoningEffort"] as? String, explicit ? "extra" : nil)
      // Creation saved the choice on the chat, so the first message names no model.
      XCTAssertNil(send["model"])
      XCTAssertNil(send["runOptions"])
      XCTAssertEqual(workspace.modelStore.configuration?.preference.selectedModel, nextDefault)
      workspace.startNewChat()
      XCTAssertEqual(workspace.newModelSelection.selection.model, nextDefault)
    }
  }

  func testUncertainModelSaveAutomaticallyReadsBackBeforeAllowingSends() async throws {
    let gate = HTTPResponseGate()
    let saveStarted = expectation(description: "Save reached HTTP")
    let readbackStarted = expectation(description: "Automatic readback reached HTTP")
    let readback = HTTPResponseGate()
    let checking = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "POST",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/model-selection"
      {
        saveStarted.fulfill()
        await gate.wait()
        checking.withLock { $0 = true }
        return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Save unavailable\"}}")
      }
      if request.httpMethod == "GET",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/metadata",
        checking.withLock({ $0 })
      {
        readbackStarted.fulfill()
        await readback.wait()
      }
      return try ModelHTTPFixtures.response(request)
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource, thread: thread())
    defer {
      gate.open()
      readback.open()
      resource.close()
      selection.close()
    }
    await selection.open()
    XCTAssertTrue(selection.canSend)
    let save = Task { await selection.choose(model: "claude-model") }
    await fulfillment(of: [saveStarted], timeout: 3)
    XCTAssertFalse(selection.canSend)
    XCTAssertEqual(selection.selection.model, "codex-model")
    let sync = ChatSync(client: fixture.client)
    let conversation = ConversationStore(
      thread: thread(), sync: sync,
      commands: ChatCommands(client: fixture.client, sync: sync), graph: makeTestWorkspaceGraph(),
      webURL: fixture.baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: fixture.baseURL), isVisible: { false },
      didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {},
      modelSelection: selection)
    defer { conversation.close() }
    conversation.draft = "Keep this draft until model settings are confirmed"
    await conversation.send()
    XCTAssertEqual(conversation.draft, "Keep this draft until model settings are confirmed")
    XCTAssertTrue(conversation.pending.isEmpty)
    gate.open()
    await fulfillment(of: [readbackStarted], timeout: 3)
    XCTAssertFalse(selection.canSend)
    XCTAssertTrue(selection.uncertain)
    await conversation.send()
    XCTAssertTrue(conversation.pending.isEmpty)
    XCTAssertFalse(conversation.draft.isEmpty)
    readback.open()
    await save.value
    XCTAssertTrue(selection.canSend)
    XCTAssertEqual(selection.selection.model, "codex-model")
    XCTAssertNotNil(selection.error, "The readback confirms the requested change was not saved")
  }

  func testRetryAfterRestartLeavesModelSettingsToTheChat() async throws {
    let changed = Mutex(false)
    let sends = Mutex<[Data]>([])
    let fixture = ChatHTTPFixture.api { request in
      let path = request.url!.path
      switch path {
      case "/api/chat/events" where request.httpMethod == "POST":
        try requireChatEventTarget(request, threadID: ModelHTTPFixtures.threadID)
        let count = sends.withLock {
          $0.append(chatRequestBody(request))
          return $0.count
        }
        if count == 1 {
          return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Uncertain send\"}}")
        }
        return ChatHTTPResponse(body: "{\"threadId\":\"\(ModelHTTPFixtures.threadID)\"}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/composer-draft":
        if request.httpMethod == "PATCH" { return ChatHTTPResponse(status: 204, body: "") }
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        return ChatHTTPResponse(body: "{}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/connector-selections"
      where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"selections\":[]}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/event-snapshot"
      where request.httpMethod == "GET":
        return ChatHTTPResponse(
          status: 404,
          body:
            "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/event-rows"
      where request.httpMethod == "GET":
        return try chatEventRowsResponse(request, threadID: ModelHTTPFixtures.threadID, rows: [])
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/metadata"
      where request.httpMethod == "GET":
        let metadata =
          changed.withLock { $0 }
          ? ModelHTTPFixtures.metadata.replacingOccurrences(
            of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
          : ModelHTTPFixtures.metadata.replacingOccurrences(
            of: "\"serviceTier\":null", with: "\"serviceTier\":\"priority\"")
        return ChatHTTPResponse(body: metadata)
      default:
        return try ModelHTTPFixtures.response(request)
      }
    }
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let storage = ChatDraftStorage(
      scope: ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "org"),
      directory: directory)
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    defer { resource.close() }
    func conversation(_ selection: ChatModelSelectionStore) -> ConversationStore {
      let sync = ChatSync(client: fixture.client)
      return ConversationStore(
        thread: thread(), sync: sync, commands: ChatCommands(client: fixture.client, sync: sync),
        graph: makeTestWorkspaceGraph(),
        webURL: fixture.baseURL, messageMarkdown: MessageMarkdownCache(baseURL: fixture.baseURL),
        isVisible: { false }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {},
        modelSelection: selection, draftRepository: ChatDraftRepository(client: fixture.client),
        draftStorage: storage)
    }
    let firstSelection = ChatModelSelectionStore(models: resource, thread: thread())
    let first = conversation(firstSelection)
    await firstSelection.open()
    await first.composer.synchronize()
    first.draft = "Retry on the chat's current settings"
    await first.send()
    XCTAssertTrue(try XCTUnwrap(first.pending.first).needsRetry)
    first.close()
    changed.withLock { $0 = true }
    let nextSelection = ChatModelSelectionStore(models: resource, thread: thread())
    let reopened = conversation(nextSelection)
    defer { reopened.close() }
    await nextSelection.open()
    XCTAssertEqual(nextSelection.selection.model, "claude-model")
    XCTAssertEqual(sends.withLock { $0.count }, 1)
    await reopened.retry(try XCTUnwrap(reopened.pending.first))
    let attempts = sends.withLock { $0 }
    let bodies = try attempts.map {
      try XCTUnwrap(JSONSerialization.jsonObject(with: $0) as? [String: Any])
    }
    XCTAssertEqual(bodies.count, 2)
    XCTAssertEqual(
      bodies.first?["clientEventId"] as? String, bodies.last?["clientEventId"] as? String)
    // Neither attempt names a model. The retry runs on the chat's current settings, so a Fast
    // setting from before the change cannot conflict with the chat's new model.
    for body in bodies {
      XCTAssertNil(body["model"])
      XCTAssertNil(body["runOptions"])
    }
  }
}

@MainActor
final class ChatModelPreferenceTests: XCTestCase {
  func testTheSheetSavesItsDraftedModelEffortAndSpeedAsOneWrite() async throws {
    let writes = Mutex<[[String: String]]>([])
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "POST",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/model-selection"
      {
        let body = try XCTUnwrap(
          JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
        writes.withLock { $0.append(body.compactMapValues { $0 as? String }) }
        return ChatHTTPResponse(status: 204, body: "")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource, thread: thread())
    defer {
      selection.close()
      resource.close()
    }
    await selection.open()
    let configuration = try XCTUnwrap(resource.configuration)
    let unchanged = await selection.apply(selection.selection)
    XCTAssertTrue(unchanged)
    XCTAssertTrue(writes.withLock { $0.isEmpty })

    let faster = selection.selection.choosing(effort: "high", in: configuration)
      .choosing(fast: true, in: configuration)
    XCTAssertTrue(writes.withLock { $0.isEmpty })
    let savedFaster = await selection.apply(faster)
    XCTAssertTrue(savedFaster)
    let switched = selection.selection.choosing(model: "claude-model")
      .choosing(effort: "high", in: configuration)
    let savedSwitch = await selection.apply(switched)
    XCTAssertTrue(savedSwitch)
    XCTAssertEqual(
      writes.withLock { $0 },
      [
        ["model": "codex-model", "reasoningEffort": "high", "codexServiceTier": "fast"],
        ["model": "claude-model", "reasoningEffort": "high"]
      ])
    // A level the model does not offer, and Fast on a model without it, leave the draft as it was.
    XCTAssertEqual(switched.choosing(effort: "ultra", in: configuration), switched)
    XCTAssertNil(
      selection.selection.choosing(model: nil).choosing(fast: true, in: configuration).serviceTier)
  }

  func testFailedDefaultSaveKeepsCurrentChoiceAndPersonalDefaultSeparate() async throws {
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "PUT", request.url?.path == "/api/user-model-preference" {
        return ChatHTTPResponse(
          status: 503, body: "{\"error\":{\"message\":\"Preference save unavailable\"}}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource)
    defer {
      resource.close()
      selection.close()
    }
    await selection.open()
    await selection.choose(model: "claude-model")
    await selection.saveForFutureChats()
    XCTAssertNotNil(selection.error)
    XCTAssertTrue(selection.canSaveForFutureChats)
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertEqual(resource.configuration?.defaultSelection.model, "codex-model")
    selection.resetNewChat()
    XCTAssertEqual(selection.selection.model, "codex-model")
  }

  func testPlanRestrictionsAndMissingRoutesStayVisibleButCannotSend() async throws {
    let fixture = ChatHTTPFixture.api { request in
      var response = try ModelHTTPFixtures.response(request)
      if request.url?.path == "/api/v2/models" {
        response.body = response.body.replacingOccurrences(
          of: "\"provider\":\"codex\"",
          with: "\"provider\":\"codex\",\"availability\":\"plan_restricted\"")
      }
      return response
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource)
    let existing = ChatModelSelectionStore(models: resource, thread: thread())
    defer {
      existing.close()
      resource.close()
      selection.close()
    }
    for picker in [selection, existing] {
      await picker.open()
      let configuration = try XCTUnwrap(resource.configuration)
      let row = try XCTUnwrap(configuration.row(for: picker.selection))
      XCTAssertEqual(row.selectedModel, "codex-model")
      XCTAssertEqual(row.effectiveAvailability, "plan_restricted")
      XCTAssertFalse(row.isConfigurable)
      XCTAssertFalse(picker.canSend)
      XCTAssertTrue(configuration.efforts(for: picker.selection).isEmpty)
    }
    await selection.choose(model: nil)
    XCTAssertNil(selection.selection.model)
    XCTAssertTrue(selection.canSend)
  }
}

@MainActor
extension XCTestCase {
  fileprivate func thread() -> ChatThread {
    ChatThread(
      id: ModelHTTPFixtures.threadID,
      title: "Example", selectedModel: "codex-model", createdAt: Date(), updatedAt: Date(),
      sortAt: Date())
  }
}

/// The model sheet's single edits followed by Done, as the tests' shorthand.
extension ChatModelSelectionStore {
  func choose(model: String?) async {
    await apply(selection.choosing(model: model))
  }
  func choose(effort: String) async {
    guard let configuration = models.configuration else { return }
    await apply(selection.choosing(effort: effort, in: configuration))
  }
}
