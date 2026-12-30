import ChatData
import ChatDomain

/// What the draft makes and the one template it follows.
extension ComposerDraftStore {
  var submissionDocument: ChatDraftDocument? {
    signals.snapshot.creation.attaching(to: value.draftUserMessage?.trimmingWhitespace())
  }

  /// A template belongs to its task, so switching tasks lets it go.
  func choose(_ mode: ChatCreationOptions.Mode?) {
    var creation = signals.snapshot.creation
    guard mode != creation.mode else { return }
    creation.choose(mode)
    if document.templates.isEmpty {
      setCreation(creation)
    } else {
      setTemplate(nil, creation: creation)
    }
  }

  func choose(
    _ template: ChatTemplate, format: ChatTemplate.Format? = nil, themeID: String? = nil
  ) {
    guard let part = template.reference(format: format, themeID: themeID) else { return }
    var creation = signals.snapshot.creation
    creation.choose(template.mode)
    guard document.templates != [part] || creation != signals.snapshot.creation else { return }
    setTemplate(part, creation: creation)
  }

  /// In a new chat the task stays and offers its templates again. A conversation has no such
  /// place, so there the task leaves with its template.
  func removeTemplate(keepingTask: Bool) {
    var creation = signals.snapshot.creation
    if !keepingTask { creation.choose(nil) }
    setTemplate(nil, creation: creation)
  }
}
