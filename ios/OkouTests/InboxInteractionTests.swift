import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class InboxInteractionTests: XCTestCase {
  private let id = ThreadActionsFixture.thread

  func testAnArchivedChatCanBeDiscoveredByItsUnreadDeliveryWhileMutedChatsStayQuiet() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    let inbox = try app.graph.get(app.sidebar.presentation)
    XCTAssertTrue(inbox.hasHiddenArchivedChats)
    XCTAssertFalse(inbox.chats.threadIDs.contains(SearchUnreadFixture.id(5)))
    app.sidebar.select(.unread)
    let unread = try app.graph.get(app.sidebar.presentation)
    XCTAssertEqual(
      Set(unread.chats.threadIDs), [SearchUnreadFixture.id(2), SearchUnreadFixture.id(5)])
    app.sidebar.select(.muted)
    let muted = try app.graph.get(app.sidebar.presentation)
    XCTAssertEqual(muted.chats.threadIDs, [SearchUnreadFixture.id(3)])
  }

  func testMarkingEverythingReadDoesNotStopAnActiveChat() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    await app.list.markAllRead()
    XCTAssertEqual(fixture.state.value.withLock { $0.unread }, [3])
    XCTAssertEqual(
      app.list.threads.first { $0.id == SearchUnreadFixture.id(1) }?.indicator, .active)
    XCTAssertFalse(try app.graph.get(app.sidebar.hasUnreadThreads))
  }

  func testReadingAnotherChatDuringRefreshKeepsTheRunningChatUntilItFinishes() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    let running = SearchUnreadFixture.id(1)
    let opened = SearchUnreadFixture.id(2)
    let refreshing = HTTPResponseGate()
    let releaseIndicators = HTTPResponseGate()
    let reading = HTTPResponseGate()
    let releaseRead = HTTPResponseGate()
    fixture.state.value.withLock {
      $0.indicatorsStarted = { refreshing.open() }
      $0.indicatorsGate = releaseIndicators
      $0.readStarted = { reading.open() }
      $0.readGate = releaseRead
    }

    async let refresh: Void = app.list.refreshIndicators()
    await refreshing.wait()
    async let receipt = app.commands.markRead(threadID: opened)
    await reading.wait()
    releaseIndicators.open()
    await refresh
    XCTAssertEqual(app.list.threads.first { $0.id == running }?.indicator, .active)

    releaseRead.open()
    app.list.markRead(opened, through: try await receipt)
    XCTAssertNil(app.list.threads.first { $0.id == opened }?.indicator)
    fixture.state.value.withLock { $0.firstChatActive = false }
    await app.list.refreshIndicators()
    XCTAssertEqual(app.list.threads.first { $0.id == running }?.indicator, .unread)
  }

  func testAManualUnreadReceiptUpdatesTheActualRowAndFilterTogether() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    let thread = try XCTUnwrap(app.list.threads.first { $0.id == SearchUnreadFixture.id(4) })
    let ok = await app.list.setRead(thread, read: false)
    XCTAssertTrue(ok)
    app.sidebar.select(.unread)
    XCTAssertTrue(try app.graph.get(app.sidebar.presentation).chats.threadIDs.contains(thread.id))
    XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["unread"])
  }

  func testARejectedReadLeavesTheConversationInTheUnreadList() async throws {
    let fixture = SearchUnreadFixture()
    fixture.state.value.withLock { $0.failWrites = true }
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    let item = try XCTUnwrap(app.list.threads.first { $0.id == SearchUnreadFixture.id(2) })
    let changed = await app.list.setRead(item, read: true)
    XCTAssertFalse(changed)
    XCTAssertNotNil(app.list.error)
    app.sidebar.select(.unread)
    XCTAssertTrue(try app.graph.get(app.sidebar.presentation).chats.threadIDs.contains(item.id))
  }

  func testLocalSearchAndMentionsShareOneColdSyncWithoutCatalogRequests() async throws {
    let reads = Mutex(0)
    let api = ChatHTTPFixture.api { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/artifacts/sync", query: ["favoritesSince": "-1"])
      else { throw URLError(.unsupportedURL) }
      reads.withLock { $0 += 1 }
      return ChatHTTPResponse(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "favorites":{"reset":true,"throughSeq":2,"more":false,"deletes":[],"upserts":[
          {"artifactId":"a","createdAt":"2026-12-31T00:00:00.000000Z"},
          {"artifactId":"shared","createdAt":"2026-12-31T00:00:00.000001Z"}]},
          "reset":true,"throughSeq":2,"more":false,"deletes":[],"upserts":[
          {"threadId":"t","artifact":{"id":"a","kind":"image","title":"Photo","category":"image"}},
          {"threadId":"hidden","artifact":{"id":"b","kind":"file","title":"Photo 2","category":"document"}}]}
          """)
    }
    let app = api.workspace()
    defer { app.close() }
    app.search.present()
    app.search.updateQuery("PH")
    let mentions = app.newComposer.mentionSearch
    let visible = ChatThread(id: "t", title: "Trip", createdAt: .now, updatedAt: .now, sortAt: .now)
    let hidden = ChatThread(
      id: "hidden", title: "Hidden", createdAt: .now, updatedAt: .now, sortAt: .now, isHidden: true)
    let source = ComposerMentionSource(threads: [visible, hidden])
    let directory = app.settingsResources.artifactDirectory
    mentions.updateArtifacts(.init(keyword: "ph", source: source, directory: directory))
    let results = try app.graph.get(app.search.artifactsValue)
    let candidates = try app.graph.get(mentions.artifacts)
    let rows = try await results.value
    let matches = try await candidates.value
    XCTAssertEqual(rows.map(\.id), ["b", "a"])
    XCTAssertNil(rows.first?.favoritedAt)
    XCTAssertEqual(rows.last?.favoritedAt, "2026-12-31T00:00:00.000000Z")
    XCTAssertEqual(matches.values.map(\.referenceID), ["a"])
    XCTAssertEqual(matches.values.first?.detail, "Trip")
    mentions.updateArtifacts(
      .init(keyword: "ph", source: source.rankingArtifacts(true), directory: directory))
    let ranked = try await app.graph.get(mentions.artifacts).value
    XCTAssertTrue(ranked.values.isEmpty)
    XCTAssertEqual(reads.withLock { $0 }, 1)
  }

  func testSearchBeforeOpeningAChatUsesSkillLabelsAndInsertsTheSavedCommand() async throws {
    let api = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/feature-switches/enabled") {
        return ChatHTTPResponse(body: #"{"enabled":["workflowAsSkills"]}"#)
      }
      if matchesChatRequest(request, method: "GET", path: "/api/workflows") {
        return ChatHTTPResponse(
          body: """
            [{"id":"95ad59d0-faf9-43b5-a9b8-5be53c3e8af6","name":"weekly-review","displayName":"Weekly review"}]
            """)
      }
      throw URLError(.unsupportedURL)
    }
    let app = api.workspace()
    defer { app.close() }
    app.search.present()
    let switches = try await app.graph.get(app.search.featureSwitches).value
    XCTAssertTrue(switches.workflowAsSkills)
    let matches = try await app.graph.get(app.search.workflowsValue).value
    let saved = try XCTUnwrap(matches.first { $0.title == "Weekly review" })
    app.search.dismiss()
    app.newChatDraft = "Keep my draft"
    app.useWorkflow(named: saved.name)
    XCTAssertEqual(app.newChatDraft, "/weekly-review Keep my draft")
  }

  func testSearchDeliversAPersistedMessageAndNavigatesToItsConversation() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    app.search.present()
    app.search.updateQuery("  Needle ")
    let results = try await app.graph.get(app.search.messagesValue).value
    let hit = try XCTUnwrap(results.first)
    XCTAssertTrue(hit.matchedMessage.content.contains("needle"))
    let opened = await app.openSearchResult(hit.chatThreadId)
    XCTAssertTrue(opened)
    XCTAssertEqual(app.selectedThreadID, hit.chatThreadId)
    XCTAssertFalse(app.search.isPresented)
  }

  func testDismissingSearchInvalidatesItsPendingNavigation() async throws {
    let service = SearchUnreadFixture()
    let app = service.workspace()
    defer { app.close() }
    await app.list.refresh()
    app.search.present()
    app.search.updateQuery("chat 34")
    let match = try XCTUnwrap(app.search.titleResults(in: app.list.threads).first)
    app.search.dismiss()
    let selected = await app.openSearchResult(match.id)
    XCTAssertFalse(selected)
    XCTAssertNil(app.selectedThreadID)
    XCTAssertEqual(match.id, SearchUnreadFixture.id(34))
  }

  func testRemovedSearchResultKeepsTheCurrentQueryAndAnActionableError() async throws {
    let service = SearchUnreadFixture()
    let app = service.workspace()
    defer { app.close() }
    app.search.present()
    app.search.updateQuery("missing")
    let selected = await app.openSearchResult(storeThreadID)
    XCTAssertFalse(selected)
    XCTAssertTrue(app.search.isPresented)
    XCTAssertEqual(app.search.query, "missing")
    XCTAssertNotNil(app.search.openingError)
  }

  func testEditTitleRecoversTheExactTextAfterAnUnconfirmedSave() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    service.reject("rename")
    app.list.beginRename(id)
    let initial = try XCTUnwrap(app.list.renameRequest?.id)
    app.list.renameTitle = "Plan 🧭"
    await app.list.saveRename()
    XCTAssertNotEqual(app.list.renameRequest?.id, initial)
    XCTAssertNotNil(app.list.renameRequest?.error)
    XCTAssertEqual(app.list.renameTitle, "Plan 🧭")
    await app.list.saveRename()
    XCTAssertNil(app.list.renameRequest)
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.title, "Plan 🧭")
    XCTAssertEqual(service.writes.compactMap(\.title), ["Plan 🧭", "Plan 🧭"])
  }

  func testAClosedRenameEditorCannotSubmitItsPreviousTitle() async throws {
    let fixture = ThreadActionsFixture()
    let app = await fixture.open()
    defer { app.close() }
    app.list.beginRename(id)
    app.list.renameTitle = "not saved"
    app.list.cancelRename()
    await app.list.saveRename()
    XCTAssertTrue(fixture.writes.isEmpty)
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.title, "Planning a useful week")
  }

  func testArchivingTheLastChatOutsideAProjectKeepsTheInboxPopulated() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    await app.projects.activate()
    let archived = await app.setArchived(id, archived: true)
    XCTAssertTrue(archived)
    let inbox = try app.graph.get(app.sidebar.presentation)
    XCTAssertEqual(inbox.projects.map(\.id), [ThreadActionsFixture.project])
    XCTAssertTrue(inbox.chats.isEmpty)
    XCTAssertFalse(inbox.isEmpty)
    app.sidebar.select(.archived)
    XCTAssertEqual(try app.graph.get(app.sidebar.presentation).chats.threadIDs, [id])
  }

  func testArchiveFromAnOpenChatCanBeUndoneWithoutLosingItsDraft() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    app.selectChat(id)
    let original = try XCTUnwrap(app.selectedConversation)
    original.draft = "come back"
    let done = await app.setArchived(id, archived: true, leaveDetail: true)
    XCTAssertTrue(done)
    XCTAssertTrue(app.sidebarInteraction.isOpen)
    XCTAssertEqual(app.selectedThreadID, id)
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.isArchived, true)
    let inbox = try app.graph.get(app.sidebar.presentation)
    XCTAssertTrue(inbox.isEmpty)
    XCTAssertTrue(inbox.hasHiddenArchivedChats)
    let undo = try XCTUnwrap(app.threadFeedback)
    await app.navigationActions.performThreadFeedback(undo.id)
    XCTAssertEqual(
      service.writes.filter { $0.action.contains("archive") }.map(\.action),
      ["archive", "unarchive"])
    XCTAssertEqual(app.selectedThreadID, id)
    XCTAssertTrue(app.sidebarInteraction.showsChat)
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.isArchived, false)
    XCTAssertEqual(app.selectedConversation?.draft, "come back")
  }

  func testRetryingAnUnconfirmedArchiveKeepsItsEventIdentity() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    service.reject("archive")
    let archived = await app.setArchived(id, archived: true)
    XCTAssertFalse(archived)
    let retry = try XCTUnwrap(app.threadFeedback)
    await app.navigationActions.performThreadFeedback(retry.id)
    try service.assertRetried("archive")
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.isArchived, true)
  }

  func testUndoingAnUnmutePreservesUnreadReplies() async throws {
    let service = ThreadActionsFixture(muted: true)
    let app = await service.open()
    defer { app.close() }
    await app.setMuted(id, muted: false)
    XCTAssertEqual(service.writes.map(\.action), ["mark-read", "unmute"])
    XCTAssertTrue(service.state.value.withLock { !$0.unread && !$0.muted })
    // A reply arriving after unmute must not be acknowledged by Undo.
    service.state.value.withLock { $0.unread = true }
    let undo = try XCTUnwrap(app.threadFeedback)
    await app.navigationActions.performThreadFeedback(undo.id)
    XCTAssertEqual(service.writes.map(\.action), ["mark-read", "unmute", "mute"])
    XCTAssertTrue(service.state.value.withLock { $0.unread && $0.muted })
  }

  func testADeletedConversationCannotBeResurrectedByAnOldUndoButton() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    await app.setArchived(id, archived: true)
    let stale = try XCTUnwrap(app.threadFeedback)
    let deleted = await app.deleteThread(id)
    XCTAssertTrue(deleted)
    await app.navigationActions.performThreadFeedback(stale.id)
    XCTAssertFalse(app.list.threads.contains { $0.id == id })
    XCTAssertFalse(service.writes.contains { $0.action == "unarchive" })
  }

  func testDeleteRetryIssuesOneLogicalRemovalAndRetiresTheConversation() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    service.reject("delete")
    let ok = await app.deleteThread(id)
    XCTAssertFalse(ok)
    let feedback = try XCTUnwrap(app.threadFeedback)
    await app.navigationActions.performThreadFeedback(feedback.id)
    try service.assertRetried("delete")
    XCTAssertNil(app.conversation(for: id))
  }

  func testUnconfirmedMoveStaysInTheChosenFolderAndRetriesTheSameMove() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    let before = try XCTUnwrap(app.list.threads.first { $0.id == id })
    let project =
      before.projectId == ThreadActionsFixture.project
      ? ThreadActionsFixture.otherProject : ThreadActionsFixture.project
    service.reject("project")
    let moved = await app.moveToProject(id, projectID: project)
    XCTAssertFalse(moved)
    XCTAssertNotEqual(before.projectId, project)
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.projectId, project)
    let problem = try XCTUnwrap(app.threadFeedback)
    XCTAssertEqual(problem.threadID, id)
    await app.navigationActions.performThreadFeedback(problem.id)
    try service.assertRetried("project")
    XCTAssertEqual(app.list.threads.first { $0.id == id }?.projectId, project)
  }

  func testOnlyFirstPartyChatLinksCanRevealASpecificRun() throws {
    let root = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let path = "/chats/\(id)#run-\(storeRunID)"
    let valid = try XCTUnwrap(URL(string: path, relativeTo: root))
    let outside = try XCTUnwrap(URL(string: "https://other.invalid" + path))
    XCTAssertEqual(
      ChatLinkDestination(url: valid, webURL: root),
      ChatLinkDestination(threadID: id, runID: storeRunID))
    XCTAssertNil(ChatLinkDestination(url: outside, webURL: root))
  }
}
