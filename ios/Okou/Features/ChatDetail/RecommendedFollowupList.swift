import ChatDomain
import SwiftUI

struct RecommendedFollowupList: View {
  let source: ChatRecommendedFollowupSource
  let select: (String) -> Void
  @Environment(\.horizontalSizeClass) private var horizontalSizeClass

  var body: some View {
    if horizontalSizeClass == .regular {
      RecommendedFollowupVerticalList(source: source, select: select)
        .padding(.leading, ConversationCollectionRow.messageHorizontalInset + OkouSpace.six)
        .padding(.trailing, ConversationCollectionRow.messageHorizontalInset)
    } else {
      RecommendedFollowupRail(
        source: source,
        contentInsets: UIEdgeInsets(
          top: 0, left: ConversationCollectionRow.messageHorizontalInset + OkouSpace.six,
          bottom: 0, right: ConversationCollectionRow.messageHorizontalInset),
        select: select)
    }
  }
}

private struct RecommendedFollowupVerticalList: View {
  let source: ChatRecommendedFollowupSource
  let select: (String) -> Void

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.xs) {
      ForEach(Array(source.followups.enumerated()), id: \.offset) { index, followup in
        Button {
          select(followup.prompt)
        } label: {
          HStack(spacing: OkouSpace.sm) {
            if let icon = followup.symbolName {
              OkouIcon(icon, size: OkouIconSize.inline)
                .foregroundStyle(OkouColor.mutedForeground)
                .accessibilityHidden(true)
            }
            Text(followup.prompt)
              .font(.okou(.subheadline))
              .foregroundStyle(OkouColor.mutedForeground.opacity(0.8))
              .lineLimit(2)
              .multilineTextAlignment(.leading)
              .frame(maxWidth: .infinity, alignment: .leading)
            OkouIcon("arrow-up-right", size: OkouIconSize.inline)
              .foregroundStyle(OkouColor.mutedForeground.opacity(0.6))
              .accessibilityHidden(true)
          }
          .padding(.horizontal, OkouSpace.lg)
          .padding(.vertical, OkouSpace.md)
          .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget, alignment: .leading)
          .contentShape(RoundedRectangle(cornerRadius: OkouRadius.chat, style: .continuous))
        }
        .buttonStyle(RecommendedFollowupRowStyle())
        .accessibilityLabel(followup.prompt)
        .accessibilityValue(followup.accessibilityKindLabel)
        .accessibilityHint("Adds or selects this text in your draft for you to send.")
        .accessibilityIdentifier("recommended-followup-\(index)")
      }
    }
    .accessibilityIdentifier("recommended-followups")
  }
}

private struct RecommendedFollowupRowStyle: ButtonStyle {
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  func makeBody(configuration: Configuration) -> some View {
    let shape = RoundedRectangle(cornerRadius: OkouRadius.chat, style: .continuous)
    configuration.label
      .background(
        configuration.isPressed ? OkouColor.statePressed : OkouColor.stateHover, in: shape
      )
      .animation(reduceMotion ? nil : OkouMotion.press, value: configuration.isPressed)
  }
}

private struct RecommendedFollowupRail: UIViewRepresentable {
  let source: ChatRecommendedFollowupSource
  let contentInsets: UIEdgeInsets
  let select: (String) -> Void
  @ScaledMetric(relativeTo: .subheadline) private var fontSize: CGFloat = 15
  @ScaledMetric(relativeTo: .subheadline) private var iconSize: CGFloat = OkouIconSize.inline
  @ScaledMetric(relativeTo: .subheadline) private var maximumCardWidth: CGFloat = 272

  func makeUIView(context: Context) -> RecommendedFollowupRailView {
    RecommendedFollowupRailView(contentInsets: contentInsets)
  }

  func updateUIView(_ view: RecommendedFollowupRailView, context: Context) {
    view.configure(
      source: source, fontSize: fontSize, iconSize: iconSize,
      maximumCardWidth: maximumCardWidth, select: select)
  }

  func sizeThatFits(
    _ proposal: ProposedViewSize, uiView: RecommendedFollowupRailView, context: Context
  )
    -> CGSize?
  {
    guard let width = proposal.width else { return nil }
    return uiView.measuredSize(width: width)
  }
}

/// A native suggestion rail preserves horizontal touch/VoiceOver scrolling and
/// exposes the complete untruncated prompt as each button's accessible name.
final class RecommendedFollowupRailView: UIScrollView {
  private var source: ChatRecommendedFollowupSource?
  private var buttons: [RecommendedFollowupButton] = []
  private var select: (String) -> Void = { _ in }
  private var fontSize: CGFloat?
  private var maximumCardWidth: CGFloat = 272

  init(contentInsets: UIEdgeInsets) {
    super.init(frame: .zero)
    showsHorizontalScrollIndicator = false
    alwaysBounceHorizontal = false
    contentInsetAdjustmentBehavior = .never
    contentInset = contentInsets
    accessibilityIdentifier = "recommended-followups"
    accessibilityLabel = String(localized: "Keep going")
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  func configure(
    source: ChatRecommendedFollowupSource, fontSize: CGFloat, iconSize: CGFloat,
    maximumCardWidth: CGFloat, select: @escaping (String) -> Void
  ) {
    self.select = select
    guard self.source != source || self.fontSize != fontSize else {
      return
    }
    self.fontSize = fontSize
    self.maximumCardWidth = maximumCardWidth
    if self.source != source {
      self.source = source
      for button in buttons { button.removeFromSuperview() }
      buttons = source.followups.enumerated().map { index, followup in
        let button = RecommendedFollowupButton()
        button.addAction(
          UIAction { [weak self] _ in self?.select(followup.prompt) }, for: .touchUpInside)
        button.accessibilityLabel = followup.prompt
        button.accessibilityValue = followup.accessibilityKindLabel
        button.accessibilityHint = "Adds or selects this text in your draft for you to send."
        button.accessibilityIdentifier = "recommended-followup-\(index)"
        addSubview(button)
        return button
      }
      contentOffset = CGPoint(x: -contentInset.left, y: 0)
    }
    for (button, followup) in zip(buttons, source.followups) {
      button.configure(
        prompt: followup.prompt, icon: followup.symbolName,
        fontSize: fontSize, iconSize: iconSize)
    }
    setNeedsLayout()
    invalidateIntrinsicContentSize()
  }

  func measuredSize(width: CGFloat) -> CGSize {
    CGSize(width: width, height: sizes(width: width).map(\.height).max() ?? 44)
  }

  private func sizes(width: CGFloat) -> [CGSize] {
    let contentWidth = max(0, width - contentInset.left - contentInset.right)
    let maximum = min(maximumCardWidth, contentWidth * 0.72)
    return buttons.map { button in
      let natural = button.sizeThatFits(
        CGSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude))
      let cardWidth = min(maximum, natural.width)
      let size = button.sizeThatFits(CGSize(width: cardWidth, height: .greatestFiniteMagnitude))
      return CGSize(width: cardWidth, height: max(44, ceil(size.height)))
    }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    let sizes = sizes(width: bounds.width)
    let height = sizes.map(\.height).max() ?? 44
    var x: CGFloat = 0
    for (button, size) in zip(buttons, sizes) {
      button.frame = CGRect(x: x, y: 0, width: size.width, height: height)
      x += size.width + 8
    }
    let size = CGSize(width: max(0, x - 8), height: height)
    if contentSize != size { contentSize = size }
  }
}

extension ChatRecommendedFollowup {
  fileprivate var symbolName: String? {
    if kind == .talk { return nil }
    if kind == .workflow { return "workflow" }
    if kind == .email { return "mail" }
    return switch generationType {
    case .image: "image"
    case .presentation: "chart-no-axes-combined"
    case .website: "link"
    default: "package"
    }
  }

  fileprivate var accessibilityKindLabel: String {
    if kind == .workflow { return "Workflow suggestion" }
    if kind == .email { return "Email reply reminder" }
    guard kind == .generate else { return "Follow-up question" }
    switch generationType {
    case .image: return "Image suggestion"
    case .presentation: return "Presentation suggestion"
    case .website: return "Website suggestion"
    default: return "Generation suggestion"
    }
  }
}

private final class RecommendedFollowupButton: UIButton {
  private let promptLabel = UILabel()
  private let typeIcon = UIImageView()
  private var iconWidth: CGFloat = 0

  init() {
    super.init(frame: .zero)
    // Web quick reply: the neutral hover layer, not a tinted fill, and supporting-text colour.
    layer.cornerRadius = OkouRadius.chat
    layer.cornerCurve = .continuous
    backgroundColor = UIColor(OkouColor.stateHover)
    promptLabel.numberOfLines = 2
    promptLabel.lineBreakMode = .byTruncatingTail
    promptLabel.textColor = UIColor(OkouColor.mutedForeground.opacity(0.8))
    promptLabel.isUserInteractionEnabled = false
    promptLabel.isAccessibilityElement = false
    typeIcon.tintColor = UIColor(OkouColor.mutedForeground)
    typeIcon.contentMode = .scaleAspectFit
    typeIcon.isAccessibilityElement = false
    addSubview(promptLabel)
    addSubview(typeIcon)
    isAccessibilityElement = true
    accessibilityTraits = .button
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override var isHighlighted: Bool {
    didSet {
      if isHighlighted {
        backgroundColor = UIColor(OkouColor.statePressed)
      } else {
        backgroundColor = UIColor(OkouColor.stateHover)
      }
    }
  }

  override func accessibilityActivate() -> Bool {
    guard isEnabled else { return false }
    // VoiceOver uses the same native control action as a touch.
    sendActions(for: .touchUpInside)
    return true
  }

  func configure(prompt: String, icon: String?, fontSize: CGFloat, iconSize: CGFloat) {
    promptLabel.text = prompt
    promptLabel.font = OkouTypography.font(ofSize: fontSize)
    typeIcon.image = icon.flatMap { OkouIcon.uiImage($0) }
    iconWidth = icon == nil ? 0 : iconSize
  }

  override func sizeThatFits(_ size: CGSize) -> CGSize {
    let leading = iconWidth > 0 ? iconWidth + 6 : 0
    let label = promptLabel.sizeThatFits(
      CGSize(width: max(1, size.width - 32 - leading), height: .greatestFiniteMagnitude))
    return CGSize(
      width: label.width + 32 + leading, height: max(44, ceil(max(label.height, iconWidth)) + 24))
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    let leading = iconWidth > 0 ? iconWidth + 6 : 0
    let width = max(1, bounds.width - 32 - leading)
    let height = promptLabel.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude))
      .height
    promptLabel.frame = CGRect(x: 16 + leading, y: 12, width: width, height: height)
    typeIcon.frame = CGRect(
      x: 16, y: 12 + max(0, (promptLabel.font.lineHeight - iconWidth) / 2), width: iconWidth,
      height: iconWidth)
  }
}
