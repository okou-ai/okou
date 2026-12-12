import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

extension ChatHTTPFixture {
  var memberScope: ChatCacheScope {
    ChatCacheScope(apiBaseURL: baseURL, userID: Self.userID, workspaceID: Self.workspaceID)
  }

  @MainActor
  func workspace(draftsIn directory: CacheTestDirectory? = nil) -> WorkspaceStore {
    let storage = directory.map { ChatDraftStorage(scope: memberScope, directory: $0.url) }
    return WorkspaceStore(client: client, webURL: baseURL, draftStorage: storage)
  }

  @MainActor
  func approvalConversation(
    threadID: String, didFail: @escaping @MainActor (Error) -> Void = { _ in }
  ) -> ConversationStore {
    let api = client
    let sync = ChatSync(client: api)
    let thread = ChatThread(
      id: threadID, title: "Approval", createdAt: .now, updatedAt: .now, sortAt: .now)
    return ConversationStore(
      thread: thread, sync: sync, commands: ChatCommands(client: api, sync: sync),
      graph: makeTestWorkspaceGraph(), webURL: baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: baseURL),
      isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: didFail, didSettle: {})
  }

  convenience init(
    clientVersion: String = "1.2.3", file: StaticString = #filePath,
    line: UInt = #line, onHandledRequest: (@Sendable (URLRequest) -> Void)? = nil,
    handler: @escaping Handler
  ) {
    self.init(
      clientVersion: clientVersion,
      onUnhandledRequest: { XCTFail($0, file: file, line: line) },
      onHandledRequest: onHandledRequest, handler: handler)
  }

  static func api(
    issuer: AuthenticationHTTPFixture? = nil,
    clientVersion: String = "1.2.3", file: StaticString = #filePath, line: UInt = #line,
    onHandledRequest: (@Sendable (URLRequest) -> Void)? = nil, handler: @escaping Handler
  ) -> ChatHTTPFixture {
    ChatHTTPFixture(
      clientVersion: clientVersion, file: file, line: line, onHandledRequest: onHandledRequest,
      handler: scopedAPI(
        version: clientVersion,
        acceptsBearer: { header in
          if let issuer { return issuer.recognizes(header) }
          return header == "Bearer local-test-session"
        }, handler: handler))
  }

  var client: APIClient {
    // The returned client owns its HTTP route and session for its complete lifetime.
    APIClient(
      baseURL: baseURL, clientVersion: clientVersion, session: session,
      member: WorkspaceMemberID(userID: Self.userID, workspaceID: Self.workspaceID)
    ) { [self] in
      withExtendedLifetime(self) { "local-test-session" }
    }
  }
}

/// File lookup is scoped to one owned object; both playback and downloads receive its URL.
func fixtureFileURLResponse(
  _ request: URLRequest, id: String, url: URL
) throws -> ChatHTTPResponse {
  guard
    matchesChatRequest(request, method: "GET", path: "/api/web/file-url", query: ["file_id": id])
  else { throw URLError(.unsupportedURL) }
  return try ChatHTTPResponse(json: [
    "url": url.absoluteString, "downloadUrl": url.absoluteString, "publicUrl": nil,
    "expiresAt": "2099-01-01T00:00:00Z"
  ])
}

extension ModelHTTPFixtures {
  static func authenticatedWorkspaceRead(_ request: URLRequest) -> ChatHTTPResponse? {
    guard request.value(forHTTPHeaderField: "Authorization") == "Bearer local-test-session",
      request.url?.query == nil
    else { return nil }
    return matchingResponse(request)
  }
}

extension PermissionHTTPFixture {
  convenience init(
    message: String? = nil, initial: State = State(),
    file: StaticString = #filePath, line: UInt = #line,
    beforeRequest: @escaping @Sendable (URLRequest) async -> Void = { _ in }
  ) {
    self.init(
      message: message, initial: initial,
      onUnhandledRequest: { XCTFail($0, file: file, line: line) }, beforeRequest: beforeRequest)
  }
}
