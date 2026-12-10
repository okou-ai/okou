import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class PermissionActionTests: XCTestCase {

  private func makeConversation(_ fixture: PermissionHTTPFixture) -> ConversationStore {
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let thread = ChatThread(
      id: PermissionHTTPFixture.threadID,
      title: "Permissions", createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil,
      pinOrder: nil)
    return ConversationStore(
      thread: thread, sync: sync, commands: commands, graph: makeTestWorkspaceGraph(),
      webURL: fixture.http.baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: fixture.http.baseURL),
      isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {})
  }

  func testPermissionReadsAreReusedUntilTheDetailIsReopened() async throws {
    let fixture = PermissionHTTPFixture()
    let conversation = makeConversation(fixture)
    defer { conversation.close() }
    let owner = UUID()
    conversation.setDetailVisible(true, owner: owner)
    let action = try descriptor(fixture)
    let card = conversation.permissionActions.card(action)
    await card.loadIfNeeded()
    XCTAssertTrue(card.hasPermission)
    XCTAssertFalse(card.applied)
    assertPermissionReadCounts(fixture, count: 1)

    fixture.state.withLock { $0.grants = PermissionHTTPFixture.grant() }
    // Reused rows and ordinary history updates retain the current visit's result.
    await conversation.permissionActions.card(action).loadIfNeeded()
    await conversation.refresh()
    await card.loadIfNeeded()
    XCTAssertFalse(card.applied)
    assertPermissionReadCounts(fixture, count: 1)

    conversation.setDetailVisible(false, owner: owner)
    conversation.setDetailVisible(true, owner: UUID())
    await card.loadIfNeeded()
    XCTAssertTrue(card.applied)
    assertPermissionReadCounts(fixture, count: 2)
  }

  func testReusingARowDoesNotCancelItsPageOwnedPermissionRead() async throws {
    let gate = ModelResponseGate()
    let started = expectation(description: "Permission read started")
    let fixture = PermissionHTTPFixture { request in
      if request.url!.path == "/api/connector-catalog/gmail/permissions" {
        started.fulfill()
        await gate.wait()
      }
    }
    let conversation = makeConversation(fixture)
    defer {
      gate.open()
      conversation.close()
    }
    conversation.setDetailVisible(true, owner: UUID())
    let card = conversation.permissionActions.card(try descriptor(fixture))
    let row = Task { await card.loadIfNeeded() }
    await fulfillment(of: [started], timeout: 3)
    row.cancel()
    let reused = Task { await card.loadIfNeeded() }
    gate.open()
    await row.value
    await reused.value
    XCTAssertTrue(card.hasPermission)
    assertPermissionReadCounts(fixture, count: 1)
  }

  func testConfirmRevalidatesTheConversationAfterLoadingTheCard() async throws {
    let fixture = PermissionHTTPFixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    fixture.state.withLock { $0.metadataThreadID = UUID().uuidString }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
  }

  func testFirstConfirmationUsesTheReviewedPermissionWithoutRepeatedPreflightReads() async throws {
    let fixture = PermissionHTTPFixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    let firstRequest = fixture.state.withLock { $0.requests.count }
    await card.confirm()
    XCTAssertNil(card.error)
    let requests = fixture.state.withLock { Array($0.requests.dropFirst(firstRequest)) }
    let write = try XCTUnwrap(requests.firstIndex { $0.httpMethod == "PUT" })
    // The reviewed grant reaches its canonical write after only the thread ownership check.
    let metadataPath = "/api/chat-threads/\(PermissionHTTPFixture.threadID)/metadata"
    XCTAssertEqual(requests[..<write].map { $0.url!.path }, [metadataPath])
    let saved = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(saved.grants.first?.action, .allow)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
  }

  func testAcceptedApprovalFinishesSavingWhileConversationSynchronizationIsPending() async throws {
    let gate = ModelResponseGate()
    let started = expectation(description: "Conversation refresh after accepted continuation")
    let synchronize = Mutex(false)
    let fixture = PermissionHTTPFixture { request in
      if request.httpMethod == "POST", request.url!.path == "/api/chat/events" {
        synchronize.withLock { $0 = true }
      } else if request.httpMethod == "GET",
        request.url?.path == "/api/chat-threads/\(PermissionHTTPFixture.threadID)/event-rows",
        synchronize.withLock({ pending in
          guard pending else { return false }
          pending = false
          return true
        })
      {
        started.fulfill()
        await gate.wait()
      }
    }
    let (conversation, card) = try await setup(fixture)
    let confirmation = Task { await card.confirm() }
    addTeardownBlock { @MainActor in
      conversation.close()
      confirmation.cancel()
      gate.open()
      await confirmation.value
    }
    await fulfillment(of: [started], timeout: 3)
    XCTAssertFalse(card.isSaving)
    XCTAssertTrue(card.applied)
    let saved = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(saved.grants.first?.action, .allow)
    gate.open()
    await confirmation.value
    XCTAssertNil(card.error)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
  }

  func testClosingDuringAWriteCancelsItWithoutContinuingTheChat() async throws {
    let gate = ModelResponseGate()
    let started = expectation(description: "Permission write started")
    let fixture = PermissionHTTPFixture { request in
      if request.httpMethod == "PUT" {
        started.fulfill()
        await gate.wait()
      }
    }
    let (conversation, card) = try await setup(fixture)
    defer {
      gate.open()
      conversation.close()
    }
    let operation = Task { await card.confirm() }
    await fulfillment(of: [started], timeout: 3)
    conversation.close()
    gate.open()
    await operation.value
    // Canceling an HTTP request cannot roll back a write the server already accepted.
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    XCTAssertFalse(card.canConfirm)
    let (reopened, refreshed) = try await setup(fixture)
    defer { reopened.close() }
    XCTAssertEqual(refreshed.applied, fixture.state.withLock { $0.grants != "[]" })
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
  }

  func testExplicitAllowSavesAndContinuesOnceAndRefreshDoesNotRepeatIt() async throws {
    let fixture = PermissionHTTPFixture()
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    card.duration = .week
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertTrue(card.applied)
    let refreshed = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(refreshed.grants.first?.action, .allow)
    await card.confirm()
    await conversation.refresh()
    let requests = fixture.state.withLock { $0.requests }
    XCTAssertEqual(requests.filter { $0.httpMethod == "PUT" }.count, 1)
    XCTAssertEqual(requests.filter { $0.url!.path == "/api/chat/events" }.count, 1)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
    let sent = try XCTUnwrap(requests.first { $0.url!.path == "/api/chat/events" })
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(sent)) as? [String: Any])
    // The continuation keeps the chat's saved computer access instead of restating it.
    XCTAssertNil(body["cloudBrowserEnabled"])
    XCTAssertNil(body["computerUseHostId"])
  }

  func testUncertainResumeReadsAcceptedEventBeforeExplicitRetry() async throws {
    var state = PermissionHTTPFixture.State()
    state.loseResumeResponseOnce = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertTrue(card.needsContinuation)
    let owner = UUID()
    conversation.permissionActions.activate(owner: owner)
    conversation.permissionActions.deactivate()
    for _ in 0..<80 {
      let url = try XCTUnwrap(
        URL(
          string: PermissionHTTPFixture.actionURL(callback: false), relativeTo: fixture.http.baseURL
        ))
      let action = try XCTUnwrap(
        ChatPermissionAction(
          url: url, threadID: UUID().uuidString))
      _ = conversation.permissionActions.resources.read(action)
    }
    conversation.permissionActions.activate(owner: UUID())
    await card.loadIfNeeded()
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertFalse(card.needsContinuation)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 1)
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.url!.path == "/api/chat/events" }.count }, 1)
  }

  func testUncertainGrantReadsServerStateAndOnlyContinuesAfterRetry() async throws {
    var state = PermissionHTTPFixture.State()
    state.loseApplyResponseOnce = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertTrue(card.applied)
    XCTAssertTrue(card.needsContinuation)
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    await card.confirm()
    XCTAssertNil(card.error)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 1)
  }

  func testDeniedWriteCanRetryAndClosingPreventsFurtherMutations() async throws {
    var state = PermissionHTTPFixture.State()
    state.failApplyOnce = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture, action: "deny")
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertFalse(card.applied)
    await card.confirm()
    XCTAssertNil(card.error)
    let saved = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(saved.grants.first?.action, .deny)
    XCTAssertNil(saved.grants.first?.expiresAt)
    conversation.close()
    let requests = fixture.state.withLock { $0.requests.count }
    await card.confirm()
    await card.refresh()
    XCTAssertEqual(fixture.state.withLock { $0.requests.count }, requests)
  }

  func testExistingGrantDefaultsExpiredAndMissingMetadataAreReadOnlyUntilExplicitConfirm()
    async throws
  {
    for variant in 0..<4 {
      var state = PermissionHTTPFixture.State()
      if variant == 0 { state.grants = PermissionHTTPFixture.grant() }
      if variant == 1 { state.defaultPolicy = "allow" }
      if variant == 2 {
        state.grants = PermissionHTTPFixture.grant(expiration: "2020-01-01T00:00:00Z")
      }
      if variant == 3 { state.missingMetadata = true }
      let fixture = PermissionHTTPFixture(initial: state)
      let (conversation, card) = try await setup(fixture)
      defer { conversation.close() }
      await card.refresh()
      XCTAssertEqual(card.applied, variant < 2)
      XCTAssertEqual(card.canConfirm, variant == 2)
      XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
    }
  }

  func testConfirmUsesTheDisplayedSharedReadAfterAnotherCardRefreshesUnavailableMetadata()
    async throws
  {
    var state = PermissionHTTPFixture.State()
    state.missingMetadata = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    XCTAssertFalse(card.canConfirm)
    let url = try XCTUnwrap(
      URL(
        string: PermissionHTTPFixture.actionURL(callback: false), relativeTo: fixture.http.baseURL))
    let action = try XCTUnwrap(
      ChatPermissionAction(
        url: url, threadID: PermissionHTTPFixture.threadID))
    fixture.state.withLock { $0.missingMetadata = false }
    await conversation.permissionActions.card(action).refresh()
    let displayed = try await card.read.load()
    XCTAssertTrue(card.canConfirm(reviewing: displayed))
    await card.confirm(reviewing: displayed)
    XCTAssertNil(card.error)
    let saved = try await ChatPermissions(client: fixture.http.client).load(card.action)
    XCTAssertEqual(saved.grants.first?.action, .allow)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 1)
  }

  func testContinuationCannotSilentlyRegrantARevokedSinglePermission() async throws {
    var state = PermissionHTTPFixture.State()
    state.loseApplyResponseOnce = true
    let fixture = PermissionHTTPFixture(initial: state)
    let (conversation, card) = try await setup(fixture)
    defer { conversation.close() }
    await card.confirm()
    XCTAssertTrue(card.applied)
    XCTAssertTrue(card.needsContinuation)
    fixture.state.withLock { $0.grants = "[]" }
    await card.confirm()
    XCTAssertNotNil(card.error)
    XCTAssertFalse(card.applied)
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 1)
    await card.refresh()
    await card.confirm()
    XCTAssertTrue(card.applied)
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" }.count }, 2)
    XCTAssertTrue(conversation.messages.contains { $0.text == "Continue after permission" })
  }

  func testEquivalentCardsShareOriginalHTTPWithoutSharingMutationIdentity() async throws {
    let began = expectation(description: "Shared metadata HTTP began")
    let gate = ModelResponseGate()
    let fixture = PermissionHTTPFixture { request in
      if request.url!.path == "/api/connector-catalog/gmail/permissions" {
        began.fulfill()
        await gate.wait()
      }
    }
    let conversation = makeConversation(fixture)
    conversation.setDetailVisible(true, owner: UUID())
    let first = conversation.permissionActions.card(try descriptor(fixture))
    let secondURL = try XCTUnwrap(
      URL(
        string: PermissionHTTPFixture.actionURL(duration: "24h") + "&reason=Another%20card",
        relativeTo: fixture.http.baseURL))
    let second = conversation.permissionActions.card(
      try XCTUnwrap(
        ChatPermissionAction(
          url: secondURL, threadID: PermissionHTTPFixture.threadID)))
    let one = Task { await first.loadIfNeeded() }
    let two = Task { await second.loadIfNeeded() }
    addTeardownBlock { @MainActor in
      conversation.close()
      one.cancel()
      two.cancel()
      gate.open()
      await one.value
      await two.value
    }
    await fulfillment(of: [began], timeout: 3)
    one.cancel()
    gate.open()
    await one.value
    await two.value
    XCTAssertTrue(second.hasPermission)
    XCTAssertFalse(second.applied)
    XCTAssertEqual(first.duration, .hour)
    XCTAssertEqual(second.duration, .day)
    assertPermissionReadCounts(fixture, count: 1)
    XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
  }

  func testDetailRetirementCancelsOriginalHTTPAndReentryRejectsTheOldResult() async throws {
    for close in [false, true] {
      let began = expectation(description: "Original permission HTTP began")
      let cancelled = expectation(description: "Original permission HTTP cancelled")
      let gate = ModelResponseGate()
      let attempts = Mutex(0)
      let fixture = PermissionHTTPFixture { request in
        if request.url!.path == "/api/connector-catalog/gmail/permissions" {
          let attempt = attempts.withLock {
            $0 += 1
            return $0
          }
          if attempt == 1 {
            await withTaskCancellationHandler {
              began.fulfill()
              await gate.wait()
            } onCancel: {
              cancelled.fulfill()
            }
          }
        }
      }
      let conversation = makeConversation(fixture)
      let owner = UUID()
      conversation.setDetailVisible(true, owner: owner)
      let card = conversation.permissionActions.card(try descriptor(fixture))
      let pending = Task { await card.loadIfNeeded() }
      addTeardownBlock { @MainActor in
        conversation.close()
        pending.cancel()
        gate.open()
        await pending.value
      }
      await fulfillment(of: [began], timeout: 3)
      if close { conversation.close() } else { conversation.setDetailVisible(false, owner: owner) }
      await fulfillment(of: [cancelled], timeout: 3)
      await card.refresh()
      XCTAssertFalse(card.canConfirm)
      if !close {
        fixture.state.withLock { $0.grants = PermissionHTTPFixture.grant() }
        conversation.setDetailVisible(true, owner: UUID())
        await card.loadIfNeeded()
        XCTAssertTrue(card.applied)
      }
      gate.open()
      await pending.value
      XCTAssertEqual(card.applied, !close)
      XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    }
  }

  func testDeniedReadRemainsFailedUntilExplicitRetryWithoutWritingOrContinuing() async throws {
    for status in [401, 403, 426] {
      var state = PermissionHTTPFixture.State()
      state.metadataStatus = status
      // The denial cancels the concurrent grant read, which may not have reached the server yet.
      // Hold the denial until it has, and count each read where it arrives.
      let reads = Mutex<[String]>([])
      let grantRead = expectation(description: "Grant read reached the server")
      grantRead.assertForOverFulfill = false
      let denial = ModelResponseGate()
      let fixture = PermissionHTTPFixture(initial: state) { request in
        guard PermissionHTTPFixture.isPermissionRead(request), let path = request.url?.path else {
          return
        }
        reads.withLock { $0.append(path) }
        if path == "/api/connector-permissions" { grantRead.fulfill() }
        if path == "/api/connector-catalog/gmail/permissions" { await denial.wait() }
      }
      let conversation = makeConversation(fixture)
      defer {
        denial.open()
        conversation.close()
      }
      conversation.setDetailVisible(true, owner: UUID())
      let card = conversation.permissionActions.card(try descriptor(fixture))
      let load = Task { await card.loadIfNeeded() }
      await fulfillment(of: [grantRead], timeout: 3)
      denial.open()
      await load.value
      XCTAssertFalse(card.canConfirm)
      XCTAssertNil(card.snapshot)
      fixture.state.withLock { $0.metadataStatus = 200 }
      await card.loadIfNeeded()
      XCTAssertFalse(card.canConfirm)
      assertPermissionReadCounts(reads.withLock { $0 }, count: 1)
      await card.refresh()
      XCTAssertTrue(card.canConfirm)
      assertPermissionReadCounts(reads.withLock { $0 }, count: 2)
      XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
      XCTAssertTrue(fixture.state.withLock { $0.events.isEmpty })
    }
  }

  private func setup(
    _ fixture: PermissionHTTPFixture, action: String = "allow", callback: Bool = true
  ) async throws
    -> (ConversationStore, PermissionActionStore)
  {
    let conversation = makeConversation(fixture)
    await conversation.refresh()
    // Exercise the production permission scope without starting unrelated chat summary demand.
    conversation.permissionActions.activate(owner: UUID())
    let card = conversation.permissionActions.card(
      try descriptor(fixture, action: action, callback: callback))
    await card.refresh()
    XCTAssertNil(card.error)
    return (conversation, card)
  }

  private func descriptor(
    _ fixture: PermissionHTTPFixture, action: String = "allow", callback: Bool = true
  ) throws -> ChatPermissionAction {
    let url = try XCTUnwrap(
      URL(
        string: PermissionHTTPFixture.actionURL(action: action, callback: callback),
        relativeTo: fixture.http.baseURL)
    )
    return try XCTUnwrap(
      ChatPermissionAction(
        url: url, threadID: PermissionHTTPFixture.threadID))
  }

  private func assertPermissionReadCounts(
    _ fixture: PermissionHTTPFixture, count: Int, file: StaticString = #filePath, line: UInt = #line
  ) {
    assertPermissionReadCounts(
      fixture.state.withLock { $0.requests.map { $0.url!.path } }, count: count, file: file,
      line: line)
  }

  private func assertPermissionReadCounts(
    _ paths: [String], count: Int, file: StaticString = #filePath, line: UInt = #line
  ) {
    for path in [
      "/api/connector-permissions",
      "/api/connector-catalog/gmail/permissions"
    ] {
      XCTAssertEqual(paths.filter { $0 == path }.count, count, path, file: file, line: line)
    }
  }
}
