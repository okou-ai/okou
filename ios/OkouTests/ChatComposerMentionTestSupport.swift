import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import CoreFoundation
import SwiftUI
import XCTest

@testable import Okou

/// Only the HTTP provider is synthetic. Navigation decoding, workspace scoping,
/// draft persistence, native editors and command delivery use production code.
final class MentionNavigationFixture: Sendable {
  let delivery: AttachmentFlowFixture

  static func thread(_ index: Int) -> String {
    String(format: "74000000-0000-4000-8000-%012d", index)
  }

  static var inlineReferenceDraft: ChatDraftDocument {
    ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string("Before ")]),
      .object([
        "type": .string("chat_thread"), "threadId": .string(thread(31)),
        "titleSnapshot": .string("Archived plan")
      ]),
      .object(["type": .string("text"), "text": .string(" and ")]),
      .object([
        "type": .string("chat_thread"), "threadId": .string(thread(30)),
        "titleSnapshot": .string("Project 30")
      ]),
      .object(["type": .string("text"), "text": .string(" after 🌷")])
    ])
  }

  init(failSend: Bool = false) {
    delivery = AttachmentFlowFixture(
      failSend: failSend,
      threadList: { request in
        switch request.url?.path {
        case "/api/chat-threads/snapshot":
          var threads: [[String: Any]] = (1...30).map {
            Self.row(
              id: Self.thread($0), title: String(format: "Project %02d", $0), day: $0)
          }
          threads.append(
            Self.row(
              id: Self.thread(31), title: "Archived plan", day: 31,
              archived: true))
          threads.append(
            Self.row(
              id: Self.thread(32), title: "Hidden plan", day: 31, hidden: true))
          threads.append(Self.row(id: Self.thread(33), title: "", day: 31))
          threads.append(
            Self.row(
              id: AttachmentFlowFixture.threadID, title: "Current conversation", day: 1))
          threads.append(
            Self.row(
              id: Self.thread(34), title: "Pinned older", day: 1, pinOrder: "a0"
            ))
          threads.append(
            Self.row(
              id: Self.thread(35), title: "Pinned recent", day: 2,
              pinOrder: "a1"))
          return ChatHTTPResponse.threadSnapshot(
            archive: try JSONSerialization.string(withJSONObject: ["chatThreads": threads]))
        case "/api/chat-threads/events":
          return try ChatHTTPResponse.emptyThreadChanges(request)
        case "/api/indicators":
          return try ChatHTTPResponse.emptyIndicators(request)
        default: throw URLError(.unsupportedURL)
        }
      })
  }

  private static func row(
    id: String, title: String, day: Int, archived: Bool = false,
    hidden: Bool = false, pinOrder: String? = nil
  ) -> [String: Any] {
    let date = String(format: "2026-10-%02dT10:00:00Z", day)
    return [
      "id": id, "title": title, "createdAt": date, "updatedAt": date,
      "sortAt": date, "renamedAt": NSNull(),
      "archived": archived, "hidden": hidden, "pinnedAt": pinOrder == nil ? NSNull() : date as Any,
      "pinOrder": pinOrder as Any? ?? NSNull()
    ]
  }

  @MainActor func workspace() async throws -> WorkspaceStore {
    let store = delivery.http.workspace()
    await store.prepareWorkspaceComposer()
    await store.list.refresh()
    XCTAssertNil(store.list.error)
    return store
  }
}

@MainActor
extension WorkspaceStore {
  var mentionTestSource: ComposerMentionSource {
    ComposerMentionSource(threads: list.threads)
  }
}

struct MentionComposerHarness: View {
  private var workspace: WorkspaceStore?
  private var conversation: ConversationStore?
  private var standalone: ComposerDraftStore?
  private var source: ComposerMentionSource?
  private var followup: String?

  init(workspace: WorkspaceStore) {
    self.workspace = workspace
  }

  init(
    conversation: ConversationStore, source: ComposerMentionSource? = nil, followup: String? = nil
  ) {
    self.conversation = conversation
    self.source = source
    self.followup = followup
  }

  init(draft: ComposerDraftStore) {
    standalone = draft
  }

  var body: some View {
    Color.clear.safeAreaBar(edge: .bottom, spacing: 0) {
      if let composer = workspace?.newComposer ?? conversation?.composer ?? standalone {
        // Production provides the session Store at the workspace root.
        StoreProvider(composer.store) {
          ChatComposerView(
            isBusy: conversation?.isSending ?? false, showsProgress: false, canStop: false,
            needsUpgrade: false, error: conversation?.error,
            attachmentURL: conversation?.webURL ?? URL(string: "https://example.invalid")!,
            draftState: composer,
            submit: {
              if let workspace { await workspace.sendNewChat() } else { await conversation?.send() }
            }, refresh: nil,
            mentionSource: source ?? workspace?.mentionTestSource,
            workflowSource: conversation?.workflowSource, recommendedFollowup: followup
          )
          .transaction {
            $0.animation = nil
            $0.disablesAnimations = true
          }
        }
      }
    }
    .composerSuggestionOverlay()
  }
}

@MainActor
func mentionInputs(in view: UIView) -> [ComposerTextView] {
  if let view = view as? ComposerTextView { return [view] }
  return view.subviews.flatMap { mentionInputs(in: $0) }
}

@MainActor
func focusMentionInput(_ input: ComposerTextView) async throws {
  input.becomeFirstResponder()
  try await eventually(message: mentionInputStatus(input)) {
    input.isFirstResponder
  }
}

@MainActor
func mentionInputStatus(_ input: ComposerTextView) -> String {
  "Native composer \(input.accessibilityIdentifier ?? "unidentified"): "
    + "focus: \(input.isFirstResponder); text: \(String(reflecting: input.text)); "
    + "window: \(input.window != nil); current: \(input.isCurrent()); "
    + "marked text: \(input.markedTextRange != nil); settling: \(input.isSettlingComposition); "
    + "bound focus: \(String(describing: (input.delegate as? ChatComposerTextInput.Coordinator)?.input.isFocused)); "
    + "key window: \(String(describing: input.window?.isKeyWindow)); "
    + "scene: \(String(describing: input.window?.windowScene?.activationState))"
}

@MainActor
func mentionState(_ input: ComposerTextView, in host: UIView) -> String {
  let ids = input.mentionEditor?.mentionSuggestions.map(\.referenceID)
  return mentionInputStatus(input)
    + " candidates=\(String(describing: ids)) hosted=\(mentionInputs(in: host).contains { $0 === input })"
}

@MainActor
func mountMentionHost<V: View>(_ host: UIHostingController<V>) async throws -> UIWindow {
  try await mountNativeHost(host) { window in
    guard let input = mentionInputs(in: host.view).first else { return false }
    return input.window === window
  }
}

@MainActor
func mountFocusedComposer<V: View>(
  _ host: UIHostingController<V>
) async throws -> (UIWindow, ComposerTextView) {
  let window = try await mountMentionHost(host)
  do {
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    return (window, input)
  } catch {
    unmount(window)
    throw error
  }
}
