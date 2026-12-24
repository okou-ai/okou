import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ElicitationCardTests: XCTestCase {
  private let thread = "6184a033-9250-4c99-83b0-88ba02fce1a2"
  private let id = "09b9dff6-5539-44a8-bc04-0f35c1e8887d"
  private let web = URL(string: "https://app.okou.ai")!

  private func link(options: Int = 2) -> String {
    let values = (1...options).map { "\"choice-\($0)\"" }.joined(separator: ",")
    return link(
      id,
      schema: """
        {"type":"object","properties":{"decision":{"type":"string","enum":[\(values)]}},
         "required":["decision"]}
        """)
  }

  private func link(_ requestID: String, schema: String) -> String {
    let payload = """
      {"v":1,"source":"Example","message":"Review","requestedSchema":\(schema)}
      """
    return actionLink(requestID, payload: payload)
  }

  private func actionLink(_ requestID: String, payload: String) -> String {
    let encoded = Data(payload.utf8).base64EncodedString()
      .replacingOccurrences(of: "=", with: "")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "+", with: "-")
    return "\(web)/elicitation/\(requestID)?payload=\(encoded)&threadId=\(thread)"
  }

  func testAssistantMarkdownPromotesOnlyEligibleFormsAndKeepsSurroundingText() async throws {
    let cache = MessageMarkdownCache(baseURL: web)
    defer { cache.clear() }
    let url = link()
    let form = try XCTUnwrap(ChatElicitation(value: url, webURL: web, threadID: thread))
    XCTAssertEqual(form.inlineChoice?.id, "decision")
    let longer = try XCTUnwrap(
      ChatElicitation(value: link(options: 6), webURL: web, threadID: thread))
    XCTAssertNil(longer.inlineChoice)
    for source in ["Before \(url) after", "Before [Review](\(url)) after"] {
      let content = await cache.content(for: source)
      let blocks = MessageActionBody.blocks(
        content, webURL: web, threadID: thread, permissionMember: nil)
      XCTAssertEqual(blocks.count, 3)
      XCTAssertTrue(blocks.contains(.elicitation(form)))
      let wrongThread = MessageActionBody.blocks(
        content, webURL: web, threadID: id, permissionMember: nil)
      XCTAssertTrue(wrongThread.contains(.elicitation(nil)))
      let partial = MessageActionBody.blocks(
        content, webURL: web, threadID: thread, permissionMember: nil, isStreaming: true)
      XCTAssertFalse(partial.contains(.elicitation(form)))
    }
    for source in [
      "`\(url)`", "```\n\(url)\n```",
      url.replacingOccurrences(of: "app.okou.ai", with: "example.org")
    ] {
      let blocks = MessageActionBody.blocks(
        await cache.content(for: source), webURL: web, threadID: thread, permissionMember: nil)
      for block in blocks {
        guard case .markdown = block else { return XCTFail("Unexpected action") }
      }
    }
  }

  func testEditingNeverSendsAndRepeatedCardsSubmitOneEventWithBothRequestIDs() async throws {
    let scope = try setup()
    let card = scope.card
    let pending = try await card.graph.get(card.receipt).value
    XCTAssertFalse(pending)
    await card.respond(.accept)
    XCTAssertEqual(card.current.issues["decision"], .required)
    let field = try XCTUnwrap(card.form.inlineChoice)
    card.edit(field, value: .string("choice-2"))
    let repeated = try XCTUnwrap(scope.registry.elicitation(card.form))
    XCTAssertEqual(repeated.current.values[field.id], .string("choice-2"))
    let conflicting = try XCTUnwrap(
      ChatElicitation(value: link(options: 6), webURL: web, threadID: thread))
    XCTAssertNil(scope.registry.elicitation(conflicting))
    scope.registry.deactivate()
    await card.respond(.cancel)
    scope.registry.activate()
    XCTAssertEqual(card.current.values[field.id], .string("choice-2"))
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
    await repeated.respond(.accept)
    await card.respond(.decline)
    let prompts = scope.server.state.withLock { $0.prompts }
    XCTAssertTrue(card.current.submitted)
    XCTAssertFalse(scope.registry.isBusy)
    XCTAssertEqual(prompts.count, 1)
    XCTAssertTrue(try XCTUnwrap(prompts.first).contains(#""decision":"choice-2""#))
  }

  func testDraftIsSharedOnlyByLinksWithTheSamePayload() throws {
    let schema = #"{"type":"object","properties":{"Caf\u00e9":{"type":"string","title":"File"}}}"#
    let scope = try setup(schema: schema)
    let field = try XCTUnwrap(scope.card.form.fields.first)
    scope.card.edit(field, value: .string("report.pdf"))

    let path = String(link(id, schema: schema).dropFirst(web.absoluteString.count))
    let repeated = try XCTUnwrap(ChatElicitation(value: path, webURL: web, threadID: thread))
    let otherCard = try XCTUnwrap(scope.registry.elicitation(repeated))
    XCTAssertEqual(otherCard.current.values[field.id], .string("report.pdf"))
    otherCard.edit(field, value: .string("final.pdf"))

    // The labels look identical, but the provider expects a different wire key.
    let other = schema.replacingOccurrences(of: #"Caf\u00e9"#, with: #"Cafe\u0301"#)
    let conflict = try XCTUnwrap(
      ChatElicitation(value: link(id, schema: other), webURL: web, threadID: thread))
    XCTAssertNil(scope.registry.elicitation(conflict))
    XCTAssertEqual(scope.card.current.values[field.id], .string("final.pdf"))
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testBareFormStopsAtProseButPreservesTheEntireAuthoredDestination() async throws {
    let cache = MessageMarkdownCache(baseURL: web)
    defer { cache.clear() }
    let path = String(link().dropFirst(web.absoluteString.count))
    let form = try XCTUnwrap(ChatElicitation(value: path, webURL: web, threadID: thread))
    for (before, after) in [("请确认：", "，然后继续。"), ("（", "）"), ("Review (", ").")] {
      let content = await cache.content(for: before + path + after)
      let blocks = MessageActionBody.blocks(
        content, webURL: web, threadID: thread, permissionMember: nil)
      XCTAssertTrue(blocks.contains(.elicitation(form)))
      let surrounding = blocks.compactMap { block -> String? in
        guard case .markdown(let part) = block else { return nil }
        return String(part.characters)
      }
      XCTAssertEqual(surrounding, [before, after])
    }
    for source in ["[Review](\(path)。)", "\(path)&unexpected=1。", "https://other.invalid\(path)"] {
      let blocks = MessageActionBody.blocks(
        await cache.content(for: source), webURL: web, threadID: thread, permissionMember: nil)
      XCTAssertFalse(blocks.contains(.elicitation(form)))
    }
  }

  func testLastEditUsesExactScalarsWhenTextLooksLikeTheDefault() async throws {
    let schema = #"""
      {"type":"object","properties":{"name":{
        "type":"string","default":"Caf\u00e9","maxLength":4}},"required":["name"]}
      """#
    let scope = try setup(schema: schema)
    let card = scope.card
    let field = try XCTUnwrap(card.form.fields.first)
    card.edit(field, value: .string("Cafe\u{301}"))
    scope.registry.deactivate()
    scope.registry.activate()
    await card.respond(.accept)
    XCTAssertEqual(card.current.issues["name"], .tooLong(4))
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
    card.edit(field, value: .string("Café"))
    XCTAssertTrue(card.current.issues.isEmpty)
    XCTAssertFalse(scope.registry.isBusy)
  }

  func testDraftsSurviveRowRecyclingAndProtectTheConversationUntilReset() throws {
    let scope = try setup()
    let schema = """
      {"type":"object","properties":{"decision":{
        "type":"string","enum":["choice-1","choice-2"],"default":"choice-1"}},
       "required":["decision"]}
      """
    // Exceed the read cache without keeping any of the edited card stores alive here.
    let forms = try (0..<80).map { _ in
      try XCTUnwrap(
        ChatElicitation(
          value: link(UUID().uuidString.lowercased(), schema: schema), webURL: web, threadID: thread
        ))
    }
    for form in forms {
      let card = try XCTUnwrap(scope.registry.elicitation(form))
      card.edit(try XCTUnwrap(form.inlineChoice), value: .string("choice-2"))
    }
    scope.registry.deactivate()
    XCTAssertTrue(scope.registry.isBusy)
    scope.registry.activate()
    for form in forms {
      let card = try XCTUnwrap(scope.registry.elicitation(form))
      let field = try XCTUnwrap(form.inlineChoice)
      XCTAssertEqual(card.current.values[field.id], .string("choice-2"))
      card.edit(field, value: .string("choice-1"))
    }
    XCTAssertFalse(scope.registry.isBusy)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testClearingBlankInputsReleasesTheDraftButClearingDefaultsPreservesTheEdit() throws {
    let scope = try setup()
    let schema = """
      {"type":"object","properties":{
        "note":{"type":"string"},"count":{"type":"number"},
        "subject":{"type":"string","default":"Example"},
        "answer":{"type":"string","minLength":0}},"required":["answer"]}
      """
    let url = link(UUID().uuidString.lowercased(), schema: schema)
    let form = try XCTUnwrap(ChatElicitation(value: url, webURL: web, threadID: thread))
    let card = try XCTUnwrap(scope.registry.elicitation(form))
    for key in ["note", "count"] {
      let field = try XCTUnwrap(form.fields.first { $0.id == key })
      card.edit(field, value: .string("7"))
      card.edit(field, value: .string(""))
    }
    XCTAssertEqual(card.current.values, form.initialValues)
    XCTAssertFalse(scope.registry.isBusy)
    for key in ["subject", "answer"] {
      let field = try XCTUnwrap(form.fields.first { $0.id == key })
      card.edit(field, value: .string(""))
    }
    scope.registry.deactivate()
    XCTAssertTrue(scope.registry.isBusy)
    scope.registry.activate()
    XCTAssertEqual(card.current.values, ["subject": .string(""), "answer": .string("")])
    XCTAssertTrue(form.validate(card.current.values).issues.isEmpty)
  }

  func testRecordedAnswerClearsTheDraftAndBlocksFurtherRequests() async throws {
    let scope = try setup()
    scope.card.edit(try XCTUnwrap(scope.card.form.inlineChoice), value: .string("choice-2"))
    scope.registry.deactivate()
    try scope.card.graph.set(scope.events, [id])
    scope.registry.reconcileElicitationDrafts()
    scope.registry.activate()
    XCTAssertTrue(scope.card.current.submitted)
    XCTAssertTrue(scope.card.current.values.isEmpty)
    XCTAssertFalse(scope.registry.isBusy)
    await scope.card.respond(.decline)
    XCTAssertEqual(scope.server.state.withLock { $0.reads }, 0)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testRemoteAnswerBeforeSubmissionPreventsASecondPost() async throws {
    let scope = try setup()
    let pending = try await scope.card.graph.get(scope.card.receipt).value
    XCTAssertFalse(pending)
    scope.server.state.withLock { $0.answered = true }
    await scope.card.respond(.cancel)
    XCTAssertTrue(scope.card.current.submitted)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testInFlightPreflightRejectsDuplicateTapsAndStopsOnDeactivation() async throws {
    let started = expectation(description: "Receipt check started")
    let gate = HTTPResponseGate()
    let scope = try setup {
      started.fulfill()
      await gate.wait()
    }
    let first = Task { await scope.card.respond(.decline) }
    addTeardownBlock { @MainActor in
      first.cancel()
      gate.open()
      await first.value
    }
    await fulfillment(of: [started], timeout: 3)
    XCTAssertTrue(scope.card.isWorking)
    await scope.card.respond(.cancel)
    scope.registry.deactivate()
    gate.open()
    await first.value
    XCTAssertEqual(scope.server.state.withLock { $0.reads }, 1)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testClosingConversationCancelsAnUnobservedReceiptAndRejectsLateResponses() async throws {
    let started = expectation(description: "Receipt request started")
    let cancelled = expectation(description: "Underlying receipt request cancelled")
    let gate = HTTPResponseGate()
    let scope = try setup { await gate.wait(started: started, cancelled: cancelled) }
    let pending = try scope.card.graph.get(scope.card.receipt)
    addTeardownBlock {
      gate.open()
      _ = await pending.result
    }
    await fulfillment(of: [started], timeout: 3)
    scope.registry.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    _ = await pending.result
    await scope.card.respond(.cancel)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
  }

  func testLostWriteResponseReconcilesAndNeverAutomaticallyRetries() async throws {
    for accepted in [false, true] {
      let scope = try setup()
      scope.server.state.withLock {
        $0.loseResponse = true
        $0.accept = accepted
      }
      await scope.card.respond(.decline)
      XCTAssertEqual(scope.card.current.submitted, accepted)
      XCTAssertEqual(scope.card.current.unconfirmed, !accepted)
      XCTAssertEqual(scope.registry.isBusy, !accepted)
      await scope.card.respond(.cancel)
      let prompts = scope.server.state.withLock { $0.prompts }
      XCTAssertEqual(prompts.count, 1)
      let prompt = try XCTUnwrap(prompts.first)
      XCTAssertTrue(prompt.contains(#""action":"decline""#))
      XCTAssertFalse(prompt.contains(#""content""#))
    }
  }

  private struct MemberFixture: Sendable {
    var grant = false
    var tool = "read"
    var dropAnswerResponse = false
    let token = "11111111-2222-4333-8444-555555555555"

    var marker: String {
      grant
        ? #"{"v":1,"confirmation":"member","grant":{"slug":"drive","toolName":"read"}}"#
        : #"{"v":1,"confirmation":"member"}"#
    }

    var payload: String {
      if grant {
        return """
          {"v":1,"source":"Okou","grant":{"slug":"drive","toolName":"\(tool)"},"message":"Allow tool?",
           "requestedSchema":{"type":"object","properties":{"duration":{"type":"string",
           "enum":["1h","24h","7d","always"],"default":"1h"}},"required":["duration"]}}
          """
      }
      return """
        {"v":1,"source":"google-gmail-mcp","message":"Read this email?",
         "toolContext":"google-gmail-mcp · get_thread · primary · test@example.org",
         "requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string",
         "enum":["ALLOW_ONCE","DENY_ONCE","ALLOW_TOOL_ALWAYS"],
         "enumNames":["Allow once","Don't allow","Always allow this tool"]}},"required":["approval_choice"]}}
        """
    }

    func handle(_ request: URLRequest, thread: String, id: String, server: Responses) throws
      -> ChatHTTPResponse?
    {
      if matchesChatRequest(request, method: "GET", path: "/api/org/reverification") {
        return ChatHTTPResponse(body: #"{"required":true}"#)
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/mcp-connectors/tools/form",
        query: ["threadId": thread, "requestId": id])
      {
        if let callback = server.state.withLock({ $0.callback }) {
          return ChatHTTPResponse(body: #"{"payload":\#(payload),"callback":\#(callback)}"#)
        }
        let source = grant ? "okou" : "provider"
        return ChatHTTPResponse(
          body: #"{"payload":\#(payload),"token":"\#(token)","source":"\#(source)"}"#)
      }
      guard matchesChatRequest(request, method: "POST", path: "/api/mcp-connectors/tools/answer")
      else { return nil }
      let body = try JSONDecoder().decode(
        [String: MessageJSON].self, from: chatRequestBody(request))
      XCTAssertEqual(body["threadId"], .string(thread))
      XCTAssertEqual(body["requestId"], .string(id))
      XCTAssertEqual(body["token"], .string(token))
      let callback =
        grant
        ? #"{"message":"Resume the saved request.","refused":false}"#
        : #"{"message":"Refused by the member.","refused":true}"#
      server.state.withLock {
        $0.answers.append(body)
        $0.callback = callback
      }
      if dropAnswerResponse { throw URLError(.networkConnectionLost) }
      return ChatHTTPResponse(body: callback)
    }
  }

  private struct Server {
    var answers: [[String: MessageJSON]] = []
    var callback: String?
    var verifications = 0
    var reads = 0
    var prompts: [String] = []
    var parts: [MessageJSON] = []
    var answered = false
    var loseResponse = false
    var accept = true
  }

  private final class Responses: Sendable {
    let state = Mutex(Server())
  }

  private struct Scope {
    let registry: ApprovalCardRegistry
    let card: ElicitationStore
    let server: Responses
    let events: CCState.State<Set<String>>
  }

  private func setup(
    schema: String? = nil, member: MemberFixture? = nil,
    beforeRead: @escaping @Sendable () async -> Void = {}
  )
    throws -> Scope
  {
    let thread = thread
    let id = id
    let server = Responses()
    let fixture = ChatHTTPFixture.api { request in
      if let result = try member?.handle(request, thread: thread, id: id, server: server) {
        return result
      }
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(thread)/inputs/\(id)/status")
      {
        server.state.withLock { $0.reads += 1 }
        await beforeRead()
        let sent = server.state.withLock { $0.answered }
        let input =
          sent ? #"{"eventId":"\#(id)","seqId":1,"createdAt":"2026-10-20T00:00:00Z"}"# : "null"
        return ChatHTTPResponse(
          body: """
            {"threadId":"\(thread)","eventId":"\(id)","status":"\(sent ? "queued" : "unavailable")",
             "input":\(input),"replacement":null,"runId":null,"terminal":null}
            """)
      }
      try requireChatEventTarget(request, threadID: thread)
      let event = try JSONDecoder().decode(
        [String: MessageJSON].self, from: chatRequestBody(request))
      XCTAssertEqual(event["clientEventId"], .string(id))
      XCTAssertEqual(event["chatThreadSortEventId"], .string(id))
      let prompt = try XCTUnwrap(event["prompt"]?.string)
      let parts = try XCTUnwrap(event["userMessage"]?["parts"])
      let lost = server.state.withLock {
        $0.prompts.append(prompt)
        $0.parts.append(parts)
        $0.answered = $0.accept
        return $0.loseResponse
      }
      if lost { throw URLError(.networkConnectionLost) }
      return ChatHTTPResponse(status: 201, body: #"{"threadId":"\#(thread)"}"#)
    }
    let graph = makeTestWorkspaceGraph()
    let client = APIClient(
      baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session,
      member: fixture.client.member,
      reverify: { server.state.withLock { $0.verifications += 1 } },
      bearerToken: { "local-test-session" })
    let sync = ChatSync(client: client)
    let events = CCState.State(Set<String>())
    let registry = ApprovalCardRegistry(
      thread: ChatThread(id: thread, title: "Form", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: client, sync: sync), sync: sync, graph: graph,
      persistedEventIDs: Computed { try $0(events) },
      didFail: { error in
        let connectionLost = (error as? URLError)?.code == .networkConnectionLost
        if member?.dropAnswerResponse == true, connectionLost { return }
        guard case ChatError.sendUncertain = error else { return XCTFail("\(error)") }
      }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.session.invalidateAndCancel()
    }
    registry.activate()
    let url =
      member.map { actionLink(id, payload: $0.marker) } ?? schema.map { link(id, schema: $0) }
      ?? link()
    let form = try XCTUnwrap(ChatElicitation(value: url, webURL: web, threadID: thread))
    let card = try XCTUnwrap(registry.elicitation(form))
    return Scope(registry: registry, card: card, server: server, events: events)
  }
}

extension ElicitationCardTests {
  func testGmailDraftUsesShortLabelOnlyWithOneStandardScope() throws {
    let request = """
      {"requestId":"\(id)","payload":{"v":1,"source":"gmail","message":"Review the draft",
       "requestedSchema":{"type":"object","properties":{"approval_choice":{
       "type":"string","title":"Allow Okou to use get_draft?",
       "enum":["ALLOW_ONCE","ALLOW_TOOL_ALWAYS","DENY_ONCE"],
       "enumNames":["Allow once","Always allow this tool","Don't allow"]}},
       "required":["approval_choice"]}}}
      """
    let approval = try JSONDecoder().decode(ChatGmailApproval.self, from: Data(request.utf8))
    let action = try XCTUnwrap(WorkspaceApprovalAction(sendQuestion: approval.title))
    let choice = try XCTUnwrap(approval.persistent.first)
    XCTAssertEqual(action.label(choice, in: approval), "Always allow")
    XCTAssertEqual(approval.answer(choice)?.choice, "ALLOW_TOOL_ALWAYS")
    let custom = request.replacingOccurrences(
      of: "Always allow this tool", with: "Allow in this account only")
    let restricted = try JSONDecoder().decode(ChatGmailApproval.self, from: Data(custom.utf8))
    XCTAssertEqual(
      action.label(try XCTUnwrap(restricted.persistent.first), in: restricted),
      "Allow in this account only")
    XCTAssertNil(
      WorkspaceApprovalAction.gmailHeading("get_thread", prompt: "Review a custom policy"))
  }

  func testGmailSendLabelsDistinguishTheRecipientSetFromAnyRecipient() throws {
    let request = """
      {"requestId":"\(id)","payload":{"v":1,"source":"gmail","message":"Review the draft",
       "requestedSchema":{"type":"object","properties":{"approval_choice":{
       "type":"string","title":"Allow Okou to use send_message for these recipients?",
       "enum":["ALLOW_ONCE","ALLOW_AUDIENCE_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],
       "enumNames":["Allow once","Always allow for these recipients","Always allow this tool","Deny"]}},
       "required":["approval_choice"]}}}
      """
    let approval = try JSONDecoder().decode(ChatGmailApproval.self, from: Data(request.utf8))
    let action = try XCTUnwrap(WorkspaceApprovalAction(sendQuestion: approval.title))
    XCTAssertEqual(
      approval.persistent.map { action.label($0, in: approval) },
      ["Always allow for these recipients only", "Always allow for any recipient"])
    XCTAssertEqual(action.label(approval.deny, in: approval), "Deny")
    XCTAssertEqual(
      approval.persistent.compactMap { approval.answer($0)?.choice },
      ["ALLOW_AUDIENCE_ALWAYS", "ALLOW_TOOL_ALWAYS"])
    let read = try XCTUnwrap(WorkspaceApprovalAction(sendQuestion: "Allow Okou to use get_draft?"))
    XCTAssertEqual(read.reviewTitle, "Read an email draft")
    XCTAssertEqual(
      read.label(try XCTUnwrap(approval.persistent.last), in: approval),
      "Always allow Okou to read email drafts")
    XCTAssertEqual(
      read.label(try XCTUnwrap(approval.persistent.first), in: approval),
      "Always allow for these recipients")
    let forward = try XCTUnwrap(
      WorkspaceApprovalAction(
        source: "gmail", context: "google-gmail-mcp · forward · primary · test@example.org"))
    XCTAssertEqual(
      approval.persistent.map { forward.label($0, in: approval) },
      [
        "Always allow forwarding to these recipients only",
        "Always allow forwarding to any recipient"
      ])
    XCTAssertNil(WorkspaceApprovalAction(sendQuestion: "Approve this custom policy?"))
  }

  func testGmailMemberChoiceSendsTheWireValueAndKeepsCommandsOutOfTheReceipt() async throws {
    let scope = try setup(member: MemberFixture())
    let card = scope.card
    _ = try await card.graph.get(card.receipt).value
    let pending = try XCTUnwrap(card.current.pending)
    let approval = try XCTUnwrap(card.current.googleApproval)
    XCTAssertEqual(
      pending.form.toolContext, "google-gmail-mcp · get_thread · primary · test@example.org")
    XCTAssertEqual(approval.persistent.map(\.label), ["Always allow this tool"])
    let action = try XCTUnwrap(
      WorkspaceApprovalAction(source: pending.form.source, context: pending.form.toolContext))
    XCTAssertEqual(
      approval.persistent.map { action.label($0, in: approval) }, ["Always allow"])
    XCTAssertEqual(
      WorkspaceApprovalAction.gmailHeading("get_thread", prompt: approval.title),
      "Read email conversations")
    XCTAssertEqual(
      approval.answer(try XCTUnwrap(approval.persistent.first))?.choice, "ALLOW_TOOL_ALWAYS")
    XCTAssertEqual(action.label(approval.deny, in: approval), "Don't allow")
    await card.respond(.accept, member: pending, choice: approval.deny)
    await card.respond(.accept, member: pending, choice: approval.allow)
    XCTAssertTrue(card.current.submitted)
    let requests = scope.server.state.withLock { $0 }
    XCTAssertEqual(requests.answers.count, 1)
    let body = try XCTUnwrap(requests.answers.first)
    XCTAssertEqual(
      body["answer"],
      .object([
        "action": .string("accept"), "content": .object(["approval_choice": .string("DENY_ONCE")])
      ]))
    XCTAssertEqual(requests.prompts, ["Refused by the member."])
    XCTAssertEqual(
      requests.parts,
      [
        .array([
          .object(["type": .string("additional_info"), "text": .string("Refused by the member.")]),
          .object(["type": .string("text"), "text": .string("I declined this request.")])
        ])
      ])
    XCTAssertEqual(requests.reads, 0)
    XCTAssertEqual(requests.verifications, 0)
  }

  func testGrantKeepsSelectedDurationAndReverifiesOnlyOnAccept() async throws {
    let scope = try setup(member: MemberFixture(grant: true))
    let card = scope.card
    card.setDuration(.week)
    _ = try await card.graph.get(card.receipt).value
    let pending = try XCTUnwrap(card.current.pending)
    XCTAssertEqual(scope.server.state.withLock { $0.verifications }, 0)
    await card.respond(.accept, member: pending)
    let requests = scope.server.state.withLock { $0 }
    XCTAssertEqual(requests.verifications, 1)
    let body = try XCTUnwrap(requests.answers.first)
    XCTAssertEqual(body["grant"], .object(["slug": .string("drive"), "toolName": .string("read")]))
    XCTAssertEqual(body["answer"]?["content"], .object(["duration": .string("7d")]))
    XCTAssertEqual(requests.prompts, ["Resume the saved request."])
    XCTAssertEqual(
      requests.parts,
      [
        .array([
          .object(["type": .string("additional_info"), "text": .string("Resume the saved request.")]
          ),
          .object(["type": .string("text"), "text": .string("I approved this request.")])
        ])
      ])
  }

  func testGrantDoesNotAuthorizeADifferentTool() async throws {
    let scope = try setup(member: MemberFixture(grant: true, tool: "write"))
    _ = try await scope.card.graph.get(scope.card.receipt).value
    XCTAssertEqual(scope.card.current.confirmation, .unavailable)
    await scope.card.respond(.accept)
    XCTAssertTrue(scope.server.state.withLock { $0.answers.isEmpty })
  }

  func testLostMemberAnswerRecoversOnlyTheSavedCallback() async throws {
    let scope = try setup(member: MemberFixture(dropAnswerResponse: true))
    let card = scope.card
    _ = try await card.graph.get(card.receipt).value
    let pending = try XCTUnwrap(card.current.pending)
    await card.respond(.decline, member: pending)
    guard case .saved(let callback) = card.current.confirmation else {
      return XCTFail("The saved decision should be available to deliver")
    }
    XCTAssertTrue(callback.refused)
    XCTAssertTrue(scope.server.state.withLock { $0.prompts.isEmpty })
    await card.notify(callback)
    let requests = scope.server.state.withLock { $0 }
    XCTAssertEqual(requests.answers.map { $0["answer"] }, [.object(["action": .string("decline")])])
    XCTAssertEqual(requests.prompts, ["Refused by the member."])
    XCTAssertEqual(
      requests.parts,
      [
        .array([
          .object(["type": .string("additional_info"), "text": .string("Refused by the member.")]),
          .object(["type": .string("text"), "text": .string("I declined this request.")])
        ])
      ])
    XCTAssertTrue(card.current.submitted)
  }
}

extension ElicitationCardTests {
  private func makeQuestionProjection() -> (ConversationProjection, CCState.State<Bool>) {
    let enabled = CCState.State(true)
    let graph = makeTestWorkspaceGraph()
    let projection = ConversationProjection(
      store: graph,
      featureSwitches: Computed { get in
        let on = try get(enabled)
        return WorkspaceFeatureSwitches.Confirmed(
          switches: SidebarFeatureSwitches(enabled: on ? ["chatForms"] : []), revision: on ? 1 : 2)
      })
    return (projection, enabled)
  }

  func testChatQuestionKeepsTheFinalReplyAndRetiresOnFreeTextOrFailure() async throws {
    let cache = MessageMarkdownCache(baseURL: web)
    defer { cache.clear() }
    let (projection, enabled) = makeQuestionProjection()
    let graph = projection.store
    defer { projection.close() }
    let run = UUID().uuidString.lowercased()
    func event(_ type: ChatEventType, _ text: String = "") -> ChatEvent {
      ChatEvent(
        id: UUID().uuidString.lowercased(), runId: run, createdAt: .now,
        eventType: type, payload: .init(content: text))
    }
    let other = UUID().uuidString.lowercased()
    let work = event(.outputMessage, "Checked the devices.")
    let earlier = event(.outputMessage, link().replacingOccurrences(of: id, with: other))
    let reply = event(.outputMessage, "Two people share the device.")
    let last = event(.outputMessage, "[Choose](\(link()))")
    let events = [work, earlier, reply, last]
    let history = try ChatEventProjection.history(rows: events)
    let questions = await cache.prepareTranscript(history, threadID: thread)
    projection.confirmHistory(history, questions: questions)
    XCTAssertEqual(projection.currentValue.pendingQuestion?.requestID, id)
    XCTAssertEqual(projection.items.compactMap(\.message).map(\.id), [reply.id])
    let section = try XCTUnwrap(history.workSections.first)
    projection.toggleWorkHistory(section.id)
    XCTAssertEqual(projection.items.compactMap(\.message).map(\.id), [work.id, reply.id])
    XCTAssertEqual(projection.currentValue.pendingQuestion?.requestID, id)
    try graph.set(enabled, false)
    XCTAssertNil(projection.currentValue.pendingQuestion)
    XCTAssertEqual(projection.items.compactMap(\.message).map(\.id), events.map(\.id))
    try graph.set(enabled, true)
    let progress = event(.outputMessage, "The backup is ready.")
    let updated = try ChatEventProjection.history(rows: events + [progress])
    let afterProgress = await cache.prepareTranscript(
      updated, threadID: thread, previous: history, questions: questions)
    projection.confirmHistory(updated, questions: afterProgress)
    XCTAssertEqual(projection.currentValue.pendingQuestion?.requestID, id)
    XCTAssertEqual(projection.items.compactMap(\.message).last?.id, progress.id)
    projection.replacePending([
      .init(id: UUID().uuidString, text: "Use mine", createdAt: .now, attachments: [])
    ])
    XCTAssertNil(projection.currentValue.pendingQuestion)
    projection.replacePending([])
    let freeText = ChatEvent(
      id: UUID().uuidString.lowercased(), runId: run, createdAt: .now, eventType: .inputPrompt,
      payload: .init(userMessage: .init(parts: [.init(type: "text", text: "Use mine")])))
    let answered = try ChatEventProjection.history(rows: events + [freeText])
    projection.confirmHistory(
      answered, questions: await cache.prepareTranscript(answered, threadID: thread))
    XCTAssertNil(projection.currentValue.pendingQuestion)
    XCTAssertEqual(projection.items.compactMap(\.message).last?.text, "Use mine")
    let failed = try ChatEventProjection.history(rows: events + [event(.runFailed)])
    projection.confirmHistory(
      failed, questions: await cache.prepareTranscript(failed, threadID: thread))
    XCTAssertNil(projection.currentValue.pendingQuestion)
    XCTAssertNotNil(projection.items.compactMap(\.message).last?.failure)
  }

  func testQuestionPreservesProseAndLeavesWorkspaceApprovalsInline() async throws {
    let cache = MessageMarkdownCache(baseURL: web)
    defer { cache.clear() }
    let approval = actionLink(
      UUID().uuidString.lowercased(),
      payload: """
        {"v":1,"source":"google-drive","message":"Allow access?","requestedSchema":{
        "type":"object","properties":{"decision":{"type":"string","enum":["yes","no"]}}}}
        """)
    let source = "Choose below. [Question](\(link()))\n\n\(approval)"
    let history = ChatHistory(
      messages: [
        ChatMessage(
          id: "reply", role: .assistant, text: source, createdAt: .now, isQueued: false,
          isError: false)
      ], executionState: .completed, activeRunIDs: [], queuedEventIDs: [])
    let questions = await cache.prepareTranscript(history, threadID: thread)
    XCTAssertEqual(questions.pending(in: history)?.requestID, id)
    XCTAssertTrue(questions.standalone.isEmpty)
    let context = MessageRenderPlan.Context(
      webURL: web, action: MessageActionContext(threadID: thread, separatesQuestions: true),
      permissionMember: nil, artifacts: nil)
    let plan = await cache.renderPlan(for: source, context: context)
    guard case .group(let units, _) = plan?.root else { return XCTFail("Missing message") }
    let remaining = units.compactMap { unit -> String? in
      guard case .elicitation(let form) = unit else { return nil }
      return form?.source
    }
    XCTAssertEqual(remaining, ["google-drive"])
  }

  func testQuestionReplyShowsLabelsAndSkipSendsNoDraft() async throws {
    for action in [ChatElicitation.Action.accept, .decline] {
      let scope = try setup(
        schema: """
          {"type":"object","properties":{"target":{"type":"string","title":"Which platform?",
          "enum":["ios","android"],"enumNames":["iOS","Android"]}},"required":["target"]}
          """)
      let field = try XCTUnwrap(scope.card.form.inlineChoice)
      scope.card.edit(field, value: .string("ios"))
      await scope.card.respond(action, isQuestion: true)
      let sent = scope.server.state.withLock { $0.parts }
      guard case .array(let parts) = try XCTUnwrap(sent.first) else {
        return XCTFail("Missing question answer")
      }
      XCTAssertEqual(sent.count, 1)
      let context = try XCTUnwrap(parts.first?["text"]?.string)
      let prefix = "Okou question answer v1:\n"
      XCTAssertTrue(context.hasPrefix(prefix))
      let result = try JSONDecoder().decode(
        MessageJSON.self, from: Data(context.dropFirst(prefix.count).utf8))
      XCTAssertEqual(result["type"], .string("ai_question_answer"))
      XCTAssertEqual(result["elicitationId"], .string(id))
      XCTAssertEqual(result["action"], .string(action.rawValue))
      let answer =
        action == .accept ? "iOS" : String(localized: "Skipped", table: "ElicitationFeedback")
      XCTAssertEqual(parts.last?["text"], .string("Which platform?\n\(answer)"))
      if action == .accept {
        XCTAssertEqual(result["content"]?["target"], .string("ios"))
      } else {
        XCTAssertNil(result["content"])
        XCTAssertFalse(context.contains("iOS"))
      }
    }
  }
}
