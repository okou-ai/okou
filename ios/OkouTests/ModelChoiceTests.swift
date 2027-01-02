import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ModelChoiceTests: XCTestCase {
  private func picker(_ id: String? = nil) async -> ChatModelSelectionStore {
    let http = ChatHTTPFixture.api { try ModelHTTPFixtures.response($0) }
    let catalog = ChatModelStore(
      client: http.client, didFail: { XCTFail("\($0)") })
    let menu = ChatModelSelectionStore(models: catalog, threadID: id)
    addTeardownBlock { @MainActor in
      menu.close()
      catalog.close()
    }
    await menu.open()
    return menu
  }

  func testOneOffModelChoiceResetsBeforeTheNextConversation() async {
    let picker = await picker()
    let changed = await picker.apply(picker.selection.choosing(model: "claude-model"))
    XCTAssertTrue(changed)
    XCTAssertEqual(picker.captureNewChatSelection().model, "claude-model")
    XCTAssertTrue(picker.canSaveForFutureChats)
    picker.resetNewChat()
    XCTAssertEqual(picker.selection.model, "codex-model")
    XCTAssertFalse(picker.canSaveForFutureChats)
  }

  func testFastModeDoesNotTransferAcrossProviders() async throws {
    let picker = await picker()
    let config = try XCTUnwrap(picker.models.configuration)
    let faster = picker.selection.choosing(fast: true, in: config)
    XCTAssertEqual(faster.serviceTier, "priority")
    await picker.apply(faster.choosing(model: "claude-model"))
    XCTAssertEqual(picker.selection.model, "claude-model")
    XCTAssertNil(picker.selection.serviceTier)
    XCTAssertEqual(picker.effectiveEffort, "extra")
  }

  func testChangingEffortRemembersEachModelIndependently() async throws {
    let picker = await picker()
    let config = try XCTUnwrap(picker.models.configuration)
    await picker.apply(picker.selection.choosing(effort: "low", in: config))
    await picker.apply(
      picker.selection.choosing(model: "claude-model").choosing(effort: "high", in: config))
    XCTAssertEqual(picker.effectiveEffort, "high")
    await picker.apply(picker.selection.choosing(model: "codex-model"))
    XCTAssertEqual(picker.effectiveEffort, "low")
  }

  func testGrokSelectionTracksCatalogAccessAfterAccountChanges() async throws {
    let availability = Mutex("available")
    let http = ChatHTTPFixture.api { request in
      guard request.url?.path == "/api/v2/models" else {
        return try ModelHTTPFixtures.response(request)
      }
      let state = availability.withLock { $0 }
      if state == "removed" { return userModelsResponse() }
      return userModelsResponse(subscriptions: [
        .init(model: "grok-4.7", providerType: "grok", availability: state)
      ])
    }
    let models = ChatModelStore(client: http.client, didFail: { XCTFail("\($0)") })
    let picker = ChatModelSelectionStore(models: models)
    defer {
      picker.close()
      models.close()
    }
    await picker.open()
    let draft = picker.selection.choosing(model: "grok-4.7")
    let changed = await picker.apply(draft)
    XCTAssertTrue(changed)
    XCTAssertTrue(picker.presentation.allowsSending)
    XCTAssertTrue(picker.canSaveForFutureChats)
    XCTAssertEqual(picker.captureNewChatSelection().model, "grok-4.7")
    for state in ["reconnect_required", "plan_restricted", "removed"] {
      availability.withLock { $0 = state }
      await models.refresh([.runModels])
      XCTAssertFalse(picker.presentation.allowsSending, state)
      XCTAssertFalse(picker.canSaveForFutureChats, state)
    }
    picker.resetNewChat()
    let accepted = await picker.apply(draft)
    XCTAssertFalse(accepted)
    XCTAssertNil(picker.selection.model)
  }

  func testExistingChatRestoresItsOwnEffortWithoutChangingFutureDefaults() async {
    let picker = await picker(ModelHTTPFixtures.threadID)
    XCTAssertTrue(picker.hasLoaded)
    XCTAssertEqual(picker.effectiveEffort, "max")
    XCTAssertFalse(picker.canSaveForFutureChats)
    XCTAssertEqual(
      picker.models.configuration?.defaultSelection.modelSettings["codex-model"]?.effort, "ultra")
  }

  private func consent(_ user: String, in folder: CacheTestDirectory) -> AIDataSharingConsent {
    let storage = AIDataSharingConsentStorage(
      apiBaseURL: URL(string: "https://service.example.org")!, userID: user, directory: folder.url)
    return AIDataSharingConsent(storage: storage, graph: makeTestWorkspaceGraph())
  }

  func testDecliningAIDisclosureDoesNotSilentlyAuthorizeTheNextSend() async {
    let owner = consent("one", in: CacheTestDirectory(owner: self))
    let gate = AIDataSharingGate(consent: owner)
    let first = await gate.allows { false }
    let second = await gate.allows { false }
    XCTAssertFalse(first)
    XCTAssertFalse(second)
    let granted = await owner.isGranted()
    XCTAssertFalse(granted)
    await owner.close().value
  }

  func testConsentFollowsTheAccountAcrossRelaunchAndCanBeWithdrawn() async {
    let directory = CacheTestDirectory(owner: self)
    let original = consent("one", in: directory)
    let permitted = await AIDataSharingGate(consent: original).allows { true }
    XCTAssertTrue(permitted)
    await original.close().value
    let guest = consent("two", in: directory)
    let inherited = await guest.isGranted()
    XCTAssertFalse(inherited)
    await guest.close().value
    let returning = consent("one", in: directory)
    let remembered = await returning.isGranted()
    XCTAssertTrue(remembered)
    returning.withdraw()
    await returning.close().value
    let final = consent("one", in: directory)
    let withdrawn = await final.isGranted()
    XCTAssertFalse(withdrawn)
    await final.close().value
  }
}
