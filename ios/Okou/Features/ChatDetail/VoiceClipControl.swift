import SwiftUI
import UIKit

/// A single playback target for a voice message or composer voice draft.
final class VoiceClipControl: UIControl {
  enum Style: Hashable {
    case composer, compact, full
  }

  private static let barHeights: [CGFloat] = [
    5, 9, 16, 12, 6, 18, 24, 14, 7, 13, 20, 10, 5, 11, 18, 23, 14, 6, 12, 17, 8, 4
  ]
  private let glyph = UIImageView()
  private let disc = UIView()
  private let chip = UIView()
  private let time = UILabel()
  private let bars: [UIView]
  let fileIDs: [String]
  let style: Style
  weak var playback: VoiceClipPlayback? {
    didSet {
      guard oldValue !== playback else { return }
      oldValue?.detach(self)
      metadata?.cancel()
      metadata = nil
      duration = playback?.cachedDuration(fileIDs)
      render()
      loadDurationIfNeeded()
    }
  }
  private let isCurrent: @MainActor () -> Bool
  private var metadata: Task<Void, Never>?
  var duration: TimeInterval?
  private var progress = 0.0

  init(
    fileIDs: [String], style: Style, playback: VoiceClipPlayback?, fontSize: CGFloat,
    isCurrent: @escaping @MainActor () -> Bool = { true }
  ) {
    self.fileIDs = fileIDs
    self.style = style
    self.playback = playback
    duration = playback?.cachedDuration(fileIDs)
    self.isCurrent = isCurrent
    bars = Self.barHeights.prefix(style == .full ? Self.barHeights.count : 7).map { _ in UIView() }
    super.init(frame: .zero)
    if UIDevice.current.userInterfaceIdiom == .pad {
      addInteraction(UIPointerInteraction(delegate: self))
    }
    isAccessibilityElement = true
    accessibilityTraits = .button
    chip.isUserInteractionEnabled = false
    addSubview(chip)
    chip.addSubview(disc)
    disc.addSubview(glyph)
    glyph.contentMode = .scaleAspectFit
    for bar in bars { chip.addSubview(bar) }
    updateFontSize(fontSize)
    time.textAlignment = .right
    time.adjustsFontSizeToFitWidth = true
    time.minimumScaleFactor = 0.75
    chip.addSubview(time)
    addAction(UIAction { [weak self] _ in self?.toggle() }, for: .touchUpInside)
    render()
    registerForTraitChanges([UITraitUserInterfaceStyle.self], action: #selector(updateColors))
  }

  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override var isHighlighted: Bool {
    didSet { updateColors() }
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window == nil {
      metadata?.cancel()
      metadata = nil
      playback?.detach(self)
      return
    }

    if duration == nil, let cached = playback?.cachedDuration(fileIDs) {
      duration = cached
      render()
    }
    loadDurationIfNeeded()
  }

  private func loadDurationIfNeeded() {
    guard window != nil, let playback, duration == nil, metadata == nil else { return }
    metadata = Task { [weak self, weak playback] in
      guard let playback, let fileIDs = self?.fileIDs else { return }
      let duration = await playback.duration(fileIDs)
      guard !Task.isCancelled, let self else { return }
      self.metadata = nil
      if let duration {
        self.duration = duration
        if !playback.owns(self) { self.render() }
      }
    }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    let height = bounds.height
    let width = bounds.width
    let inset: CGFloat
    let discSize: CGFloat
    let minimumTimeWidth: CGFloat
    switch style {
    case .composer:
      (inset, discSize, minimumTimeWidth) = (OkouSpace.xs, OkouControl.composerItemThumbnail, 30)
      chip.layer.cornerRadius = 0
    case .compact:
      (inset, discSize, minimumTimeWidth) = (OkouSpace.sm, 26, 33)
      chip.layer.cornerRadius = 12
    case .full:
      (inset, discSize, minimumTimeWidth) = (OkouSpace.md, 32, 48)
      chip.layer.cornerRadius = height / 2
    }
    chip.frame = CGRect(x: 0, y: 0, width: width, height: height)
    disc.frame = CGRect(x: inset, y: (height - discSize) / 2, width: discSize, height: discSize)
    disc.layer.cornerRadius = discSize / 2
    let glyphInset = discSize / 4
    glyph.frame = disc.bounds.insetBy(dx: glyphInset, dy: glyphInset)
    let timeWidth = min(
      max(minimumTimeWidth, time.intrinsicContentSize.width),
      max(0, width - disc.frame.maxX - inset))
    time.frame = CGRect(
      x: width - timeWidth - inset, y: 0, width: timeWidth, height: height
    )
    let start = disc.frame.maxX + inset
    let pitch = max(0, time.frame.minX - inset - start) / CGFloat(bars.count)
    for (index, bar) in bars.enumerated() {
      let barHeight = Self.barHeights[index] * (style == .full ? 1 : 0.67)
      bar.frame = CGRect(
        x: start + pitch * CGFloat(index), y: (height - barHeight) / 2,
        width: min(3, pitch / 2), height: barHeight)
      bar.layer.cornerRadius = bar.bounds.width / 2
    }
  }

  override func accessibilityActivate() -> Bool {
    toggle()
  }

  func updateFontSize(_ fontSize: CGFloat) {
    let size = max(12, fontSize * 0.82)
    if time.font?.pointSize != size {
      time.font = UIFont.monospacedDigitSystemFont(ofSize: size, weight: .regular)
    }
  }

  @discardableResult private func toggle() -> Bool {
    guard isCurrent(), let playback else { return false }
    playback.toggle(self)
    return true
  }

  enum PlaybackState {
    case ready, loading, playing, paused, failed
  }

  func render(_ state: PlaybackState = .ready, elapsed: TimeInterval = 0) {
    let visibleTime = state == .playing || state == .paused ? elapsed : duration
    let label = visibleTime.map(Self.formatTime) ?? "–:––"
    if time.text != label {
      time.text = label
      setNeedsLayout()
    }
    progress = duration.map { $0 > 0 ? elapsed / $0 : 0 } ?? 0
    switch state {
    case .ready, .paused:
      glyph.image = OkouIcon.uiImage("play")
      accessibilityLabel = String(localized: "Play voice recording")
    case .playing:
      glyph.image = OkouIcon.uiImage("pause")
      accessibilityLabel = String(localized: "Pause voice recording")
    case .loading:
      glyph.image = OkouIcon.uiImage("hourglass")
      accessibilityLabel = String(localized: "Loading voice recording")
    case .failed:
      glyph.image = OkouIcon.uiImage("circle-alert")
      accessibilityLabel = String(localized: "Retry voice recording")
    }
    accessibilityValue = visibleTime.map {
      Duration.seconds($0.rounded(.down)).formatted(
        .units(allowed: [.minutes, .seconds], width: .wide))
    }
    updateColors()
  }

  private static func formatTime(_ time: TimeInterval) -> String {
    let seconds = Int(time.rounded(.down))
    return "\(seconds / 60):" + String(format: "%02d", seconds % 60)
  }

  @objc private func updateColors() {
    if style == .composer {
      chip.backgroundColor = isHighlighted ? UIColor(OkouColor.statePressed) : .clear
      chip.layer.borderWidth = 0
    } else {
      let fill = style == .compact ? OkouColor.gray50 : OkouColor.muted
      chip.backgroundColor = UIColor(isHighlighted ? OkouColor.statePressed : fill)
      chip.layer.borderWidth = OkouSpace.hairline
      let borderColor = UIColor(OkouColor.border).resolvedColor(with: traitCollection)
      chip.layer.borderColor = borderColor.cgColor
    }
    disc.backgroundColor = UIColor(OkouColor.foreground)
    glyph.tintColor = UIColor(OkouColor.background)
    time.textColor = UIColor(OkouColor.mutedForeground)
    for (index, bar) in bars.enumerated() {
      let played = Double(index + 1) / Double(bars.count) <= progress
      bar.backgroundColor = UIColor(
        played ? OkouMediaColor.voiceProgress : OkouColor.mutedForeground)
    }
  }
}

extension VoiceClipControl: UIPointerInteractionDelegate {
  func pointerInteraction(_ interaction: UIPointerInteraction, styleFor region: UIPointerRegion)
    -> UIPointerStyle?
  {
    guard isEnabled, playback != nil else { return nil }
    return UIPointerStyle(
      effect: .highlight(UITargetedPreview(view: chip)),
      shape: .roundedRect(bounds, radius: chip.layer.cornerRadius))
  }
}

/// Renders all recorded segments for one message or draft in a single sequential player.
struct MessageVoicePlayer: UIViewRepresentable {
  let fileIDs: [String]
  let style: VoiceClipControl.Style
  let playback: VoiceClipPlayback?
  let identifier: String
  @ScaledMetric(relativeTo: .body) private var fontSize: CGFloat = 17

  init(
    fileIDs: [String], style: VoiceClipControl.Style, playback: VoiceClipPlayback?,
    identifier: String = "message-voice-player"
  ) {
    self.fileIDs = fileIDs
    self.style = style
    self.playback = playback
    self.identifier = identifier
  }

  func makeUIView(context: Context) -> VoiceClipControl {
    let control = VoiceClipControl(
      fileIDs: fileIDs, style: style, playback: playback, fontSize: fontSize)
    control.accessibilityIdentifier = identifier
    return control
  }

  func updateUIView(_ control: VoiceClipControl, context: Context) {
    control.playback = playback
    control.updateFontSize(fontSize)
  }

  func sizeThatFits(_ proposal: ProposedViewSize, uiView: VoiceClipControl, context: Context)
    -> CGSize?
  {
    let width: CGFloat
    let height: CGFloat
    switch style {
    case .full:
      width = 245
      height = 48
    case .compact:
      width = 136
      height = OkouControl.minimumTarget
    case .composer:
      width = 112
      height = OkouControl.composerItemHeight
    }
    return CGSize(
      width: min(width, proposal.width ?? width), height: max(height, ceil(fontSize * 1.5)))
  }
}
