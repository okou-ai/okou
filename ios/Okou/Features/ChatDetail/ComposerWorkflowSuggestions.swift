import CCState
import ChatData
import Observation
import UIKit

/// One native slash interaction; all offsets are UITextView UTF-16 offsets.
@MainActor @Observable
final class ComposerWorkflowSuggestions {
  private(set) var query: String?
  private var keyboardSelection: Int?
  private(set) var projectID: String?

  // A shared name needs an explicit tap or arrow selection, even for an exact match.
  func selection(in values: [ComposerSlashCandidate]) -> Int {
    if let keyboardSelection { return keyboardSelection }
    guard let query, !query.isEmpty, let first = values.first else { return -1 }
    if values.dropFirst().first?.name.lowercased() == first.name.lowercased() { return -1 }
    return 0
  }

  var selectedIndex: Int { selection(in: matches) }
  @ObservationIgnored let resources: ComposerWorkflowResources
  private var source: ComposerWorkflowSource?
  @ObservationIgnored private weak var view: ComposerTextView?
  @ObservationIgnored private var range: NSRange?
  @ObservationIgnored private var dismissed: String?
  @ObservationIgnored private weak var rowsOwner: AnyObject?
  private var displayedResult: ComposerWorkflowResources.Matches?
  @ObservationIgnored private var isCurrent: @MainActor () -> Bool = { false }
  @ObservationIgnored private var focusRequested: @MainActor () -> Void = {}

  init(graph: CCState.Store) {
    resources = ComposerWorkflowResources(graph: graph)
  }

  var matches: [ComposerSlashCandidate] {
    guard query != nil, source?.isClosed == false, isCurrent(),
      let result = displayedResult, resources.owns(result)
    else { return [] }
    return result.values
  }

  func configure(source: ComposerWorkflowSource?, projectID: String?) {
    guard self.source !== source || self.projectID != projectID else { return }
    let activeView = view
    dismiss()
    self.source = source
    self.projectID = projectID
    dismissed = nil
    activeView?.updateWorkflows(false)
  }

  func update(
    in view: ComposerTextView, textChanged: Bool = false,
    isCurrent: @escaping @MainActor () -> Bool,
    focusRequested: @escaping @MainActor () -> Void
  ) {
    guard isCurrent() else { return }
    if textChanged { dismissed = nil }
    guard source?.isClosed == false, view.isFirstResponder, view.isEditable,
      view.markedTextRange == nil, !view.isSettlingComposition,
      let range = ComposerWorkflowSearch.activeRange(
        in: view.text ?? "", selection: view.selectedRange)
    else {
      if self.view === view { clear() }
      return
    }
    let query = (view.text as NSString).substring(
      with: NSRange(location: range.location + 1, length: range.length - 1))
    let key = "\(ObjectIdentifier(view))-\(range.location)-\(range.length)-\(query)"
    guard key != dismissed else { return }
    let opening = self.query == nil
    if self.query != query || self.view !== view || self.range != range {
      keyboardSelection = nil
      resources.update(query: query)
    }
    self.view = view
    self.range = range
    self.isCurrent = isCurrent
    self.focusRequested = focusRequested
    self.query = query
    if opening { reload() }
  }

  func reload() {
    guard query != nil, let source, !source.isClosed else { return }
    keyboardSelection = nil
    resources.reload(source: source, projectID: projectID)
  }

  /// Keyboard activation reads the same native table snapshot that a tap can activate.
  /// Request phases remain in the graph; this bridge neither observes nor copies them.
  func registerRows(
    _ owner: AnyObject, result: ComposerWorkflowResources.Matches
  ) {
    rowsOwner = owner
    displayedResult = result
  }

  func unregisterRows(_ owner: AnyObject) {
    guard rowsOwner === owner else { return }
    rowsOwner = nil
    displayedResult = nil
  }

  func dismiss() {
    if let view, let range, let query {
      dismissed = "\(ObjectIdentifier(view))-\(range.location)-\(range.length)-\(query)"
    }
    clear()
  }

  func unregister(_ view: ComposerTextView) {
    if self.view === view { clear() }
  }

  private func clear() {
    resources.dismiss()
    rowsOwner = nil
    displayedResult = nil
    view = nil
    range = nil
    query = nil
    keyboardSelection = nil
  }

  @discardableResult func handleKey(_ key: String, in view: ComposerTextView) -> Bool {
    guard self.view === view, isCurrent(), view.markedTextRange == nil,
      !view.isSettlingComposition, query != nil
    else { return false }
    if key == UIKeyCommand.inputEscape {
      dismiss()
      return true
    }
    let values = matches
    guard !values.isEmpty else { return false }
    switch key {
    case UIKeyCommand.inputDownArrow: keyboardSelection = (selectedIndex + 1) % values.count
    case UIKeyCommand.inputUpArrow:
      keyboardSelection = selectedIndex <= 0 ? values.count - 1 : selectedIndex - 1
    case "\r", "\t":
      guard values.indices.contains(selectedIndex) else { return false }
      insert(values[selectedIndex])
    default: return false
    }
    return true
  }

  func insert(_ candidate: ComposerSlashCandidate) {
    guard let view, isCurrent(), source?.isClosed == false, view.isEditable, view.isFirstResponder,
      view.markedTextRange == nil, !view.isSettlingComposition, let range,
      view.mentionSource?.skillProjectID == projectID,
      ComposerWorkflowSearch.activeRange(in: view.text ?? "", selection: view.selectedRange)
        == range,
      matches.contains(candidate)
    else { return }
    if let part = candidate.reference {
      view.insertReference(part, replacing: range)
    } else {
      guard let start = view.position(from: view.beginningOfDocument, offset: range.location),
        let end = view.position(from: start, offset: range.length),
        let replacement = view.textRange(from: start, to: end)
      else { return }
      let after = (view.text as NSString).substring(from: NSMaxRange(range))
      let token = "/" + candidate.name + (after.hasPrefix(" ") ? "" : " ")
      view.replace(replacement, withText: token)
      view.selectedRange = NSRange(location: range.location + token.utf16.count, length: 0)
      view.delegate?.textViewDidChange?(view)
    }
    dismiss()
    focusRequested()
    view.scrollRangeToVisible(view.selectedRange)
  }
}
