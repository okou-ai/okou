import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

final class DraftServer: Sendable {
  struct State: Sendable {
    var remote = ComposerDraft()
    var networkError: URLError.Code?
    var rejection: ChatHTTPResponse?
    var paths: [String] = []
    var writes = 0
  }
  let state: DraftServerState
  let http: ChatHTTPFixture
  let directory: URL
  init(
    remote: ComposerDraft = ComposerDraft(), onRead: @escaping @Sendable () async -> Void = {},
    onWrite: @escaping @Sendable (Int) async -> Void = { _ in }
  ) {
    let state = DraftServerState(remote: remote)
    self.state = state
    directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try! FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    http = ChatHTTPFixture.api { request in
      let path = request.url!.path
      let draftPaths = [
        "/api/chat-drafts/composer", "/api/chat-threads/\(draftThreadID)/composer-draft"
      ]
      let draft: ComposerDraft?
      if request.httpMethod == "PATCH", draftPaths.contains(path) {
        draft = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
      } else {
        guard
          (request.httpMethod == "GET" && draftPaths.contains(path))
            || (path == "/api/web/file-url" && request.httpMethod == "GET")
            || (path == "/api/uploads/prepare" && request.httpMethod == "POST")
        else { throw URLError(.unsupportedURL) }
        draft = nil
      }
      let failure = state.value.withLock { value in
        value.paths.append(request.httpMethod! + " " + path)
        return value.networkError
      }
      if let failure { throw URLError(failure) }
      if let rejection = state.value.withLock({ $0.rejection }) { return rejection }
      if path == "/api/web/file-url" {
        let object = try XCTUnwrap(URL(string: "/storage/object", relativeTo: request.url))
        return try ChatHTTPResponse(json: [
          "url": object.absoluteString, "downloadUrl": object.absoluteString, "publicUrl": nil,
          "expiresAt": "2099-01-01T00:00:00Z"
        ])
      }
      if path == "/api/uploads/prepare" {
        return ChatHTTPResponse(
          status: 503, body: #"{"error":{"message":"Upload unavailable for the interrupted file"}}"#
        )
      }
      if let draft {
        let index = state.value.withLock { value in
          value.writes += 1
          return value.writes
        }
        await onWrite(index)
        state.value.withLock { $0.remote = draft }
        return ChatHTTPResponse(status: 204, body: "")
      }
      let remote = state.value.withLock { $0.remote }
      await onRead()
      return try ChatHTTPResponse(
        json: remote)
    }
  }
  deinit { try? FileManager.default.removeItem(at: directory) }
  func storage() -> ChatDraftStorage {
    ChatDraftStorage(
      scope: ChatCacheScope(apiBaseURL: http.baseURL, userID: "user", workspaceID: "org"),
      directory: directory)
  }
  @MainActor func composer(
    storage: ChatDraftStorage? = nil, target: ChatDraftTarget = .workspace
  ) -> ComposerDraftStore {
    ComposerDraftStore(
      target: target,
      commands: ChatCommands(client: http.client, sync: ChatSync(client: http.client)),
      graph: makeTestWorkspaceGraph(),
      repository: ChatDraftRepository(client: http.client), storage: storage, didFail: { _ in },
      syncSleep: { _ in })
  }
}

final class DraftServerState: Sendable {
  let value: Mutex<DraftServer.State>
  init(remote: ComposerDraft) { value = Mutex(DraftServer.State(remote: remote)) }
}

let draftThreadID = "43000000-0000-4000-8000-000000000003"

extension DraftServer {
  var remote: ComposerDraft {
    get { state.value.withLock { $0.remote } }
    set { state.value.withLock { $0.remote = newValue } }
  }

  func readBack() async throws -> ComposerDraft {
    try await ChatDraftRepository(client: http.client).load(.workspace)
  }

  func setOffline(_ offline: Bool) {
    state.value.withLock { $0.networkError = offline ? .notConnectedToInternet : nil }
  }
}

/// Hold just the first matching request. A replacement must be able to finish independently.
final class DraftRequest: Sendable {
  let sent: XCTestExpectation
  private let pending = Mutex(true)
  private let gate = HTTPResponseGate()

  init(_ sent: XCTestExpectation) { self.sent = sent }

  func intercept() async {
    guard
      pending.withLock({ first in
        defer { first = false }
        return first
      })
    else { return }
    sent.fulfill()
    await gate.wait()
  }

  func release() { gate.open() }
}
