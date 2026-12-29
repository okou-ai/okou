import CoreText
import UIKit

final class ComposerInputContainer: UIView {
  let textView = ComposerTextView()
  let followupHint = ComposerFollowupHint()
  private let expansionButton = UIButton(type: .custom)
  var expandsOnTap: Bool {
    get { !expansionButton.isHidden }
    set { expansionButton.isHidden = !newValue }
  }

  init() {
    super.init(frame: .zero)
    addSubview(textView)
    // A sibling control owns the compact activation tap so UITextView cannot
    // subsequently replace the end selection with the original tap position.
    expansionButton.isHidden = true
    expansionButton.isAccessibilityElement = false
    expansionButton.accessibilityIdentifier = "expand-message-input"
    expansionButton.addAction(
      UIAction { [weak self] _ in self?.expand() }, for: .touchUpInside)
    addSubview(expansionButton)
    followupHint.isHidden = true
    followupHint.useButton.addAction(
      UIAction { [weak self] _ in _ = self?.textView.acceptFollowup() }, for: .touchUpInside)
    addSubview(followupHint)
    textView.followupHint = followupHint
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override func layoutSubviews() {
    super.layoutSubviews()
    textView.frame = bounds
    expansionButton.frame = bounds
    // The editor has no text inset, so the hint starts where the accepted text will.
    followupHint.frame = CGRect(origin: .zero, size: followupHint.sizeThatFits(bounds.size))
  }

  private func expand() {
    guard expandsOnTap, textView.isCurrent(), textView.isEditable,
      textView.becomeFirstResponder()
    else { return }
    expandsOnTap = false
    textView.setFocused(true)
    textView.selectedRange = NSRange(location: textView.textStorage.length, length: 0)
    textView.scrollRangeToVisible(textView.selectedRange)
  }
}

/// The compact hint is a placeholder. Only the expanded editor offers a "Use" button.
final class ComposerFollowupHint: UIView {
  let useButton = UIButton(type: .custom)
  private var preview = ""
  private let firstLine = UILabel()
  private let lastLine = UILabel()
  private let useLabel = UILabel()
  private let useFill = UIView()
  private let usePressed = UIView()

  init() {
    super.init(frame: .zero)
    for line in [firstLine, lastLine] {
      line.textColor = UIColor(OkouColor.placeholder)
      line.lineBreakMode = .byTruncatingTail
      line.isAccessibilityElement = false
      addSubview(line)
    }
    useLabel.text = String(localized: "Use")
    useLabel.textColor = UIColor(OkouColor.foreground)
    useLabel.textAlignment = .center
    useFill.isUserInteractionEnabled = false
    useFill.layer.cornerRadius = OkouRadius.small
    useFill.layer.cornerCurve = .continuous
    useFill.layer.borderWidth = OkouSpace.hairline
    // The chip colours (`OkouChip`); pressed lays `state-pressed` over the fill.
    useFill.backgroundColor = UIColor(OkouColor.gray50)
    usePressed.backgroundColor = UIColor(OkouColor.statePressed)
    usePressed.layer.cornerRadius = OkouRadius.small
    usePressed.layer.cornerCurve = .continuous
    usePressed.isHidden = true
    useFill.addSubview(usePressed)
    useFill.addSubview(useLabel)
    useButton.addSubview(useFill)
    useButton.enableOkouPointerInteraction()
    useButton.configurationUpdateHandler = { [weak usePressed] button in
      usePressed?.isHidden = !button.isHighlighted
    }
    useButton.accessibilityLabel = String(localized: "Use this suggestion")
    useButton.accessibilityIdentifier = "accept-followup"
    addSubview(useButton)
    refreshAppearance()
    registerForTraitChanges([
      UITraitPreferredContentSizeCategory.self, UITraitUserInterfaceStyle.self
    ]) { (view: ComposerFollowupHint, _: UITraitCollection) in
      view.refreshAppearance()
    }
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  func configure(_ followup: String?, expanded: Bool) {
    let text = (followup ?? "").split(whereSeparator: { $0.isNewline }).joined(separator: " ")
      .trimmingCharacters(in: .whitespaces)
    useButton.accessibilityValue = followup
    let hidden = !expanded
    guard preview != text || useButton.isHidden != hidden else { return }
    preview = text
    useButton.isHidden = hidden
    setNeedsLayout()
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { refreshAppearance() }
  }

  // Let the compact activation control or the expanded text view handle taps on the text.
  override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
    !useButton.isHidden && useButton.frame.contains(point)
  }

  override func sizeThatFits(_ size: CGSize) -> CGSize {
    let line = ceil(lastLine.font.lineHeight)
    // Keep an inline target below the first line, even when only one line is needed.
    let height = useButton.isHidden ? line : line + max(line, OkouControl.inlineActionHeight)
    return CGSize(width: size.width, height: height)
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    let line = ceil(lastLine.font.lineHeight)
    guard !useButton.isHidden else {
      firstLine.isHidden = true
      lastLine.text = preview
      lastLine.frame = bounds
      return
    }

    let label = useLabel.intrinsicContentSize
    let chipWidth = min(bounds.width, ceil(label.width) + OkouSpace.sm * 2)
    let targetWidth = min(bounds.width, max(chipWidth, OkouControl.minimumTarget))
    let available = max(0, bounds.width - targetWidth - OkouSpace.sm)
    let (first, last) = splitPreview(lastWidth: available)
    firstLine.isHidden = first.isEmpty
    firstLine.text = first
    firstLine.frame = CGRect(x: 0, y: 0, width: bounds.width, height: line)
    lastLine.text = last
    let y = first.isEmpty ? 0 : line
    let width = max(0, min(available, ceil(lastLine.intrinsicContentSize.width)))
    lastLine.frame = CGRect(x: 0, y: y, width: width, height: line)

    // Grow the hit area downwards. A centred target would also accept taps on the row above.
    useButton.frame = CGRect(
      x: min(width + OkouSpace.sm, bounds.width - targetWidth), y: y,
      width: targetWidth, height: max(line, OkouControl.inlineActionHeight))
    let chipHeight = min(line, ceil(label.height) + OkouSpace.six)
    useFill.frame = CGRect(
      x: (targetWidth - chipWidth) / 2, y: (line - chipHeight) / 2,
      width: chipWidth, height: chipHeight)
    usePressed.frame = useFill.bounds
    useLabel.frame = useFill.bounds
  }

  /// Only the last visible line shares its width with Use. If the text fits by itself but
  /// not beside the button, break earlier so a word travels with the button.
  private func splitPreview(lastWidth: CGFloat) -> (String, String) {
    guard !preview.isEmpty, lastWidth > 0 else { return ("", preview) }
    let text = NSAttributedString(string: preview, attributes: [.font: lastLine.font as UIFont])
    let typesetter = CTTypesetterCreateWithAttributedString(text as CFAttributedString)
    let narrow = CTTypesetterSuggestLineBreak(typesetter, 0, Double(lastWidth))
    guard narrow < text.length else { return ("", preview) }
    let full = CTTypesetterSuggestLineBreak(typesetter, 0, Double(bounds.width))
    let source = preview as NSString
    let split = full < text.length ? full : narrow
    return (
      source.substring(to: split).trimmingCharacters(in: .whitespaces),
      source.substring(from: split).trimmingCharacters(in: .whitespaces)
    )
  }

  private func refreshAppearance() {
    firstLine.font = ComposerAttributedDocument.scaledFont(for: traitCollection)
    lastLine.font = firstLine.font
    let metrics = UIFontMetrics(forTextStyle: .footnote)
    let useFont = OkouTypography.font(ofSize: 13, weight: .medium)
    useLabel.font = metrics.scaledFont(for: useFont, compatibleWith: traitCollection)
    let border = UIColor(OkouColor.gray400).resolvedColor(with: traitCollection)
    useFill.layer.borderColor = border.cgColor
    setNeedsLayout()
  }
}
