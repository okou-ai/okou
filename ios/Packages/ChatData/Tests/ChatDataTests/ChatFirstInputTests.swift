import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import ChatData

@MainActor
final class ChatFirstInputTests: XCTestCase {
  func testFirstInputFreezesVoiceAccessAndFastModelInOneEvent() async throws {
    let event = UUID().uuidString.lowercased()
    let clip = UUID().uuidString.lowercased()
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/chat/events")
      else { throw URLError(.unsupportedURL) }
      let body = try XCTUnwrap(
        JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
      let id = try XCTUnwrap(body["clientThreadId"] as? String)
      XCTAssertNil(body["threadId"])
      XCTAssertEqual(body["destination"] as? [String: String], ["kind": "outside"])
      XCTAssertEqual(body["clientEventId"] as? String, event)
      XCTAssertEqual(body["model"] as? String, "codex-model")
      XCTAssertEqual(
        body["runOptions"] as? [String: String],
        [
          "reasoningEffort": "high", "codexServiceTier": "fast"
        ])
      XCTAssertTrue(body["computerUseHostId"] is NSNull)
      XCTAssertEqual(body["cloudBrowserEnabled"] as? Bool, true)
      XCTAssertEqual(body["hasTextContent"] as? Bool, true)
      let document = try JSONDecoder().decode(
        ChatDraftDocument.self,
        from: JSONSerialization.data(withJSONObject: XCTUnwrap(body["userMessage"])))
      XCTAssertEqual(document.voiceClipIDs, [clip])
      return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(id)\"}")
    }
    let commands = fixture.commands
    let voice = ChatDraftDocument(parts: [
      .object(["type": .string("voice"), "clips": .array([.object(["fileId": .string(clip)])])])
    ])
    let input = try await commands.prepareFirstInput(
      text: "", document: voice, clientEventID: event,
      computerAccess: ChatComputerAccess(cloudBrowserEnabled: true),
      modelSelection: ChatModelSelection(model: "codex-model", serviceTier: "priority"),
      reasoningEffort: "high")
    let saved = try JSONDecoder().decode(ChatFirstInput.self, from: JSONEncoder().encode(input))
    XCTAssertEqual(saved, input)
    XCTAssertTrue(saved.canReplay())
    XCTAssertFalse(saved.canReplay(at: .now.addingTimeInterval(-301)))
    XCTAssertFalse(saved.canReplay(at: .now.addingTimeInterval(7 * 86_400)))
    let thread = try await commands.sendFirstInput(saved)
    XCTAssertEqual(thread.id, saved.threadID)
    XCTAssertEqual(thread.selectedModel, "codex-model")
    XCTAssertEqual(thread.modelSettings["codex-model"]?.effort, "high")
    XCTAssertEqual(thread.serviceTier, "priority")
    XCTAssertTrue(thread.cloudBrowserEnabled)
  }

  func testExplicitAutoAndMismatchedReceipt() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/chat/events")
      else { throw URLError(.unsupportedURL) }
      let body = try XCTUnwrap(
        JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
      XCTAssertTrue(body["model"] is NSNull)
      XCTAssertNil(body["runOptions"])
      XCTAssertNil(body["cloudBrowserEnabled"])
      return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(ModelHTTPFixtures.threadID)\"}")
    }
    let commands = fixture.commands
    let input = try await commands.prepareFirstInput(
      text: "Use auto", clientEventID: UUID().uuidString.lowercased(),
      modelSelection: ChatModelSelection())
    do {
      _ = try await commands.sendFirstInput(input)
      XCTFail("A receipt for another thread must not be accepted")
    } catch APIClientError.incompatibleData {
      XCTAssertNotEqual(input.threadID, ModelHTTPFixtures.threadID)
    }
  }
}
