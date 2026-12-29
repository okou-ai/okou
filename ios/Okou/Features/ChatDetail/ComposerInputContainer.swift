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
  private let suggestion = UILabel()
  private let useLabel = UILabel()
  private let useFill = UIView()
  private let usePressed = UIView()

  init() {
    super.init(frame: .zero)
    suggestion.textColor = UIColor(OkouColor.placeholder)
    suggestion.lineBreakMode = .byTruncatingTail
    suggestion.isAccessibilityElement = false
    addSubview(suggestion)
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
    useButton.isHidden = !expanded
    let lineLimit = expanded ? 2 : 1
    if suggestion.text != followup || suggestion.numberOfLines != lineLimit {
      suggestion.text = followup
      suggestion.numberOfLines = lineLimit
      setNeedsLayout()
    }
    useButton.accessibilityValue = followup
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window != nil { refreshAppearance() }
  }

  // Let the compact activation control or the expanded text view handle taps on the text.
  override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
    !useButton.isHidden && useButton.frame.contains(point)
  }

  override func sizeThatFits(_ size: CGSize) -> CGSize { layout(width: size.width).size }

  override func layoutSubviews() {
    super.layoutSubviews()
    let frames = layout(width: bounds.width)
    suggestion.frame = frames.suggestion
    guard !useButton.isHidden else { return }
    // Grow the touch target around the chip without extending into the suggestion.
    let dx = min(OkouSpace.sm, max(0, (OkouControl.minimumTarget - frames.use.width) / 2))
    let dy = max(0, (OkouControl.minimumTarget - frames.use.height) / 2)
    useButton.frame = frames.use.insetBy(dx: -dx, dy: -dy)
    useFill.frame = useButton.bounds.insetBy(dx: dx, dy: dy)
    usePressed.frame = useFill.bounds
    useLabel.frame = useFill.bounds
  }

  private struct Layout {
    let size: CGSize
    let suggestion: CGRect
    let use: CGRect
  }

  private func layout(width: CGFloat) -> Layout {
    let unbounded = CGSize(width: CGFloat.greatestFiniteMagnitude, height: .greatestFiniteMagnitude)
    let fittedLabel = useLabel.sizeThatFits(unbounded)
    let label = CGSize(width: ceil(fittedLabel.width), height: ceil(fittedLabel.height))
    let line = suggestion.font.lineHeight
    // Never taller than a text line: the editor's scroll view clips anything above it.
    let useHeight = min(label.height + OkouSpace.six, floor(line))
    let useWidth = label.width + OkouSpace.sm * 2
    let reservedWidth = useButton.isHidden ? 0 : OkouSpace.sm + useWidth
    let available = max(0, width - reservedWidth)
    let fitted = suggestion.sizeThatFits(CGSize(width: available, height: unbounded.height))
    let textWidth = min(ceil(fitted.width), available)
    let text = CGRect(x: 0, y: 0, width: textWidth, height: ceil(fitted.height))
    let useY = (text.midY - useHeight / 2).rounded()
    let use = CGRect(x: text.maxX + OkouSpace.sm, y: useY, width: useWidth, height: useHeight)
    return Layout(
      size: CGSize(width: textWidth + reservedWidth, height: text.height), suggestion: text,
      use: use)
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
