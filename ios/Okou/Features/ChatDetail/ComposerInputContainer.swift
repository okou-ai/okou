import UIKit

final class ComposerInputContainer: UIView {
  let textView = ComposerTextView()
  /// Sits above the compact activation control, so a tap on the suggestion accepts it
  /// instead of only opening the editor.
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
    followupHint.addAction(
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

/// A recommended follow-up in the empty editor: the suggestion in placeholder grey, then
/// a small "Use" label on its last line. The suggestion and the label are one button, so
/// tapping either inserts the suggestion as editable text, as Space and Tab do. The blank
/// editor beyond it still only focuses, and typing ignores the suggestion.
final class ComposerFollowupHint: UIButton {
  private let suggestion = UILabel()
  private let useLabel = UILabel()
  private let useFill = UIView()
  private let usePressed = UIView()

  init() {
    super.init(frame: .zero)
    suggestion.textColor = UIColor(OkouColor.placeholder)
    suggestion.lineBreakMode = .byTruncatingTail
    useLabel.text = String(localized: "Use")
    useLabel.textColor = UIColor(OkouColor.foreground)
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
    for view in [suggestion, useFill, useLabel] {
      view.isUserInteractionEnabled = false
      addSubview(view)
    }
    isAccessibilityElement = true
    accessibilityTraits = .button
    accessibilityLabel = String(localized: "Use this suggestion")
    accessibilityIdentifier = "accept-followup"
    refreshAppearance()
    registerForTraitChanges([
      UITraitPreferredContentSizeCategory.self, UITraitUserInterfaceStyle.self
    ]) { (view: ComposerFollowupHint, _: UITraitCollection) in
      view.refreshAppearance()
    }
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override var isHighlighted: Bool {
    didSet { usePressed.isHidden = !isHighlighted }
  }

  func configure(_ followup: String?, lineLimit: Int) {
    if suggestion.text != followup || suggestion.numberOfLines != lineLimit {
      suggestion.text = followup
      suggestion.numberOfLines = lineLimit
      setNeedsLayout()
    }
    accessibilityValue = followup
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { refreshAppearance() }
  }

  /// A one-line hint is shorter than the minimum target, so its touch area grows vertically
  /// only. It stays as wide as the suggestion: the editor beside it still focuses for typing.
  override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
    let slack = max(0, (OkouControl.minimumTarget - bounds.height) / 2)
    return bounds.insetBy(dx: 0, dy: -slack).contains(point)
  }

  override func sizeThatFits(_ size: CGSize) -> CGSize { layout(width: size.width).size }

  override func layoutSubviews() {
    super.layoutSubviews()
    let frames = layout(width: bounds.width)
    suggestion.frame = frames.suggestion
    useFill.frame = frames.use
    usePressed.frame = useFill.bounds
    useLabel.frame = frames.useLabel
  }

  private struct Layout {
    let size: CGSize
    let suggestion: CGRect
    let use: CGRect
    let useLabel: CGRect
  }

  private func layout(width: CGFloat) -> Layout {
    let unbounded = CGSize(width: CGFloat.greatestFiniteMagnitude, height: .greatestFiniteMagnitude)
    let fittedLabel = useLabel.sizeThatFits(unbounded)
    let label = CGSize(width: ceil(fittedLabel.width), height: ceil(fittedLabel.height))
    let line = suggestion.font.lineHeight
    // Never taller than a text line: the editor's scroll view clips anything above it.
    let useHeight = min(label.height + OkouSpace.six, floor(line))
    let useWidth = label.width + OkouSpace.sm * 2
    let available = max(0, width - OkouSpace.sm - useWidth)
    let fitted = suggestion.sizeThatFits(CGSize(width: available, height: unbounded.height))
    let textWidth = min(ceil(fitted.width), available)
    let text = CGRect(x: 0, y: 0, width: textWidth, height: ceil(fitted.height))
    // Centred on the suggestion's last line, wherever the text wraps or truncates.
    let useY = (text.maxY - line / 2 - useHeight / 2).rounded()
    let use = CGRect(x: text.maxX + OkouSpace.sm, y: useY, width: useWidth, height: useHeight)
    let labelOrigin = CGPoint(x: use.minX + OkouSpace.sm, y: use.midY - label.height / 2)
    return Layout(
      size: CGSize(width: use.maxX, height: text.height), suggestion: text, use: use,
      useLabel: CGRect(origin: labelOrigin, size: label))
  }

  private func refreshAppearance() {
    suggestion.font = ComposerAttributedDocument.scaledFont(for: traitCollection)
    let metrics = UIFontMetrics(forTextStyle: .footnote)
    let useFont = OkouTypography.font(ofSize: 13, weight: .medium)
    useLabel.font = metrics.scaledFont(for: useFont, compatibleWith: traitCollection)
    let border = UIColor(OkouColor.gray400).resolvedColor(with: traitCollection)
    useFill.layer.borderColor = border.cgColor
    setNeedsLayout()
  }
}
