import ChatDomain
import Textual
import UIKit

/// Extend the rendered text's native edit menu through its public responder chain.
final class MessageSelectionCell: UICollectionViewCell {
  private var prefetchedContent: UIView?
  private var recycleContent: ((UIView) -> Void)?
  var representedRowID: String?
  var message: ChatMessage?
  var quote: ((ChatFeedbackSelection) -> Void)?
  var fork: ((ChatFeedbackSelection) -> Void)?

  isolated deinit {
    prefetchedContent?.removeFromSuperview()
  }

  override func prepareForReuse() {
    super.prepareForReuse()
    releaseContent()
    representedRowID = nil
    message = nil
    quote = nil
    fork = nil
  }

  func setMessageConfiguration(_ configuration: some UIContentConfiguration) {
    releaseContent()
    contentConfiguration = configuration
  }

  func showPrefetchedContent(_ view: UIView, recycle: ((UIView) -> Void)? = nil) {
    releaseContent()
    contentConfiguration = nil
    prefetchedContent = view
    recycleContent = recycle
    attachPrefetchedContent()
  }

  /// Recycles the shown tree before UIKit reuses this cell, for another cell showing its row.
  func releaseContent(ifShowing view: UIView) {
    guard prefetchedContent === view else { return }
    releaseContent()
  }

  private func releaseContent() {
    guard let view = prefetchedContent else { return }
    let recycle = recycleContent
    prefetchedContent = nil
    recycleContent = nil
    view.endEditing(true)
    if let recycle { recycle(view) } else { view.removeFromSuperview() }
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    attachPrefetchedContent()
  }

  private func attachPrefetchedContent() {
    guard window != nil, let view = prefetchedContent, view.superview !== contentView else {
      return
    }
    // Keep the host in its current window until the cell can take it.
    contentView.addSubview(view)
    view.frame = contentView.bounds
    view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    view.isUserInteractionEnabled = true
    view.accessibilityElementsHidden = false
  }

  override func buildMenu(with builder: any UIMenuBuilder) {
    super.buildMenu(with: builder)
    let actions = [quoteAction(), forkAction()].compactMap { $0 }
    guard !actions.isEmpty else { return }
    builder.insertChild(
      UIMenu(options: .displayInline, children: actions), atEndOfMenu: .standardEdit)
  }

  func quoteAction() -> UIAction? {
    selectionAction(title: String(localized: "Quote"), icon: "quote", perform: quote)
  }

  func forkAction() -> UIAction? {
    guard message?.runID != nil else { return nil }
    return selectionAction(title: String(localized: "Fork"), icon: "git-branch", perform: fork)
  }

  private func selectionAction(
    title: String, icon: String, perform: ((ChatFeedbackSelection) -> Void)?
  ) -> UIAction? {
    guard let perform, let (input, selection) = selectedPassage() else { return nil }
    return UIAction(title: title, image: OkouIcon.uiImage(icon)) { [weak self, weak input] _ in
      guard let self, let input, input.window != nil,
        let (currentInput, current) = selectedPassage(), currentInput === input,
        current == selection
      else { return }
      input.selectedTextRange = nil
      input.resignFirstResponder()
      perform(selection)
    }
  }

  private func selectedPassage() -> ((UIView & UITextInput), ChatFeedbackSelection)? {
    guard let message, let input = selectedInput(in: contentView),
      let selected = input.selectedTextRange, !selected.isEmpty,
      let document = input.textRange(from: input.beginningOfDocument, to: input.endOfDocument),
      let (visibleText, range) = Self.resolvedSelection(
        in: input, document: document, selected: selected),
      let selection = ChatFeedbackSelection(
        message: message, range: range, visibleText: visibleText)
    else { return nil }
    return (input, selection)
  }

  private static func resolvedSelection(
    in input: UIView & UITextInput, document: UITextRange, selected: UITextRange
  ) -> (String, NSRange)? {
    let rawRange = NSRange(
      location: input.offset(from: input.beginningOfDocument, to: selected.start),
      length: input.offset(from: selected.start, to: selected.end))
    if let attributed = input.attributedText?(in: document) {
      guard rawRange.location >= 0, rawRange.length > 0,
        NSMaxRange(rawRange) <= attributed.length
      else { return nil }
      let prefix = expandedText(
        from: attributed.attributedSubstring(from: NSRange(location: 0, length: rawRange.location)))
      let passage = expandedText(from: attributed.attributedSubstring(from: rawRange))
      let suffix = expandedText(
        from: attributed.attributedSubstring(
          from: NSRange(
            location: NSMaxRange(rawRange), length: attributed.length - NSMaxRange(rawRange))))
      return (
        prefix + passage + suffix,
        NSRange(location: prefix.utf16.count, length: passage.utf16.count)
      )
    }
    guard let visibleText = input.text(in: document) else { return nil }
    return (visibleText, rawRange)
  }

  /// Expand Textual attachment placeholders (`U+FFFC`) to their plain-text descriptions.
  private static func expandedText(from attributedText: NSAttributedString) -> String {
    guard attributedText.length > 0 else { return "" }
    let key = NSAttributedString.Key(AttributeScopes.TextualAttributes.AttachmentAttribute.name)
    let string = attributedText.string as NSString
    var result = ""
    attributedText.enumerateAttribute(
      key, in: NSRange(location: 0, length: attributedText.length)
    ) { value, range, _ in
      let segment = string.substring(with: range)
      if let attachment = value as? AnyAttachment {
        result += segment.replacingOccurrences(of: "\u{FFFC}", with: attachment.description)
      } else {
        result += segment
      }
    }
    return result
  }

  private func selectedInput(in view: UIView) -> (UIView & UITextInput)? {
    if view.isFirstResponder, let input = view as? (UIView & UITextInput) { return input }
    for child in view.subviews {
      if let input = selectedInput(in: child) { return input }
    }
    return nil
  }
}
