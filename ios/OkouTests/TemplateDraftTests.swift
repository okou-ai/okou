import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class TemplateDraftTests: XCTestCase {
  private func catalog() async throws -> [ChatTemplate] {
    let api = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/builtin-templates" else {
        throw URLError(.unsupportedURL)
      }
      return .presentationCatalog
    }
    return try await ChatCommands(client: api.client, sync: ChatSync(client: api.client))
      .builtinTemplates()
  }

  func testAnotherTemplateReplacesTheFirstAndKeepsWhatWasWritten() async throws {
    let templates = try await catalog()
    let server = DraftServer()
    let draft = server.composer(storage: server.storage())
    defer { draft.close() }
    draft.text = "Numbers for the board"
    draft.choose(templates[0])
    draft.choose(templates[1])

    await draft.synchronize()
    let saved = try await server.readBack().draftUserMessage
    XCTAssertEqual(saved?.templates.count, 1)
    XCTAssertTrue(templates[1].matches(try XCTUnwrap(saved?.templates.first)))
    XCTAssertEqual(saved?.text, "Numbers for the board")
  }

  func testChangingOrClearingTheTaskDropsItsTemplateAndKeepsTheText() async throws {
    let templates = try await catalog()
    let template = try XCTUnwrap(templates.first)
    let choices: [(ChatCreationOptions.Mode?, [String])] = [
      (.website, ["Create a website."]), (nil, [])
    ]
    for (mode, context) in choices {
      let server = DraftServer()
      let draft = server.composer(storage: server.storage())
      defer { draft.close() }
      draft.text = "A spring launch"
      draft.choose(template)
      XCTAssertEqual(draft.submissionDocument?.templates.count, 1)
      draft.choose(mode)

      let message = try XCTUnwrap(draft.submissionDocument)
      XCTAssertTrue(message.templates.isEmpty)
      XCTAssertEqual(message.text, "A spring launch")
      let instructions = message.parts.filter { $0["type"] == .string("additional_info") }
      XCTAssertEqual(instructions.compactMap { $0["text"]?.string }, context)
    }
  }

  func testATemplateAloneCanBeSentAndRemovingItLeavesNothingToSend() async throws {
    let templates = try await catalog()
    let server = DraftServer()
    let draft = server.composer(storage: server.storage())
    defer { draft.close() }
    draft.choose(templates[0])
    XCTAssertTrue(draft.hasContent && draft.canSend)
    XCTAssertEqual(draft.submissionDocument?.templates.count, 1)

    draft.removeTemplate(keepingTask: false)
    XCTAssertFalse(draft.hasContent)
    XCTAssertNil(draft.submissionDocument)
  }

  /// The composer of a workspace with these switches, over a draft that already has a task.
  private func composer(
    enabled: [String]
  ) async throws -> (host: UIViewController, draft: ComposerDraftStore) {
    let api = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/feature-switches/enabled":
        return try ChatHTTPResponse(json: ["enabled": enabled])
      case "/api/user-templates": return .init(body: "[]")
      case "/api/builtin-templates":
        return .init(
          body: """
            {"presentations":[],"illustrations":[],"documents":[],"websites":[],"workflows":[],
            "posters":[],"technicalImages":[],"productMaterialImages":[]}
            """)
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let models = ChatModelStore(
      client: api.client, webURL: api.baseURL, didFail: { XCTFail("\($0)") })
    let selection = ChatModelSelectionStore(models: models)
    let commands = ChatCommands(client: api.client, sync: ChatSync(client: api.client))
    let draft = ComposerDraftStore(
      target: .unassigned, commands: commands, graph: models.stateStore,
      didFail: { XCTFail("\($0)") })
    addTeardownBlock { @MainActor in
      draft.close()
      selection.close()
      models.close()
    }
    await selection.open()
    draft.text = "A spring launch"
    draft.choose(.website)
    let source = ComposerTemplateSource(
      commands: commands, store: models.stateStore,
      didFail: { XCTFail("\($0)") })
    let host = UIHostingController(
      rootView: StoreProvider(models.stateStore) {
        ChatComposerView(
          isBusy: false, showsProgress: false, canStop: false, needsUpgrade: false, error: nil,
          attachmentURL: api.baseURL, draftState: draft, submit: {}, refresh: nil,
          modelSelection: selection, placeholder: "Ask anything", offersTasks: true)
      }
      .environment(\.composerTemplates, source))
    return (host, draft)
  }

  private func placeholder(in host: UIViewController) -> String? {
    mentionInputs(in: host.view).first?.placeholder.text
  }

  func testATaskStaysWithItsMessageWhileTemplatesAreRolledOut() async throws {
    let (host, draft) = try await composer(enabled: ["iosComposerTemplates"])
    let window = try await mountNativeHost(host) { [self] _ in placeholder(in: host) != nil }
    defer { unmount(window) }
    XCTAssertEqual(placeholder(in: host), ChatCreationOptions.Mode.website.placeholder)
    XCTAssertNotEqual(draft.submissionDocument, draft.value.draftUserMessage)
  }

  func testWithoutTheRolloutATaskNeitherShowsNorJoinsTheMessage() async throws {
    let (host, draft) = try await composer(enabled: [])
    let window = try await mountNativeHost(host) { [self] _ in placeholder(in: host) != nil }
    defer { unmount(window) }
    XCTAssertEqual(placeholder(in: host), "Ask anything")
    try await eventually { draft.submissionDocument == draft.value.draftUserMessage }
    XCTAssertEqual(draft.submissionDocument?.text, "A spring launch")
  }
}
