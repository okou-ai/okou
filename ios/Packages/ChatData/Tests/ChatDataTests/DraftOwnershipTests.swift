import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

private let draftPath = "/api/chat-threads/\(fixtureThread)/composer-draft"

@MainActor
final class DraftOwnershipTests: XCTestCase {
  func testSubmittingATurnSendsTheRevisionThatWasEditedAndHonorsRefresh() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.httpMethod == "GET" {
        try req.require("GET", draftPath)
        return .init(
          body:
            #"{"draftUserMessage":null,"draftAttachments":null,"sync":{"epoch":1,"revision":6,"ydoc":"YQ==","signature":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}"#
        )
      }
      try req.require("PUT", draftPath)
      return .init(
        body:
          #"{"sync":{"epoch":2,"revision":8,"ydoc":"Yg==","signature":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},"refresh":true}"#
      )
    }
    let repo = ChatDraftRepository(client: api.client)
    let target = ChatDraftTarget.thread(fixtureThread)
    let draft = try await repo.load(target)
    let receipt = try await repo.commit(
      ComposerDraft(), to: target, base: XCTUnwrap(draft.sync), sent: true)
    XCTAssertEqual(trace.all.first?.value(forHTTPHeaderField: "X-Okou-Draft-Artifacts"), "1")
    let post = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(post["sent"], .bool(true))
    XCTAssertEqual(
      post["sync"]?["signature"]?.string,
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    XCTAssertEqual(post["draftUserMessage"], .null)
    XCTAssertEqual(receipt.sync.revision, 8)
    XCTAssertTrue(receipt.refresh)
  }

  func testTheNewChatComposerCanKeepAFileBeforeAnyThreadExists() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", "/api/chat-drafts/composer")
      return .init(
        body: """
          {"draftUserMessage":null,"draftAttachments":[{"id":"\(newThread)","filename":"song.txt","url":"https://files.invalid/a","size":17,"contentType":"text/plain"}]}
          """)
    }
    let draft = try await ChatDraftRepository(client: api.client).load(.workspace)
    let file = try XCTUnwrap(draft.draftAttachments?.first?.attachment)
    XCTAssertEqual(file.id, newThread)
    XCTAssertEqual(file.filename, "song.txt")
    XCTAssertEqual(file.size, 17)
  }

  func testAThreadDeletedDuringAutosaveDoesNotRedirectTheWriteToNewChat() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("PATCH", draftPath)
      return .init(status: 404, errorCode: "CHAT_THREAD_NOT_FOUND", message: "Gone")
    }
    do {
      try await ChatDraftRepository(client: api.client).save(
        ComposerDraft(), to: .thread(fixtureThread))
      XCTFail("Saved to deleted chat")
    } catch let missing as UnavailableChatThread { XCTAssertEqual(missing.id, fixtureThread) }
    XCTAssertEqual(try trace.single().url?.path, draftPath)
  }

  func testComposingBeforeAccountSelectionCannotOverwriteTheLastWorkspace() async throws {
    let trace = RequestEvidence()
    let api = trace.server { _ in throw URLError(.unsupportedURL) }
    do {
      try await ChatDraftRepository(client: api.client).save(ComposerDraft(), to: .unassigned)
      XCTFail("Unowned draft escaped the device")
    } catch ChatError.composerUnavailable { XCTAssertTrue(trace.all.isEmpty) }
  }

  func testDeletedThreadLosesItsPendingAndCommittedDraftWithoutAffectingNewChat() throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let draft = ChatDraftStorage(scope: api.memberScope, directory: files.url)
    let location = ChatDraftTarget.thread(fixtureThread)
    try draft.save("local changes", key: location.pendingKey)
    XCTAssertTrue(draft.hasThreadDraft(fixtureThread))
    try draft.save("older snapshot", key: location.key)
    try draft.save("next question", key: ChatDraftTarget.workspace.key)
    try draft.removeThreadDraft(fixtureThread)
    let restored = ChatDraftStorage(scope: api.memberScope, directory: files.url)
    XCTAssertFalse(restored.hasThreadDraft(fixtureThread))
    XCTAssertEqual(
      try restored.load(ChatDraftTarget.workspace.key, as: String.self), "next question")
  }

  func testTwoLoginsInTheSameOrganizationKeepSeparatePendingEdits() throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let second = ChatCacheScope(
      apiBaseURL: api.baseURL, userID: "user_b", workspaceID: ChatHTTPFixture.workspaceID)
    let key = ChatDraftTarget.workspace.pendingKey
    try ChatDraftStorage(scope: api.memberScope, directory: files.url).save("A", key: key)
    let other = ChatDraftStorage(scope: second, directory: files.url)
    XCTAssertNil(try other.load(key, as: String.self))
    try other.save("B", key: key)
    XCTAssertEqual(
      try ChatDraftStorage(scope: api.memberScope, directory: files.url).load(key, as: String.self),
      "A")
  }

  private func consent(_ owner: String, api: URL, files: CacheTestDirectory)
    -> AIDataSharingConsentStorage
  {
    let store = AIDataSharingConsentStorage(apiBaseURL: api, userID: owner, directory: files.url)
    addTeardownBlock { await store.close().value }
    return store
  }

  func testAnAccountSwitchDoesNotInheritTheOtherPersonsAIConsent() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = try XCTUnwrap(URL(string: "https://consent.invalid"))
    let account = consent("alice", api: api, files: files)
    try await account.accept(version: 3).value
    let guest = try await consent("bob", api: api, files: files).acceptedVersion().value
    let owner = try await consent("alice", api: api, files: files).acceptedVersion().value
    XCTAssertNil(guest)
    XCTAssertEqual(owner, 3)
  }

  func testWithdrawingConsentClearsAllVersionsBeforeTheNextLogin() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = try XCTUnwrap(URL(string: "https://consent.invalid"))
    let account = consent("alice", api: api, files: files)
    try await account.accept(version: 3).value
    try await account.accept(version: 1).value
    let accepted = try await account.acceptedVersion().value
    XCTAssertEqual(accepted, 3)
    let withdrawal = account.withdraw()
    let next = consent("alice", api: api, files: files).acceptedVersion()
    try await withdrawal.value
    let current = try await next.value
    XCTAssertNil(current)
  }
}
