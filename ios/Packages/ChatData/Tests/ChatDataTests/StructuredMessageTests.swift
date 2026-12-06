import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@MainActor
final class StructuredMessageTests: XCTestCase {
  func testSendingTrimsTheCanonicalDocumentWithoutChangingTheDraft() async throws {
    let threadID = "40000000-0000-4000-8000-000000000001"
    let sent = Mutex<Data?>(nil)
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/\(threadID)/metadata":
        return ChatHTTPResponse(
          body:
            "{\"id\":\"\(threadID)\",\"computerUseHostId\":null,\"cloudBrowserEnabled\":false}"
        )
      case "/api/chat/events":
        sent.withLock { $0 = chatRequestBody(request) }
        return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(threadID)\"}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let text = "\n\n  请按这个方向改。\n\n    保留缩进。\n\t"
    let document = ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string(text)])
    ])
    let now = Date()
    let thread = ChatThread(
      id: threadID, title: "Trim", createdAt: now, updatedAt: now, sortAt: now)

    _ = try await ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
      .send(thread: thread, text: text, document: document)

    struct SentMessage: Decodable {
      let prompt: String
      let userMessage: ChatDraftDocument
    }
    let message = try JSONDecoder().decode(SentMessage.self, from: XCTUnwrap(sent.withLock { $0 }))
    XCTAssertEqual(message.prompt, "请按这个方向改。\n\n    保留缩进。")
    XCTAssertEqual(message.userMessage.text, message.prompt)
    XCTAssertEqual(document.text, text)
  }

  func testStructuredHistorySurvivesHTTPDecodingAndAnOfflineCacheReopen() async throws {
    let thread = "40000000-0000-4000-8000-000000000001"
    let workflow = "40000000-0000-4000-8000-000000000002"
    let documents = [
      #"[{"type":"text","text":"Please review this."},{"type":"source","kind":"slack","href":"https://example.slack.com/archives/C1/p1"}]"#,
      """
      [{"type":"automation","workflowName":"Morning brief","workflowId":"\(workflow)","automationBrief":"A matching email arrived."}]
      """,
      #"[{"type":"source","kind":"mcp","clientId":"research-client","clientName":"Research client"},{"type":"text","text":"Research this."}]"#,
      #"[{"type":"feedback","quote":"Keep this quoted passage.","note":[{"type":"text","text":"Please revise it."}],"source":{"type":"mail","id":"private-mail-id","status":"draft"}}]"#,
      #"[{"type":"template","titleSnapshot":"Saved style","template":{"type":"illustration","selection":{"illustrationStyleId":"saved-style"}}}]"#,
      #"[{"type":"file","fileId":"original-image","filenameSnapshot":"marked.jpg","contentType":"image/jpeg","annotatedFileId":"marked-image"}]"#,
      #"""
      [
        {"type":"feedback","quote":"First file","note":[],"source":{"type":"artifact","fileId":"file-a","filenameSnapshot":"Original.md","artifactId":"artifact"}},
        {"type":"feedback","quote":"Second file","note":[],"source":{"type":"artifact","fileId":"file-b","filenameSnapshot":"Original.md","artifactId":"artifact"}},
        {"type":"feedback","quote":"Renamed file","note":[],"source":{"type":"artifact","fileId":"file-a","filenameSnapshot":"Renamed.md"}}
      ]
      """#,
      #"""
      [
        {"type":"text","text":"Review "},
        {"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":"Saved artifact title"},
        {"type":"future","body":{"value":42}}
      ]
      """#
    ]
    let rows = documents.enumerated().map { index, parts in
      let id = String(format: "50000000-0000-4000-8000-%012d", index + 1)
      let type = index == 1 ? "input.automation" : "input.prompt"
      return """
        {"id":"\(id)","chatThreadId":"\(thread)","seqId":\(index + 1),"createdAt":"2026-10-20T00:00:00Z","eventType":"\(type)","payload":{"userMessage":{"version":1,"parts":\(parts)}}}
        """
    }
    let online = Mutex(true)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      guard online.withLock({ $0 }) else { throw URLError(.notConnectedToInternet) }
      switch request.url?.path {
      case "/api/chat-threads/\(thread)/event-snapshot":
        return ChatHTTPResponse(
          status: 404,
          body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#)
      case "/api/chat-threads/\(thread)/event-rows":
        let after =
          URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?
          .queryItems?.first { $0.name == "sinceSeqId" }?.value.flatMap(Int.init) ?? 0
        return ChatHTTPResponse(
          body: """
            {"rows":[\(rows.dropFirst(after).joined(separator: ","))],"cursor":{"lastEventId":"50000000-0000-4000-8000-000000000008","lastSeqId":8},"hasMore":false}
            """)
      case "/api/chat-threads/\(thread)":
        return ChatHTTPResponse(body: "{\"cancellationRecoveryPending\":false}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "reader", workspaceID: "workspace")
    let cache = ChatCache(scope: scope, directory: directory)
    let history = try await ChatSync(client: fixture.client, cache: cache).history(threadID: thread)
    XCTAssertEqual(history.messages.count, 8)
    XCTAssertEqual(history.messages[0].userMessage?.annotation?.kind, "slack")
    XCTAssertEqual(
      history.messages[0].userMessage?.annotation?.href, "https://example.slack.com/archives/C1/p1")
    XCTAssertEqual(history.messages[1].text, "A matching email arrived.")
    XCTAssertEqual(history.messages[1].userMessage?.annotation?.workflowId, workflow)
    XCTAssertEqual(history.messages[2].userMessage?.annotation?.clientName, "Research client")
    XCTAssertEqual(
      history.messages[3].userMessage?.bodyParts.first?.source,
      .mail(id: "private-mail-id", status: .draft, sentId: nil))
    XCTAssertTrue(history.messages[3].copyText.contains("Please revise it."))
    XCTAssertFalse(history.messages[3].copyText.contains("private-mail-id"))
    XCTAssertEqual(history.messages[4].copyText, "Saved style")
    XCTAssertEqual(history.messages[5].attachments.first?.id, "original-image")
    XCTAssertEqual(history.messages[5].attachments.first?.downloadID, "marked-image")
    XCTAssertEqual(
      history.messages[6].userMessage?.bodyParts.map(\.source),
      [
        .artifact(fileId: "file-a", filenameSnapshot: "Original.md", artifactId: "artifact"),
        .artifact(fileId: "file-b", filenameSnapshot: "Original.md", artifactId: "artifact"),
        .artifact(fileId: "file-a", filenameSnapshot: "Renamed.md", artifactId: nil)
      ])

    XCTAssertEqual(history.messages[7].copyText, "Review Saved artifact title")
    XCTAssertEqual(
      history.messages[7].userMessage?.bodyParts.last?.artifactId,
      "40000000-0000-4000-8000-000000000072")

    online.withLock { $0 = false }
    let reopened = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let cached = await reopened.cachedHistory(threadID: thread)
    XCTAssertEqual(cached?.messages, history.messages)
  }

  func testAnnotatedImageDownloadsTheConfirmedDerivativeThroughItsFileAuthority() async throws {
    let server = try ChatFileHTTPServer { _ in .init(body: Data("rendered image".utf8)) }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", let url = request.url, url.path == "/api/web/file-url",
        URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems == [
          URLQueryItem(name: "file_id", value: "confirmed-image")
        ]
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: "{\"url\":\"\(origin)/image\",\"downloadUrl\":\"\(origin)/image\"}")
    }
    let commands = ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
    let file = try await commands.downloadAttachment(
      ChatMessageAttachment(
        id: "original-image", filename: "marked.png", contentType: "image/png",
        renderedFileID: "confirmed-image"))
    let downloaded = try XCTUnwrap(file)
    XCTAssertEqual(try Data(contentsOf: downloaded.url), Data("rendered image".utf8))
  }
}
