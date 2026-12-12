import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

extension ChatHTTPFixture {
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

extension ChatHTTPFixture {
  var commands: ChatCommands {
    let api = client
    return ChatCommands(client: api, sync: ChatSync(client: api))
  }
}
