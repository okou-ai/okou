import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class SubmissionTests: XCTestCase {
  func testCreationPersistsTheChosenEffortAndTheClientAssignedProject() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat-threads")
      return try .createdThread(id: newThread, createdAt: fixtureDate)
    }
    let thread = try await api.commands.createThread(
      modelSelection: .init(model: "codex-model"), reasoningEffort: "high",
      projectID: fixtureThread, clientThreadID: newThread)
    let sent = try trace.single().fields()
    XCTAssertEqual(sent["model"]?.string, "codex-model")
    XCTAssertEqual(sent["reasoningEffort"]?.string, "high")
    XCTAssertEqual(sent["projectId"]?.string, fixtureThread)
    XCTAssertEqual(sent["clientThreadId"]?.string, thread.id)
    XCTAssertEqual(thread.projectId, fixtureThread)
  }

  func testFirstInputUsesGrokFastAndFollowUpInheritsTheThreadSelection() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      if matchesChatRequest(request, method: "GET", path: "/api/v2/models") {
        return .init(body: ModelHTTPFixtures.grokModels)
      }
      try request.require("POST", "/api/chat/events")
      let fields = try request.fields()
      let id = try XCTUnwrap(fields["clientThreadId"]?.string ?? fields["threadId"]?.string)
      return try .init(json: ["threadId": id, "createdAt": fixtureDate])
    }
    let input = try await api.commands.prepareFirstInput(
      text: "Hello", clientEventID: eventIdentity(1))
    let thread = try await api.commands.sendFirstInput(input)
    let first = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(first["model"]?.string, "grok-4.7")
    XCTAssertEqual(first["runOptions"]?["codexServiceTier"]?.string, "fast")
    XCTAssertEqual(first["runOptions"]?["reasoningEffort"]?.string, "xhigh")
    XCTAssertEqual(thread.serviceTier, "priority")

    _ = try await api.commands.send(thread: thread, text: "Continue")
    let next = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(next["threadId"]?.string, input.threadID)
    XCTAssertNil(next["model"])
    XCTAssertNil(next["runOptions"])
  }

  func testFirstMessageRetriesTheSameOperationAfterRelaunch() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      let id = try XCTUnwrap(req.fields()["clientThreadId"]?.string)
      if trace.all.count == 1 { throw URLError(.networkConnectionLost) }
      return try .init(json: ["threadId": id, "createdAt": fixtureDate])
    }
    let original = try await api.commands.prepareFirstInput(
      text: "  sunrise ", clientEventID: eventIdentity(7),
      modelSelection: .init(model: "codex-model", serviceTier: "priority"),
      reasoningEffort: "medium")
    let saved = try JSONEncoder().encode(original)
    do {
      _ = try await api.commands.sendFirstInput(original)
      XCTFail("Receipt was lost")
    } catch { XCTAssertEqual((error as? URLError)?.code, .networkConnectionLost) }
    let restored = try JSONDecoder().decode(ChatFirstInput.self, from: saved)
    let newChat = try await api.commands.sendFirstInput(restored)
    XCTAssertEqual(newChat.id, original.threadID)
    let attempts = trace.all.map(chatRequestBody)
    XCTAssertEqual(attempts.count, 2)
    XCTAssertEqual(attempts.first, attempts.last)
    let fields = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(fields["clientEventId"]?.string, eventIdentity(7))
    XCTAssertEqual(fields["prompt"]?.string, "sunrise")
    XCTAssertEqual(fields["destination"]?["kind"]?.string, "outside")
    XCTAssertEqual(fields["runOptions"]?["codexServiceTier"]?.string, "fast")
  }

  func testLateConfirmationLooksUpTheOriginalCoordinatesEvenAfterTheReplayWindow() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      let parts = try XCTUnwrap(req.url).pathComponents
      try req.require("GET", "/api/chat-threads/\(parts[3])/inputs/\(eventIdentity(3))/status")
      return .init(
        body: """
          {"status":"completed","threadId":"\(parts[3])","eventId":"\(eventIdentity(3))","replacement":{"createdAt":"\(fixtureDate)"}}
          """)
    }
    let operation = try await api.commands.prepareFirstInput(
      text: "Ready", clientEventID: eventIdentity(3), modelSelection: .init())
    XCTAssertTrue(operation.canReplay())
    XCTAssertFalse(operation.canReplay(at: Date.now.addingTimeInterval(8 * 86400)))
    let found = try await api.commands.observeFirstInput(operation)
    XCTAssertEqual(found?.id, operation.threadID)
    XCTAssertEqual(try trace.single().url?.pathComponents[3], operation.threadID)
  }

  func testAForeignFirstReceiptCannotNavigateToSomeoneElsesChat() async throws {
    let commands = ChatHTTPFixture.api { req in
      try req.require("POST", "/api/chat/events")
      return try .init(json: ["threadId": deletedThread])
    }.commands
    let submission = try await commands.prepareFirstInput(
      text: "Home", clientEventID: eventIdentity(6), modelSelection: .init())
    do {
      _ = try await commands.sendFirstInput(submission)
      XCTFail("Wrong destination accepted")
    } catch APIClientError.incompatibleData {
      XCTAssertNotEqual(submission.threadID, deletedThread)
    }
  }

  func testAReplyUsesTheExistingChatsModelAndComputerSettings() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return try .init(json: ["threadId": fixtureThread])
    }
    let receipt = try await api.commands.send(
      thread: sampleThread(), text: "  finish\n", clientEventID: eventIdentity(18),
      chatThreadSortEventID: eventIdentity(19), sourceRunID: fixtureRun)
    let post = try trace.single()
    let envelope = try JSONDecoder().decode(CapturedSend.self, from: chatRequestBody(post))
    XCTAssertEqual(envelope.threadId, fixtureThread)
    XCTAssertEqual(envelope.clientEventId, receipt.clientEventID)
    XCTAssertEqual(envelope.prompt, "finish")
    XCTAssertFalse(envelope.hasModelOverride || envelope.hasComputerAccessOverride)
    let fields = try post.fields()
    XCTAssertEqual(fields["sourceRunId"]?.string, fixtureRun)
    XCTAssertEqual(fields["chatThreadSortEventId"]?.string, eventIdentity(19))
  }

  func testOlderFirstInputReplaysItsSavedBrowserFieldsAndIdentities() async throws {
    let threadID = ChatProjects.operationID()
    let body = Data(
      """
      {"clientThreadId":"\(threadID)","destination":{"kind":"outside"},"model":null,
      "chatThreadEventId":"\(eventIdentity(1))","chatThreadSortEventId":"\(eventIdentity(2))",
      "clientEventId":"\(eventIdentity(3))","prompt":"visit","hasTextContent":true,
      "userMessage":{"version":1,"parts":[{"type":"text","text":"visit"}]},
      "computerUseHostId":null,"cloudBrowserEnabled":true}
      """.utf8)
    let saved = """
      {"threadID":"\(threadID)","eventID":"\(eventIdentity(3))","body":"\(body.base64EncodedString())",
      "selection":{},"access":{"cloudBrowserEnabled":true}}
      """
    let restored = try JSONDecoder().decode(ChatFirstInput.self, from: Data(saved.utf8))
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return try .init(json: ["threadId": threadID])
    }
    let thread = try await api.commands.sendFirstInput(restored)
    XCTAssertEqual(chatRequestBody(try trace.single()), body)
    XCTAssertEqual(thread.id, threadID)
    XCTAssertTrue(thread.cloudBrowserEnabled)
  }

  func testAFileOnlyMessageKeepsOneCopyOfAnAlreadyRestoredUpload() async throws {
    let file = ChatAttachment(
      id: eventIdentity(12), filename: "a.csv", contentType: "text/csv", size: 7)
    let doc = ChatDraftDocument(parts: [
      .object([
        "type": .string("file"), "fileId": .string(file.id),
        "filenameSnapshot": .string(file.filename), "contentType": .string(file.contentType)
      ])
    ])
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return try .init(json: ["threadId": fixtureThread])
    }
    _ = try await api.commands.send(
      threadID: fixtureThread, text: "", attachments: [file], document: doc)
    let sent = try trace.single().fields()
    XCTAssertEqual(sent["hasTextContent"], .bool(false))
    XCTAssertEqual(sent["userMessage"]?["parts"], .array(doc.parts))
    XCTAssertEqual(sent["prompt"]?.string, "(see attached files)")
  }

  func testAnUncertainSendIsResolvedFromHistoryBeforeAnotherPost() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.httpMethod == "POST" {
        try req.require("POST", "/api/chat/events")
        throw URLError(.timedOut)
      }
      return try conversationLog(
        req,
        rows: [
          eventJSON(seq: 1, type: "input.prompt", payload: userPayload("only once"))
        ])
    }
    let commands = api.commands
    let key = eventIdentity(1)
    do {
      _ = try await commands.send(threadID: fixtureThread, text: "only once", clientEventID: key)
      XCTFail("Missing acknowledgement")
    } catch ChatError.sendUncertain(let message) { XCTAssertFalse(message.isEmpty) }
    let result = try await commands.send(
      threadID: fixtureThread, text: "only once", clientEventID: key, reconciling: true)
    XCTAssertEqual(result.clientEventID, key)
    XCTAssertEqual(
      trace.all.compactMap { $0.url?.path }, ["/api/chat/events", snapshotPath, rowPath, rowPath])
  }

  func testPermissionFailureIsDefinitiveAndDoesNotStartRecovery() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return .init(status: 403, errorCode: "FORBIDDEN", message: "Not a member")
    }
    do {
      _ = try await api.commands.send(threadID: fixtureThread, text: "private")
      XCTFail("Missing access")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 403) }
    XCTAssertEqual(try trace.single().fields()["threadId"]?.string, fixtureThread)
  }

  func testStopRecallsBeforeInterruptingAndReturnsOnlyTheUnconfirmedTarget() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      if try req.fields()["interruptsRunId"] != nil {
        return .init(status: 409, errorCode: "CONFLICT", message: "Already closing")
      }
      return try .init(json: ["threadId": fixtureThread])
    }
    let recall = ChatStopEvent(.queued(eventIdentity(7)))
    let interrupt = ChatStopEvent(.run(fixtureRun))
    let failures = try await api.commands.stop(threadID: fixtureThread, events: [recall, interrupt])
    XCTAssertEqual(failures.map(\.event.id), [interrupt.id])
    let controls = try trace.all.map {
      try JSONDecoder().decode(CapturedControl.self, from: chatRequestBody($0))
    }
    XCTAssertEqual(controls.map(\.threadId), [fixtureThread, fixtureThread])
    XCTAssertEqual(controls.map(\.revokesEventId), [eventIdentity(7), nil])
    XCTAssertEqual(controls.map(\.interruptsRunId), [nil, fixtureRun])
  }

  func testExpiredSessionLeavesBothStopTargetsAvailableForTheOwner() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return .init(status: 401, errorCode: "UNAUTHORIZED", message: "Sign in again")
    }
    let pending = [ChatStopEvent(.queued(eventIdentity(9))), ChatStopEvent(.run(fixtureRun))]
    let failed = try await api.commands.stop(threadID: fixtureThread, events: pending)
    XCTAssertEqual(failed.map(\.event.id), pending.map(\.id))
    XCTAssertEqual(try trace.single().fields()["revokesEventId"]?.string, eventIdentity(9))
  }

  func testOnlyVisibleEventsAreAcknowledgedWhenTheServerHasAlreadyAdvanced() async throws {
    let history = try ChatEventProjection.history(rows: [
      ChatEvent(
        id: eventIdentity(20), runId: fixtureRun, createdAt: Date(timeIntervalSince1970: 1500),
        eventType: .runCompleted)
    ])
    let visible = try XCTUnwrap(history.readBoundary)
    let api = ChatHTTPFixture.api { req in
      try req.require(
        "POST", "/api/chat-threads/\(fixtureThread)/mark-read",
        query: ["throughEventId": eventIdentity(20)])
      return try .init(json: ["lastReadAt": fixtureDate])
    }
    let acknowledged = try await api.commands.markRead(threadID: fixtureThread, through: visible)
    XCTAssertEqual(acknowledged, visible.watermark)
  }
}
