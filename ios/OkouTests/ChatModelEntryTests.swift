import CCStateSwiftUI
import ChatDataTestSupport
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatModelEntryTests: XCTestCase {
  func testColdComposerLoadsModelSettingsWithoutPreloadingOrReplacingTheEditor() async throws {
    let requested = expectation(description: "Mounted composer requests model settings")
    let loaded = expectation(description: "The mounted composer consumed model settings")
    let (responses, response) = AsyncStream<Void>.makeStream()
    defer { response.finish() }
    let fixture = ChatHTTPFixture { request in
      if request.url?.path == "/api/v2/models" {
        requested.fulfill()
        for await _ in responses { break }
      }
      let result = try ModelHTTPFixtures.response(request)
      return result
    }
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    addTeardownBlock { @MainActor in await workspace.close().value }
    let host = UIHostingController(
      rootView: ModelEntryComposer(workspace: workspace, didLoadModels: { loaded.fulfill() }))
    let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.first as? UIWindowScene)
    let window = UIWindow(windowScene: scene)
    window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
    window.rootViewController = host
    window.makeKeyAndVisible()
    defer { unmount(window) }
    host.view.layoutIfNeeded()
    try await eventually { self.textView(in: host.view)?.window === window }
    await fulfillment(of: [requested], timeout: 3)
    let input = try XCTUnwrap(textView(in: host.view))
    try await focusMentionInput(input)
    input.insertText("Keep this draft while models load")
    let selection = NSRange(location: 5, length: 4)
    input.selectedRange = selection
    response.yield()
    try await waitForBusinessResult(watching: workspace.newModelSelection) {
      workspace.modelStore.configuration?.defaultSelection.model == "codex-model"
    }
    await fulfillment(of: [loaded], timeout: 3)
    let current = try XCTUnwrap(textView(in: host.view))
    XCTAssertTrue(current.isFirstResponder)
    XCTAssertEqual(current.text, "Keep this draft while models load")
    XCTAssertEqual(current.selectedRange, selection)
  }

  private func textView(in view: UIView) -> ComposerTextView? {
    if let input = view as? ComposerTextView { return input }
    return view.subviews.lazy.compactMap { self.textView(in: $0) }.first
  }
}

private struct ModelEntryComposer: View {
  let workspace: WorkspaceStore
  let didLoadModels: () -> Void
  var body: some View {
    StoreProvider(workspace.graph) {
      ModelEntryContent(workspace: workspace, didLoadModels: didLoadModels)
    }
  }
}

/// Renders the composer and reports when the model configuration it resolves has loaded.
private struct ModelEntryContent: View {
  let workspace: WorkspaceStore
  let didLoadModels: () -> Void
  @ResolvedValue private var models: ChatModelStore.Snapshot?

  init(workspace: WorkspaceStore, didLoadModels: @escaping () -> Void) {
    self.workspace = workspace
    self.didLoadModels = didLoadModels
    _models = ResolvedValue(workspace.modelStore.snapshotValue)
  }

  var body: some View {
    VStack {
      Spacer()
      ChatComposerView(
        isBusy: false, showsProgress: false, canStop: false,
        needsUpgrade: false, error: nil, attachmentURL: workspace.webURL,
        draftState: workspace.newComposer,
        submit: {}, refresh: nil, modelSelection: workspace.newModelSelection)
    }
    .onChange(of: models?.configuration?.defaultSelection.model) { _, model in
      if model != nil { didLoadModels() }
    }
  }
}
