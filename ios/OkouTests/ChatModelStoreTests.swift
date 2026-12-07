import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

final class ModelResponseGate: Sendable {
  private let stream: AsyncStream<Void>
  private let continuation: AsyncStream<Void>.Continuation
  init() {
    let pair = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
    stream = pair.stream
    continuation = pair.continuation
  }
  func open() {
    continuation.yield(())
    continuation.finish()
  }
  func wait() async { for await _ in stream { return } }
}

@MainActor
final class ChatModelCommandTests: XCTestCase {

  func testClosedWorkspaceCannotPublishLateModelOrSubscriptionReads() async throws {
    let gate = ModelResponseGate()
    let began = expectation(description: "Old model read")
    let fixture = ChatHTTPFixture { request in
      if request.url?.path == "/api/v2/models" {
        began.fulfill()
        await gate.wait()
      }
      return try ModelHTTPFixtures.response(request)
    }
    let old = ChatModelStore(client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let refresh = Task { await old.refresh() }
    await fulfillment(of: [began], timeout: 3)
    old.close()
    gate.open()
    await refresh.value
    XCTAssertNil(old.configuration)
    XCTAssertTrue(old.subscriptions.accounts.isEmpty)
    let currentFixture = ChatHTTPFixture { request in
      try ModelHTTPFixtures.response(request)
    }
    let current = ChatModelStore(
      client: currentFixture.client, webURL: currentFixture.baseURL, didFail: { _ in })
    defer { current.close() }
    await current.refresh()
    XCTAssertEqual(current.configuration?.defaultSelection.model, "codex-model")
  }

  func testThreadAndPreferenceInvalidationsStaySeparateWithoutUsageReads() async throws {
    let changed = Mutex(false)
    let quotaReads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      if path == "/api/me/3rd-party-subscriptions" { quotaReads.withLock { $0 += 1 } }
      var response = try ModelHTTPFixtures.response(request)
      if changed.withLock({ $0 })
        && (path.hasSuffix("metadata") || path == "/api/v2/models")
      {
        response.body = response.body.replacingOccurrences(
          of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
      }
      return response
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await workspace.close().value }
    await workspace.modelStore.refresh()
    let existing = ChatModelSelectionStore(models: workspace.modelStore, thread: thread())
    defer { existing.close() }
    await existing.refresh()
    await workspace.newModelSelection.choose(effort: "max")
    changed.withLock { $0 = true }
    XCTAssertEqual(ChatInvalidation(notification: "userPreferenceChanged"), .modelPreference)
    XCTAssertEqual(ChatInvalidation(notification: "runModelsChanged"), .runModels)
    await workspace.refresh([.runModels, .modelPreference])
    XCTAssertEqual(existing.selection.model, "codex-model")
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
    await existing.refresh()
    XCTAssertEqual(existing.selection.model, "claude-model")
    workspace.newModelSelection.resetNewChat()
    XCTAssertEqual(workspace.newModelSelection.selection.model, "claude-model")
    XCTAssertEqual(quotaReads.withLock { $0 }, 0)
  }

  func testFirstMessageKeepsItsChoiceWhenDefaultsChangeDuringCreation() async throws {
    for explicit in [false, true] {
      let model = explicit ? "claude-model" : "codex-model"
      let nextDefault = explicit ? "codex-model" : "claude-model"
      let gate = ModelResponseGate()
      let creationStarted = expectation(description: "Creation captured \(model)")
      let changed = Mutex(false)
      let sends = Mutex<[Data]>([])
      let creations = Mutex<[Data]>([])
      let fixture = ChatHTTPFixture { request in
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
          return ChatHTTPResponse(
            body:
              "{\"rows\":[],\"cursor\":{\"lastEventId\":null,\"lastSeqId\":0},\"hasMore\":false}")
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)" where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"cancellationRecoveryPending\":false}")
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
    let gate = ModelResponseGate()
    let saveStarted = expectation(description: "Save reached HTTP")
    let readbackStarted = expectation(description: "Automatic readback reached HTTP")
    let readback = ModelResponseGate()
    let checking = Mutex(false)
    let fixture = ChatHTTPFixture { request in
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

  func testRemoteInvalidationDuringSaveReadsAgainAfterItsStaleConfirmation() async throws {
    let gate = ModelResponseGate()
    let saveStarted = expectation(description: "Save in flight before remote update")
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/model-selection"
      {
        guard
          let body = try JSONSerialization.jsonObject(with: chatRequestBody(request))
            as? [String: Any],
          body["model"] as? String == "claude-model"
        else { throw URLError(.unsupportedURL) }
        saveStarted.fulfill()
        await gate.wait()
        return ChatHTTPResponse(status: 204, body: "")
      }
      if request.httpMethod == "GET",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/metadata"
      {
        let count = reads.withLock {
          $0 += 1
          return $0
        }
        let body =
          count < 2
          ? ModelHTTPFixtures.metadata
          : ModelHTTPFixtures.metadata.replacingOccurrences(
            of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
        return ChatHTTPResponse(body: body)
      }
      return try ModelHTTPFixtures.response(request)
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource, thread: thread())
    defer {
      gate.open()
      resource.close()
      selection.close()
    }
    await selection.open()
    let save = Task { await selection.choose(model: "claude-model") }
    await fulfillment(of: [saveStarted], timeout: 3)
    await selection.refresh()
    XCTAssertFalse(selection.canSend)
    gate.open()
    await save.value
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertTrue(selection.canSend)
    XCTAssertEqual(reads.withLock { $0 }, 2)
  }

  func testRetryAfterRestartLeavesModelSettingsToTheChat() async throws {
    let changed = Mutex(false)
    let sends = Mutex<[Data]>([])
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      switch path {
      case "/api/chat/events" where request.httpMethod == "POST":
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
        return ChatHTTPResponse(
          body: "{\"rows\":[],\"cursor\":{\"lastEventId\":null,\"lastSeqId\":0},\"hasMore\":false}")
      case "/api/chat-threads/\(ModelHTTPFixtures.threadID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"cancellationRecoveryPending\":false}")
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
  func testOnlyChangedNewChatSettingsCanBecomeTheDefault() async throws {
    let writes = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "PUT" {
        writes.withLock { $0 += 1 }
      }
      return try ModelHTTPFixtures.response(request)
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource)
    let existing = ChatModelSelectionStore(models: resource, thread: thread())
    defer {
      selection.close()
      existing.close()
      resource.close()
    }
    XCTAssertFalse(selection.canSaveForFutureChats)
    await selection.open()
    await selection.saveForFutureChats()
    XCTAssertFalse(selection.canSaveForFutureChats)

    await existing.open()
    XCTAssertEqual(existing.effectiveEffort, "max")
    XCTAssertFalse(existing.canSaveForFutureChats)
    await existing.saveForFutureChats()

    await selection.choose(model: "claude-model")
    XCTAssertTrue(selection.canSaveForFutureChats)
    await selection.choose(effort: "high")
    await selection.choose(model: "codex-model")
    XCTAssertFalse(selection.canSaveForFutureChats)

    await selection.setFast(true)
    XCTAssertTrue(selection.canSaveForFutureChats)
    await selection.setFast(false)
    XCTAssertFalse(selection.canSaveForFutureChats)

    // Pi displays medium for the saved ultra preference; choosing medium explicitly
    // must still allow saving that distinct preference for future chats.
    await selection.choose(effort: "medium")
    XCTAssertTrue(selection.canSaveForFutureChats)
    selection.resetNewChat()
    XCTAssertFalse(selection.canSaveForFutureChats)
    XCTAssertEqual(writes.withLock { $0 }, 0)
  }

  func testTheSheetSavesItsDraftedModelEffortAndSpeedAsOneWrite() async throws {
    let writes = Mutex<[[String: String]]>([])
    let fixture = ChatHTTPFixture { request in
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

  func testDefaultSaveAvailabilityFollowsCrossDevicePreferenceChanges() async throws {
    let changed = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      var response = try ModelHTTPFixtures.response(request)
      if request.url?.path == "/api/v2/models", changed.withLock({ $0 }) {
        response.body = response.body.replacingOccurrences(
          of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
      }
      return response
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource)
    defer {
      selection.close()
      resource.close()
    }
    await selection.open()
    await selection.choose(model: "claude-model")
    XCTAssertTrue(selection.canSaveForFutureChats)
    changed.withLock { $0 = true }
    await resource.refresh([.modelPreference])
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertFalse(selection.canSaveForFutureChats)
    changed.withLock { $0 = false }
    await resource.refresh([.modelPreference])
    XCTAssertTrue(selection.canSaveForFutureChats)
  }

  func testFailedDefaultSaveKeepsCurrentChoiceAndPersonalDefaultSeparate() async throws {
    let fixture = ChatHTTPFixture { request in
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

  func testNewChatKeepsEachModelsEffortAndSavesDefaultOnlyOnExplicitAction() async throws {
    let writes = Mutex<[URLRequest]>([])
    let reads = Mutex<[String: Int]>([:])
    let savedPreference = Mutex<String?>(nil)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "PUT", request.url?.path == "/api/user-model-preference" {
        writes.withLock { $0.append(request) }
        let body = try XCTUnwrap(
          JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
        XCTAssertEqual(body["selectedModel"] as? String, "codex-model")
        XCTAssertEqual(body["serviceTier"] as? String, "priority")
        XCTAssertEqual((body["modelSettingsPatch"] as? [String: String])?["effort"], "max")
        let preference = ModelHTTPFixtures.preference.replacingOccurrences(
          of: "\"ultra\"", with: "\"max\""
        ).replacingOccurrences(of: "\"serviceTier\":null", with: "\"serviceTier\":\"priority\"")
        savedPreference.withLock { $0 = preference }
        return ChatHTTPResponse(body: preference)
      }
      let response = try ModelHTTPFixtures.response(request)
      reads.withLock { $0[request.url!.path, default: 0] += 1 }
      if request.url?.path == "/api/v2/models",
        let saved = savedPreference.withLock({ $0 })
      {
        return ChatHTTPResponse(
          body: ModelHTTPFixtures.userModels.replacingOccurrences(
            of: ModelHTTPFixtures.preference, with: saved))
      }
      return response
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    let selection = ChatModelSelectionStore(models: resource)
    defer {
      resource.close()
      selection.close()
    }
    await selection.open()
    XCTAssertEqual(selection.effectiveEffort, "medium")
    await selection.choose(effort: "max")
    await selection.setFast(true)
    await selection.choose(model: "claude-model")
    XCTAssertEqual(selection.effectiveEffort, "extra")
    await selection.choose(effort: "high")
    await selection.choose(model: "codex-model")
    XCTAssertEqual(selection.effectiveEffort, "max")
    await selection.setFast(true)
    XCTAssertEqual(selection.selection.modelSettings["claude-model"]?.effort, "high")
    XCTAssertTrue(writes.withLock { $0.isEmpty })
    await selection.open()
    XCTAssertTrue(writes.withLock { $0.isEmpty })
    let expectedReads = reads.withLock { $0 }
    await selection.saveForFutureChats()
    XCTAssertEqual(writes.withLock { $0.count }, 1)
    XCTAssertFalse(selection.canSaveForFutureChats)
    selection.resetNewChat()
    XCTAssertEqual(selection.selection.serviceTier, "priority")
    XCTAssertEqual(selection.effectiveEffort, "max")
    XCTAssertEqual(reads.withLock { $0 }, expectedReads)
  }

  func testPlanRestrictionsAndMissingRoutesStayVisibleButCannotSend() async throws {
    let fixture = ChatHTTPFixture { request in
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
  func setFast(_ fast: Bool) async {
    guard let configuration = models.configuration else { return }
    await apply(selection.choosing(fast: fast, in: configuration))
  }
}
