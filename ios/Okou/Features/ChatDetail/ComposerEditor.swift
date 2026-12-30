import CCState
import ChatData
import ChatDomain
import Observation
import UIKit

/// Commands use mounted native editors; UIKit owns selection, undo and marked text.
@MainActor @Observable
final class ComposerEditor {
  struct VoiceInsertion {
    weak var view: ComposerTextView?
    let document: ChatDraftDocument
    let text: String
    let range: NSRange
    let context: VoiceEditorContext
  }

  func voiceInsertion() -> VoiceInsertion? {
    let current = mounted
    guard
      let view =
        (current.first { $0.view?.isFirstResponder == true }
        ?? current.last(where: \.canAppend))?.view,
      view.markedTextRange == nil, !view.isSettlingComposition
    else { return nil }
    let text = view.text ?? ""
    let value = text as NSString
    let range =
      view.isFirstResponder ? view.selectedRange : NSRange(location: value.length, length: 0)
    guard range.location <= value.length, NSMaxRange(range) <= value.length else { return nil }
    return VoiceInsertion(
      view: view, document: view.composerDocument, text: text, range: range,
      context: VoiceEditorContext(
        before: value.substring(to: range.location), selected: value.substring(with: range),
        after: value.substring(from: NSMaxRange(range))))
  }

  func insertVoiceText(_ text: String, at target: VoiceInsertion) -> Bool {
    guard let view = voiceInputView(for: target), let input = inputs[ObjectIdentifier(view)]
    else { return false }
    view.replaceCharacters(
      in: target.range,
      with: NSAttributedString(string: text, attributes: view.composerTextAttributes),
      selection: NSRange(location: target.range.location + text.utf16.count, length: 0))
    view.undoManager?.setActionName("Voice input")
    view.setFocused(true)
    input.focusRequested()
    view.scrollRangeToVisible(view.selectedRange)
    return true
  }

  private func voiceInputView(for target: VoiceInsertion) -> ComposerTextView? {
    guard let view = target.view, let input = inputs[ObjectIdentifier(view)],
      input.isCurrent(), view.window != nil, view.isEditable,
      view.markedTextRange == nil, !view.isSettlingComposition,
      view.text == target.text, view.composerDocument.inlineParts == target.document.inlineParts
    else { return nil }
    return view
  }

  /// A new template redraws the text under it. Text still being composed is accepted first, or
  /// the editor would write back the draft it had before the template.
  func commitComposition() {
    for view in mounted.compactMap(\.view) where view.markedTextRange != nil { view.unmarkText() }
  }

  let workflows: ComposerWorkflowSuggestions

  /// The slash suggestions keep their candidate request in the composer's Store.
  init(graph: CCState.Store) {
    workflows = ComposerWorkflowSuggestions(graph: graph)
  }
  struct Input {
    weak var view: ComposerTextView?
    let blockID: UUID?
    let order: Int
    let canAppend: Bool
    let isCurrent: @MainActor () -> Bool
    let searchableRanges: @MainActor () -> [NSRange]?
    let focusRequested: @MainActor () -> Void
  }
  @ObservationIgnored private var inputs: [ObjectIdentifier: Input] = [:]
  private(set) var mentionQuery: String?

  // Only the implicit choice follows the ranking when more results arrive.
  private enum MentionSelection {
    case first
    case item(String)
    case none
  }
  private var mentionSelection: MentionSelection = .none
  @ObservationIgnored private weak var mentionView: ComposerTextView?
  @ObservationIgnored private var mentionRange: NSRange?
  @ObservationIgnored private var dismissedMention: String?

  // Chats are available synchronously, even before UIKit lays out the keyboard.
  // Once the table is mounted, use exactly its rows, including computer matches.
  @ObservationIgnored private weak var rowsOwner: AnyObject?
  private var displayedMentions: [ComposerMentionSuggestion]?

  var mentionSuggestions: [ComposerMentionSuggestion] {
    guard let mentionQuery else { return [] }
    return displayedMentions ?? mentionView?.mentionSource?.suggestions(for: mentionQuery) ?? []
  }

  func selectedMentionIndex(in suggestions: [ComposerMentionSuggestion]) -> Int {
    switch mentionSelection {
    case .first: suggestions.isEmpty ? -1 : 0
    case .item(let id): suggestions.firstIndex { $0.id == id } ?? -1
    case .none: -1
    }
  }

  var selectedMentionIndex: Int { selectedMentionIndex(in: mentionSuggestions) }

  func registerMentions(
    _ owner: AnyObject, query: String, suggestions: [ComposerMentionSuggestion]
  ) {
    guard query == mentionQuery else { return }
    rowsOwner = owner
    guard suggestions != displayedMentions else { return }
    displayedMentions = suggestions
    if case .item = mentionSelection, selectedMentionIndex(in: suggestions) < 0 {
      mentionSelection = .none
    }
  }

  func unregisterMentions(_ owner: AnyObject) {
    guard rowsOwner === owner else { return }
    rowsOwner = nil
    displayedMentions = nil
    if case .item = mentionSelection { mentionSelection = .none }
  }

  func updateMention(in view: ComposerTextView, textChanged: Bool = false) {
    guard inputs[ObjectIdentifier(view)]?.isCurrent() == true else { return }
    if textChanged { dismissedMention = nil }
    guard view.isFirstResponder, view.isEditable, view.markedTextRange == nil,
      view.selectedRange.length == 0, view.usesStructuredDocument,
      let range = Self.activeMention(in: view.text ?? "", caret: view.selectedRange.location)
    else {
      if mentionView === view { clearMention() }
      return
    }
    let query = (view.text as NSString).substring(
      with: NSRange(location: range.location + 1, length: range.length - 1))
    let key = "\(ObjectIdentifier(view))-\(range.location)-\(range.length)-\(query)"
    guard key != dismissedMention else { return }
    if mentionQuery != query || mentionView !== view || mentionRange != range {
      rowsOwner = nil
      displayedMentions = nil
      mentionSelection = query.isEmpty ? .none : .first
    }
    mentionView = view
    mentionRange = range
    mentionQuery = query
  }

  private static func activeMention(in text: String, caret: Int) -> NSRange? {
    let value = text as NSString
    guard caret >= 0, caret <= value.length else { return nil }
    let before = value.substring(to: caret) as NSString
    guard let expression = try? NSRegularExpression(pattern: #"(?:^|\s)@([^\s\uFFFC]*)$"#),
      let match = expression.firstMatch(
        in: before as String, range: NSRange(location: 0, length: before.length)),
      NSMaxRange(match.range) == before.length
    else { return nil }
    let query = match.range(at: 1)
    return NSRange(location: query.location - 1, length: query.length + 1)
  }

  func dismissMentions() {
    if let view = mentionView, let range = mentionRange, let query = mentionQuery {
      dismissedMention = "\(ObjectIdentifier(view))-\(range.location)-\(range.length)-\(query)"
    }
    clearMention()
  }

  private func clearMention() {
    rowsOwner = nil
    displayedMentions = nil
    mentionView = nil
    mentionRange = nil
    mentionQuery = nil
    mentionSelection = .none
  }

  @discardableResult func handleMentionKey(_ key: String, in view: ComposerTextView) -> Bool {
    guard mentionView === view, view.markedTextRange == nil, !view.isSettlingComposition else {
      return false
    }
    if key == UIKeyCommand.inputEscape, mentionQuery != nil {
      dismissMentions()
      return true
    }
    let suggestions = mentionSuggestions
    guard !suggestions.isEmpty else { return false }
    let index = selectedMentionIndex(in: suggestions)
    switch key {
    case UIKeyCommand.inputUpArrow:
      let previous = index <= 0 ? suggestions.count - 1 : index - 1
      mentionSelection = .item(suggestions[previous].id)
    case UIKeyCommand.inputDownArrow:
      mentionSelection = .item(suggestions[(index + 1) % suggestions.count].id)
    case "\r", "\t":
      guard suggestions.indices.contains(index) else { return false }
      insertMention(suggestions[index])
    default: return false
    }
    return true
  }

  func insertMention(_ suggestion: ComposerMentionSuggestion) {
    guard let view = mentionView, let input = inputs[ObjectIdentifier(view)], input.isCurrent(),
      view.isFirstResponder, view.isEditable, view.markedTextRange == nil,
      !view.isSettlingComposition,
      let range = mentionRange,
      Self.activeMention(in: view.text ?? "", caret: view.selectedRange.location) == range,
      mentionSuggestions.contains(suggestion)
    else { return }
    view.insertReference(suggestion.part, replacing: range)
    clearMention()
    input.focusRequested()
    view.scrollRangeToVisible(view.selectedRange)
  }

  private var mounted: [Input] {
    inputs.values.filter {
      $0.isCurrent() && $0.view?.window != nil && $0.view?.isEditable == true
    }.sorted { $0.order < $1.order }
  }

  var view: ComposerTextView? { mounted.last(where: \.canAppend)?.view }

  func register(_ input: Input) {
    guard let view = input.view else { return }
    inputs[ObjectIdentifier(view)] = input
  }

  func unregister(_ view: ComposerTextView) {
    if mentionView === view { clearMention() }
    inputs.removeValue(forKey: ObjectIdentifier(view))
  }

  func dismissKeyboard() {
    dismissMentions()
    workflows.dismiss()
    for input in inputs.values where input.isCurrent() {
      input.view?.setFocused(false)
    }
  }

  func prepareForFeedbackRemoval(_ id: UUID) -> UUID? {
    let input = mounted.first { $0.view?.isFirstResponder == true }
    input?.view?.unmarkText()
    dismissMentions()
    workflows.dismiss()
    // A retained note editor must not undo back into the discarded note.
    if input?.blockID == id { input?.view?.undoManager?.removeAllActions() }
    return input?.blockID
  }

  func selectOrAppendText(_ value: String) {
    let prompt = value.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !prompt.isEmpty else { return }
    mounted.first(where: { $0.view?.isFirstResponder == true })?.view?.unmarkText()
    let current = mounted
    for input in current {
      guard let view = input.view,
        let range = match(prompt, in: view.text ?? "", ranges: input.searchableRanges())
      else { continue }
      guard view.becomeFirstResponder() else { return }
      view.setFocused(true)
      view.selectedRange = range
      input.focusRequested()
      view.scrollRangeToVisible(range)
      return
    }
    guard let target = current.last(where: \.canAppend), let view = target.view,
      view.becomeFirstResponder()
    else { return }
    view.setFocused(true)
    view.unmarkText()
    let text = view.text ?? ""
    view.selectedRange = NSRange(location: (text as NSString).length, length: 0)
    let lastParagraph = text.components(separatedBy: "\n").last ?? ""
    let separator = lastParagraph.trimmingCharacters(in: .whitespaces).isEmpty ? "" : "\n"
    view.insertText(separator + prompt)
    target.focusRequested()
    view.scrollRangeToVisible(view.selectedRange)
  }

  private func match(_ prompt: String, in text: String, ranges: [NSRange]?) -> NSRange? {
    let string = text as NSString
    for range in ranges ?? [NSRange(location: 0, length: string.length)] {
      guard range.location >= 0, range.length >= 0, range.location <= string.length,
        range.length <= string.length - range.location
      else { continue }
      var location = range.location
      // Like ProseMirror, search contiguous text within one paragraph; references
      // and native newlines separate runs rather than creating an artificial match.
      for paragraph in string.substring(with: range).components(separatedBy: "\n") {
        let found = (paragraph as NSString).range(of: prompt, options: .literal)
        if found.location != NSNotFound {
          return NSRange(location: location + found.location, length: found.length)
        }
        location += (paragraph as NSString).length + 1
      }
    }
    return nil
  }
}

extension ComposerTextView {
  func insertReference(_ part: MessageJSON, replacing range: NSRange) {
    let insertion = NSMutableAttributedString(
      attributedString: ComposerAttributedDocument.attributed(
        ChatDraftDocument(parts: [part])))
    let after = (text as NSString).substring(from: NSMaxRange(range))
    if !after.hasPrefix(" ") {
      insertion.append(
        NSAttributedString(string: " ", attributes: ComposerAttributedDocument.textAttributes))
    }
    replaceCharacters(
      in: range, with: insertion, selection: NSRange(location: range.location + 2, length: 0))
  }
}
