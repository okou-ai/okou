import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RemoteConsentTests: XCTestCase {
  private let device = UUID().uuidString.lowercased()
  private let requestID = UUID().uuidString.lowercased()

  private func review(
    projection: ConversationProjection, graph: CCState.Store, expectStatusRead: Bool
  ) throws -> RemoteDeviceApprovalStore {
    let computer = device
    let request = requestID
    let http = ChatHTTPFixture.api { call in
      if matchesChatRequest(call, method: "GET", path: "/api/remote-devices/directory") {
        return .init(
          body: """
            {"devices":[{"id":"\(computer)","displayName":"Office","connections":[],
            "services":[{"service":"exec","action":"allow","expiresAt":null},
            {"service":"forward","action":"ask","expiresAt":null}]}]}
            """)
      }
      guard expectStatusRead,
        matchesChatRequest(
          call, method: "GET", path: "/api/chat-threads/\(storeThreadID)/inputs/\(request)/status")
      else {
        XCTFail("A terminal receipt cannot grant access or send another input")
        throw URLError(.unsupportedURL)
      }
      return .init(
        body: """
          {"threadId":"\(storeThreadID)","eventId":"\(request)","status":"rejected",
          "input":{"eventId":"\(request)","seqId":1,"createdAt":"2026-11-01T12:00:00Z"},
          "replacement":{"eventId":"\(storeEventID(3))","seqId":3,"createdAt":"2026-11-01T12:00:02Z"},
          "runId":null,"terminal":null}
          """)
    }
    let url =
      "/chats/\(storeThreadID)?remoteConnectionApproval=\(device)&remoteService=control"
      + "&reason=Package&actionId=\(requestID)&callbackPrompt=Continue+packaging&threadId=\(storeThreadID)"
    let action = try XCTUnwrap(
      ChatRemoteDeviceApprovalAction.parse(url, webURL: http.baseURL, threadID: storeThreadID))
    let tasks = LifecycleTasks()
    let resources = RemoteDeviceResources(
      client: http.client, graph: graph, lifetime: CCState.State(true), lifecycleTasks: tasks,
      sleep: { _ in throw CancellationError() })
    let client = http.client
    let chat = ChatThread(
      id: storeThreadID, title: "Package", createdAt: .now, updatedAt: .now, sortAt: .now)
    let card = RemoteDeviceApprovalStore(
      action: action, resources: resources, graph: graph, thread: chat,
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      inputReceipts: projection.inputReceipts, didContinue: { XCTFail("Unexpected continuation") },
      didFail: { XCTFail("\($0)") }, didInteract: { _ in })
    addTeardownBlock { @MainActor in
      card.deactivate()
      resources.close()
      projection.close()
      await tasks.close().value
      http.session.invalidateAndCancel()
    }
    card.activate()
    return card
  }

  func testComputerAccessDoesNotOverrideARejectedContinuation() async throws {
    let graph = makeTestWorkspaceGraph()
    let projection = ConversationProjection(store: graph)
    let card = try review(projection: projection, graph: graph, expectStatusRead: true)
    let shown = try await graph.get(card.outcome).value
    XCTAssertEqual(shown, .rejected)
    await card.confirm(.allowed)
    let refreshed = try await graph.get(card.outcome).value
    XCTAssertEqual(refreshed, .rejected)
  }

  func testWithdrawingAnAcceptedContinuationOnAnotherDeviceRetiresTheButton() async throws {
    let graph = makeTestWorkspaceGraph()
    let projection = ConversationProjection(store: graph)
    let sent = ChatEvent(
      id: requestID, createdAt: .now, eventType: .inputPrompt,
      payload: .init(userMessage: .init(parts: [.init(type: "text", text: "Continue packaging")])))
    projection.confirmHistory(try ChatEventProjection.history(rows: [sent]))
    let card = try review(projection: projection, graph: graph, expectStatusRead: false)
    let before = try await graph.get(card.outcome).value
    XCTAssertEqual(before, .continued)
    let withdrawal = ChatEvent(
      id: storeEventID(9), revokesEventId: requestID, createdAt: .now, eventType: .controlRevoke,
      payload: nil)
    projection.confirmHistory(try ChatEventProjection.history(rows: [sent, withdrawal]))
    await card.confirm(.allowed)
    let after = try await graph.get(card.outcome).value
    XCTAssertEqual(after, .revoked)
  }

  func testMentionSuggestionsIncludeLinkedAndroidDevices() throws {
    let phoneID = UUID().uuidString.lowercased()
    let unlinkedID = UUID().uuidString.lowercased()
    let data = Data(
      """
      [
        {"id":"\(phoneID)","displayName":"Pixel","connections":[
          {"id":"\(phoneID)","kind":"android","displayName":"Pixel"}
        ]},
        {"id":"\(unlinkedID)","displayName":"Pixel Draft","connections":[]}
      ]
      """.utf8)
    let devices = try JSONDecoder().decode([ChatRemoteDevice].self, from: data)
    let source = ComposerMentionSource(threads: [])
    let suggestions = source.suggestions(for: "Pix", devices: devices)
    XCTAssertEqual(
      suggestions,
      [ComposerMentionSuggestion(referenceID: phoneID, title: "Pixel", kind: .computer)])
  }
}
