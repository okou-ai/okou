import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class AnswerPrivacyTests: XCTestCase {
  private final class Requests: Sendable {
    struct Log {
      var answered = false
      var chat: [MessageJSON] = []
      var approvals: [MessageJSON] = []
      var saved: String?
      var verified = 0
    }
    let log = Mutex(Log())
    let token = UUID().uuidString.lowercased()
    let id = UUID().uuidString.lowercased()
    let member: Bool
    let dropReceipt: Bool

    init(member: Bool = false, dropReceipt: Bool = false) {
      self.member = member
      self.dropReceipt = dropReceipt
    }

    var grant: String { #"{"slug":"drive","toolName":"read"}"# }
    var survey: String {
      #"{"v":1,"source":"Travel","message":"Destination?","requestedSchema":{"type":"object","properties":{"city":{"type":"string","minLength":3}},"required":["city"]}}"#
    }
    func request(_ request: URLRequest) throws -> ChatHTTPResponse {
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(storeThreadID)/inputs/\(id)/status")
      {
        let done = log.withLock { $0.answered }
        let input =
          done ? #"{"eventId":"\#(id)","seqId":1,"createdAt":"2026-12-01T10:00:00Z"}"# : "null"
        return .init(
          body: """
            {"threadId":"\(storeThreadID)","eventId":"\(id)","status":"\(done ? "queued":"unavailable")",
             "input":\(input),"replacement":null,"runId":null,"terminal":null}
            """)
      }
      if member {
        if matchesChatRequest(request, method: "GET", path: "/api/org/reverification") {
          return .init(body: #"{"required":true}"#)
        }
        if matchesChatRequest(
          request, method: "GET", path: "/api/mcp-connectors/tools/form",
          query: ["threadId": storeThreadID, "requestId": id])
        {
          let auth =
            log.withLock { $0.saved }.map { #""callback":\#($0)"# }
            ?? #""token":"\#(token)","source":"okou""#
          return .init(
            body: """
              {"payload":{"v":1,"source":"Okou","grant":\(grant),"message":"Read this file?",
              "requestedSchema":{"type":"object","properties":{"duration":{"type":"string",
              "enum":["1h","24h","7d","always"],"default":"1h"}},"required":["duration"]}},\(auth)}
              """)
        }
        if matchesChatRequest(request, method: "POST", path: "/api/mcp-connectors/tools/answer") {
          let body = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
          let result = #"{"message":"File decision saved","refused":false}"#
          log.withLock {
            $0.approvals.append(body)
            $0.saved = result
          }
          if dropReceipt { throw URLError(.networkConnectionLost) }
          return .init(body: result)
        }
      }
      try requireChatEventTarget(request, threadID: storeThreadID)
      let event = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
      log.withLock {
        $0.chat.append(event)
        $0.answered = true
      }
      if dropReceipt && !member { throw URLError(.networkConnectionLost) }
      return .init(status: 201, body: #"{"threadId":"\#(storeThreadID)"}"#)
    }
  }

  private func card(_ service: Requests) throws -> ElicitationStore {
    let http = ChatHTTPFixture.api { try service.request($0) }
    let doc =
      service.member
      ? #"{"v":1,"confirmation":"member","grant":\#(service.grant)}"# : service.survey
    let payload = Data(doc.utf8).base64EncodedString().replacingOccurrences(of: "=", with: "")
      .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "+", with: "-")
    let url =
      "\(http.baseURL.absoluteString)/elicitation/\(service.id)?payload=\(payload)&threadId=\(storeThreadID)"
    let form = try XCTUnwrap(
      ChatElicitation(value: url, webURL: http.baseURL, threadID: storeThreadID))
    let client = APIClient(
      baseURL: http.baseURL, clientVersion: http.clientVersion, session: http.session,
      member: http.client.member, reverify: { service.log.withLock { $0.verified += 1 } },
      bearerToken: { "local-test-session" })
    let sync = ChatSync(client: client)
    let owner = ApprovalCardRegistry(
      thread: ChatThread(
        id: storeThreadID, title: "Drive", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: client, sync: sync), sync: sync,
      graph: makeTestWorkspaceGraph(),
      didFail: { error in
        if service.dropReceipt, (error as? URLError)?.code == .networkConnectionLost { return }
        if service.dropReceipt, case ChatError.sendUncertain = error { return }
        XCTFail("\(error)")
      }, didContinue: {})
    addTeardownBlock { @MainActor in
      owner.close()
      http.session.invalidateAndCancel()
    }
    owner.activate()
    return try XCTUnwrap(owner.elicitation(form))
  }

  func testShortAnswerStaysEditableUntilValidationPasses() async throws {
    let server = Requests()
    let sheet = try card(server)
    let city = try XCTUnwrap(sheet.form.fields.first)
    sheet.edit(city, value: .string("Xi"))
    await sheet.respond(.accept)
    XCTAssertEqual(sheet.current.issues["city"], .tooShort(3))
    XCTAssertTrue(server.log.withLock { $0.chat.isEmpty })
    sheet.edit(city, value: .string("Paris"))
    XCTAssertTrue(sheet.current.issues.isEmpty)
    await sheet.respond(.accept)
    let sent = try XCTUnwrap(server.log.withLock { $0.chat.first })
    XCTAssertEqual(sent["clientEventId"], .string(server.id))
    XCTAssertTrue(try XCTUnwrap(sent["prompt"]?.string).contains(#""city":"Paris""#))
    XCTAssertTrue(sheet.current.values.isEmpty)
  }

  func testDecliningWithAnUnsavedAnswerDoesNotDiscloseItToTheAgent() async throws {
    let server = Requests()
    let sheet = try card(server)
    sheet.edit(try XCTUnwrap(sheet.form.fields.first), value: .string("Private destination"))
    await sheet.respond(.decline)
    let message = try XCTUnwrap(server.log.withLock { $0.chat.first })
    XCTAssertTrue(try XCTUnwrap(message["prompt"]?.string).contains(#""action":"decline""#))
    XCTAssertFalse(
      try XCTUnwrap(String(bytes: JSONEncoder().encode(message), encoding: .utf8)).contains(
        "Private destination"))
  }

  func testAReceiptFromAnotherDeviceWinsOverALocalCancel() async throws {
    let server = Requests()
    let sheet = try card(server)
    server.log.withLock { $0.answered = true }
    await sheet.respond(.cancel)
    XCTAssertTrue(sheet.current.submitted)
    XCTAssertTrue(server.log.withLock { $0.chat.isEmpty })
  }

  func testLostChatAcknowledgementResolvesWithoutASecondEvent() async throws {
    let server = Requests(dropReceipt: true)
    let sheet = try card(server)
    await sheet.respond(.decline)
    XCTAssertTrue(sheet.current.submitted)
    XCTAssertFalse(sheet.current.unconfirmed)
    await sheet.respond(.cancel)
    XCTAssertEqual(
      server.log.withLock { $0.chat.map { $0["chatThreadSortEventId"] } }, [.string(server.id)])
  }

  func testMemberLinkAloneCannotAuthorizeAnAction() async throws {
    let server = Requests(member: true)
    let sheet = try card(server)
    await sheet.respond(.accept)
    XCTAssertFalse(sheet.current.submitted)
    XCTAssertTrue(server.log.withLock { $0.approvals.isEmpty && $0.chat.isEmpty })
    XCTAssertTrue(sheet.form.fields.isEmpty)
  }

  func testDriveApprovalReverifiesAndKeepsTheMemberTokenOutOfChat() async throws {
    let server = Requests(member: true)
    let sheet = try card(server)
    _ = try await sheet.graph.get(sheet.receipt).value
    let pending = try XCTUnwrap(sheet.current.pending)
    sheet.setDuration(try XCTUnwrap(.init(rawValue: "24h")))
    await sheet.respond(.accept, member: pending)
    let log = server.log.withLock { $0 }
    XCTAssertEqual(log.verified, 1)
    let approval = try XCTUnwrap(log.approvals.first)
    XCTAssertEqual(approval["requestId"], .string(server.id))
    XCTAssertEqual(approval["token"], .string(server.token))
    XCTAssertEqual(approval["answer"]?["content"]?["duration"], .string("24h"))
    let event = try XCTUnwrap(log.chat.first)
    XCTAssertEqual(event["prompt"], .string("File decision saved"))
    XCTAssertFalse(
      try XCTUnwrap(String(bytes: JSONEncoder().encode(event), encoding: .utf8)).contains(
        server.token))
  }

  func testRecoveringASavedMemberDecisionOnlyForwardsTheCallback() async throws {
    let server = Requests(member: true, dropReceipt: true)
    let sheet = try card(server)
    _ = try await sheet.graph.get(sheet.receipt).value
    await sheet.respond(.accept, member: try XCTUnwrap(sheet.current.pending))
    guard case .saved(let receipt) = sheet.current.confirmation else {
      return XCTFail("Missing receipt")
    }
    XCTAssertTrue(server.log.withLock { $0.chat.isEmpty })
    await sheet.notify(receipt)
    XCTAssertTrue(sheet.current.submitted)
    XCTAssertEqual(server.log.withLock { $0.approvals.count }, 1)
    XCTAssertEqual(server.log.withLock { $0.chat.count }, 1)
  }

  func testLeavingTheConversationInvalidatesTheMemberDecision() async throws {
    let server = Requests(member: true)
    let sheet = try card(server)
    _ = try await sheet.graph.get(sheet.receipt).value
    let review = try XCTUnwrap(sheet.current.pending)
    sheet.close()
    await sheet.respond(.accept, member: review)
    XCTAssertNil(sheet.current.pending)
    XCTAssertTrue(server.log.withLock { $0.approvals.isEmpty && $0.verified == 0 })
  }
}
