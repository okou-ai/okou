import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import CoreFoundation
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

/// Only the HTTP provider is synthetic. Navigation decoding, workspace scoping,
/// draft persistence, native editors and command delivery use production code.
final class MentionNavigationFixture: Sendable {
  let http: ChatHTTPFixture
  let paths: MentionRequestLog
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

  init(workflows: (@Sendable (URLRequest) async throws -> ChatHTTPResponse)? = nil) {
    let paths = MentionRequestLog()
    self.paths = paths
    http = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      let path = request.url!.path
      paths.value.withLock { $0.append(path) }
      switch path {
      case "/api/workflows/for-composer":
        guard request.url?.query == nil else { throw URLError(.unsupportedURL) }
        guard let workflows else { throw URLError(.unsupportedURL) }
        return try await workflows(request)
      case "/api/workflows/recent":
        return ChatHTTPResponse(body: #"{"workflowIds":null}"#)
      case "/api/feature-switches/enabled":
        return ChatHTTPResponse(body: "{\"enabled\":[]}")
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
        return ChatHTTPResponse(
          body: try JSONSerialization.string(withJSONObject: [
            "chatThreads": threads, "latestEventId": NSNull(), "latestSeqId": 0
          ]))
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"threads\":{},\"unreadAt\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
  }

  private static func row(
    id: String, title: String, day: Int, archived: Bool = false,
    hidden: Bool = false, pinOrder: String? = nil
  ) -> [String: Any] {
    let date = String(format: "2026-10-%02dT10:00:00Z", day)
    return [
      "id": id, "title": title, "createdAt": date, "updatedAt": date,
      "sortAt": date,
      "archived": archived, "hidden": hidden, "pinnedAt": pinOrder == nil ? NSNull() : date as Any,
      "pinOrder": pinOrder as Any? ?? NSNull()
    ]
  }

  @MainActor func workspace() async throws -> WorkspaceStore {
    let store = WorkspaceStore(client: http.client, webURL: http.baseURL)
    await store.prepareWorkspaceComposer()
    await store.list.refresh()
    XCTAssertNil(store.list.error)
    return store
  }
}

final class MentionRequestLog: Sendable { let value = Mutex<[String]>([]) }

@MainActor
extension WorkspaceStore {
  var mentionTestSource: ComposerMentionSource {
    ComposerMentionSource(threads: list.threads)
  }
}

struct MentionComposerHarness: View {
  let workspace: WorkspaceStore?
  let state: ComposerDraftStore
  let conversation: ConversationStore?
  let source: ComposerMentionSource?

  init(workspace: WorkspaceStore, source: ComposerMentionSource? = nil) {
    self.workspace = workspace
    state = workspace.newComposer
    conversation = nil
    self.source = source
  }
  init(conversation: ConversationStore, source: ComposerMentionSource) {
    workspace = nil
    self.conversation = conversation
    state = conversation.composer
    self.source = source
  }
  init(state: ComposerDraftStore, source: ComposerMentionSource? = nil) {
    workspace = nil
    conversation = nil
    self.state = state
    self.source = source
  }

  var body: some View {
    VStack(alignment: .leading) {
      Text("Okou").font(.title2.weight(.semibold)).padding()
      Spacer(minLength: 0)
    }
    .safeAreaBar(edge: .bottom, spacing: 0) {
      let composer = workspace?.newComposer ?? state
      // Production provides the session Store at the workspace root.
      StoreProvider(composer.store) {
        ChatComposerView(
          isBusy: false, showsProgress: false, canStop: false, needsUpgrade: false, error: nil,
          attachmentURL: URL(string: "https://example.invalid")!,
          draftState: composer,
          submit: {
            if let workspace { await workspace.sendNewChat() } else { await conversation?.send() }
          }, refresh: nil, mentionSource: source ?? workspace?.mentionTestSource
        )
        .transaction {
          $0.animation = nil
          $0.disablesAnimations = true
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
  let editor = input.mentionEditor
  let table = mentionTable(in: host)
  let rows = table.map { table in
    (0..<table.numberOfSections).map { table.numberOfRows(inSection: $0) }
  }
  return mentionInputStatus(input) + "; "
    + "editable=\(input.isEditable); structured=\(input.usesStructuredDocument); "
    + "applyingDocument=\(input.isApplyingDocument); "
    + "hosted=\(mentionInputs(in: host).contains { $0 === input }); "
    + "caret=\(input.selectedRange); "
    + "query=\(String(reflecting: editor?.mentionQuery)); "
    + "source=\(input.mentionSource != nil); "
    + "sourceThreads=\(String(describing: input.mentionSource?.threads.count)); "
    + "candidates=\(String(describing: editor?.mentionSuggestions.map(\.referenceID))); "
    + "selected=\(String(describing: editor?.selectedMentionIndex)); "
    + "commands=\(String(describing: input.keyCommands?.map { "\(String(reflecting: $0.input))/\($0.modifierFlags.rawValue)" })); "
    + "table=\(table != nil); tableAttached=\(table?.window != nil); "
    + "tableInHostWindow=\(host.window != nil && table?.window === host.window); "
    + "tableHidden=\(String(describing: table?.isHidden)); "
    + "tableBounds=\(String(describing: table?.bounds)); "
    + "tableContentSize=\(String(describing: table?.contentSize)); "
    + "rows=\(String(describing: rows)); "
    + "visible=\(String(describing: table?.visibleCells.map(\.accessibilityLabel)))"
}

@MainActor
func mentionTable(in view: UIView) -> UITableView? {
  if let table = view as? UITableView, table.accessibilityIdentifier == "mention-suggestions" {
    return table
  }
  return view.subviews.lazy.compactMap { mentionTable(in: $0) }.first
}

@MainActor
func waitForVisibleMentionCandidate(
  _ input: ComposerTextView, in host: UIView, file: StaticString = #filePath, line: UInt = #line
) async throws {
  let timeout = Duration.seconds(3)
  let timing = MentionCandidateTiming(budget: timeout)
  // Observe main run-loop turns independently of XCTest's predicate evaluations.
  let observer = CFRunLoopObserverCreateWithHandler(
    kCFAllocatorDefault, CFRunLoopActivity.beforeSources.rawValue, true, 0
  ) { _, _ in
    MainActor.assumeIsolated { timing.observeRunLoopTurn() }
  }
  CFRunLoopAddObserver(CFRunLoopGetMain(), observer, .commonModes)
  defer { CFRunLoopObserverInvalidate(observer) }

  try await eventually(
    timeout: timeout, file: file, line: line,
    message: "Mention candidate readiness. " + timing.summary + " After wait. "
      + mentionState(input, in: host)
  ) {
    let table = mentionTable(in: host)
    let hasVisibleRow = table?.visibleCells.first != nil
    timing.observePredicate(input, host: host, table: table, hasVisibleRow: hasVisibleRow)
    return hasVisibleRow
  }
}

@MainActor
private final class MentionCandidateTiming {
  private let start = ContinuousClock.now
  private let budget: Duration
  private var firstQuery: Duration?
  private var firstTable: Duration?
  private var firstAttachedTable: Duration?
  private var firstVisibleRow: Duration?
  private var pollCount = 0
  private var lastPoll: Duration?
  private var lastPollWithinBudget: Poll?
  private var lastMainTurnWithinBudget: Duration?
  private var firstMainTurnAfterBudget: Duration?

  init(budget: Duration) { self.budget = budget }

  func observePredicate(
    _ input: ComposerTextView, host: UIView, table: UITableView?, hasVisibleRow: Bool
  ) {
    let elapsed = start.duration(to: .now)
    let query = input.mentionEditor?.mentionQuery
    let tableAttached = table?.window != nil
    if firstQuery == nil, query != nil { firstQuery = elapsed }
    if firstTable == nil, table != nil { firstTable = elapsed }
    if firstAttachedTable == nil, tableAttached { firstAttachedTable = elapsed }
    if firstVisibleRow == nil, hasVisibleRow { firstVisibleRow = elapsed }
    pollCount += 1
    lastPoll = elapsed
    if elapsed <= budget {
      let window = host.window
      lastPollWithinBudget = Poll(
        elapsed: elapsed, query: query, tableAttached: tableAttached, hasVisibleRow: hasVisibleRow,
        inputInHostWindow: window != nil && input.window === window,
        inputFocused: input.isFirstResponder, hostKeyWindow: window?.isKeyWindow)
    }
  }

  func observeRunLoopTurn() {
    let elapsed = start.duration(to: .now)
    if elapsed <= budget {
      lastMainTurnWithinBudget = elapsed
    } else if firstMainTurnAfterBudget == nil {
      firstMainTurnAfterBudget = elapsed
    }
  }

  var summary: String {
    "budget=\(budget), elapsed=\(start.duration(to: .now)), polls=\(pollCount), "
      + "firstQuery=\(String(describing: firstQuery)), firstTable=\(String(describing: firstTable)), "
      + "firstAttachedTable=\(String(describing: firstAttachedTable)), "
      + "firstVisibleRow=\(String(describing: firstVisibleRow)), "
      + "lastPoll=\(String(describing: lastPoll)), "
      + "lastPollWithinBudget=[\(lastPollWithinBudget?.summary ?? "none")], "
      + "lastMainTurnWithinBudget=\(String(describing: lastMainTurnWithinBudget)), "
      + "firstMainTurnAfterBudget=\(String(describing: firstMainTurnAfterBudget))."
  }

  private struct Poll {
    let elapsed: Duration
    let query: String?
    let tableAttached: Bool
    let hasVisibleRow: Bool
    let inputInHostWindow: Bool
    let inputFocused: Bool
    let hostKeyWindow: Bool?

    var summary: String {
      "elapsed=\(elapsed), query=\(String(reflecting: query)), tableAttached=\(tableAttached), "
        + "visibleRow=\(hasVisibleRow), inputInHostWindow=\(inputInHostWindow), "
        + "inputFocused=\(inputFocused), hostKeyWindow=\(String(describing: hostKeyWindow))"
    }
  }
}

@MainActor
func mountMentionHost<V: View>(_ host: UIHostingController<V>) async throws -> UIWindow {
  try await mountNativeHost(host) { window in
    guard let input = mentionInputs(in: host.view).first else { return false }
    return input.window === window
  }
}
