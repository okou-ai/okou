import AppKit
import OkouCore
import QuartzCore

/// Screen corner anchor for the floating live preview stack.
enum FloatingPreviewCorner: String, CaseIterable, Sendable {
  case topLeft
  case topRight
  case bottomLeft
  case bottomRight

  var isLeft: Bool { self == .topLeft || self == .bottomLeft }
  var isBottom: Bool { self == .bottomLeft || self == .bottomRight }
}

/// Non-activating borderless panel that never steals focus from the user's active app
/// and is excluded from system screenshots so `agent-desktop` captures stay clean.
private final class NonActivatingPreviewPanel: NSPanel {
  override var canBecomeKey: Bool { false }
  override var canBecomeMain: Bool { false }
}

/// Codex-inspired floating Picture-in-Picture stack panel:
/// - Rounded glass-bordered card with soft layered shadow and spring entrance/exit
/// - Stacked depth cards when multiple `agent-desktop` tasks run concurrently
/// - Drag anywhere + velocity-aware spring snap to the 4 visible-screen corners
/// - Inner-corner drag resize preserving target window aspect ratio
/// - Hover-revealed control scrim with background-luminance-adaptive buttons
/// - Completion checkmark overlay with target app icon before graceful fade-out
@MainActor
final class FloatingPreviewPanel {
  static let minWidth: CGFloat = 240
  static let maxWidth: CGFloat = 520
  static let defaultWidth: CGFloat = 340
  private static let screenInset: CGFloat = 20
  private static let shadowPadding: CGFloat = 22
  private static let cardCornerRadius: CGFloat = 16
  fileprivate static let resizeHandleExtent: CGFloat = 24

  var onFocusWindow: ((AgentDesktopWindowTarget) -> Void)?
  var onPromoteItem: ((String) -> Void)?
  var onDismissTask: ((String) -> Void)?
  var onDismissAll: (() -> Void)?
  var onStopComputerUse: (() -> Void)?
  var onCornerCommitted: ((FloatingPreviewCorner) -> Void)?
  var onWidthSettled: ((CGFloat) -> Void)?

  private let panel: NonActivatingPreviewPanel
  private let rootView: PreviewContainerView
  private let stackLayer = CALayer()
  private var backCardLayers: [CALayer] = []
  private let cardLayer = CALayer()
  private let mediaClipLayer = CALayer()
  private let surfaceLayer = CALayer()
  private let placeholderLayer = CALayer()
  private let borderLayer = CALayer()
  private let controlFogLayer = CAGradientLayer()
  private let completionOverlayLayer = CALayer()
  private let completionIconView = NSImageView()
  private let completionBadgeView = NSImageView()
  private let statusPill = NSVisualEffectView()
  private let statusDot = NSView()
  private let statusIconView = NSImageView()
  private let statusLabel = NSTextField(labelWithString: "")
  private let focusButton = PreviewIconButton(
    symbolName: "arrow.up.left.and.arrow.down.right", toolTip: "Focus window")
  private let closeButton = PreviewIconButton(
    symbolName: "xmark", toolTip: "Hide preview")

  private var presentations: [AgentDesktopPresentation] = []
  private var corner: FloatingPreviewCorner
  private var preferredWidth: CGFloat
  private var contentAspect: CGFloat = 16.0 / 10.0
  private var isHovered = false
  private var useDarkControlIcons = false
  private var isShown = false
  private var showingCompletionForId: String?

  var cardSize: CGSize {
    let maxW = max(Self.minWidth, min(Self.maxWidth, preferredWidth))
    let maxH = max(220, min(380, maxW))
    let aspect = max(0.35, min(2.8, contentAspect))
    var width = maxW
    var height = width / aspect
    if height > maxH {
      height = maxH
      width = height * aspect
    }
    width = max(168, min(maxW, width))
    height = max(136, min(maxH, height))
    return CGSize(width: width.rounded(), height: height.rounded())
  }

  var backingScale: CGFloat {
    panel.backingScaleFactor > 0 ? panel.backingScaleFactor : (NSScreen.main?.backingScaleFactor ?? 2)
  }

  init(corner: FloatingPreviewCorner, width: CGFloat) {
    self.corner = corner
    self.preferredWidth = max(Self.minWidth, min(Self.maxWidth, width))
    self.rootView = PreviewContainerView(frame: .zero)
    self.panel = NonActivatingPreviewPanel(
      contentRect: NSRect(x: 0, y: 0, width: 384, height: 264),
      styleMask: [.borderless, .nonactivatingPanel],
      backing: .buffered,
      defer: false)

    configurePanel()
    configureHierarchy()
    configureInteractions()
  }

  func update(presentations: [AgentDesktopPresentation]) {
    let previousLead = self.presentations.first
    self.presentations = presentations

    guard let lead = presentations.first else {
      hideAnimated()
      return
    }

    updateMetadata(for: lead)
    updateBackStackLayers(count: max(0, min(2, presentations.count - 1)))

    if lead.phase == .completed {
      showCompletionEffect(for: lead)
    } else if showingCompletionForId != nil {
      hideCompletionEffect()
    }

    if previousLead?.target.windowNumber != lead.target.windowNumber {
      // Clear stale surface while the new window's first SCStream frame arrives.
      CATransaction.begin()
      CATransaction.setDisableActions(true)
      surfaceLayer.contents = nil
      placeholderLayer.opacity = 1
      CATransaction.commit()
    }

    if !isShown {
      showAnimated()
    } else {
      layoutPanel(animated: true)
    }
  }

  func updateSurface(_ surface: SendableSurface, luminance: Double?) {
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    surfaceLayer.contents = surface.surface
    surfaceLayer.contentsGravity = .resizeAspect
    placeholderLayer.opacity = 0
    CATransaction.commit()

    if let luminance {
      let shouldUseDarkIcons = luminance > 0.62
      if shouldUseDarkIcons != useDarkControlIcons {
        useDarkControlIcons = shouldUseDarkIcons
        applyControlContrast(animated: true)
      }
    }
  }

  func updateContentAspect(windowSize: CGSize) {
    guard windowSize.width > 0, windowSize.height > 0 else { return }
    let nextAspect = max(0.35, min(2.8, windowSize.width / windowSize.height))
    guard abs(nextAspect - contentAspect) > 0.02 else { return }
    contentAspect = nextAspect
    if isShown { layoutPanel(animated: true) }
  }

  func hideImmediately() {
    presentations = []
    showingCompletionForId = nil
    isShown = false
    hideCompletionEffect()
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    surfaceLayer.contents = nil
    CATransaction.commit()
    panel.orderOut(nil)
  }

  // MARK: - Setup

  private func configurePanel() {
    panel.isFloatingPanel = true
    panel.level = .floating
    panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]
    panel.isOpaque = false
    panel.backgroundColor = .clear
    panel.hasShadow = false
    panel.hidesOnDeactivate = false
    panel.isReleasedWhenClosed = false
    panel.sharingType = .none
    panel.acceptsMouseMovedEvents = true
    panel.ignoresMouseEvents = false
    panel.contentView = rootView
  }

  private func configureHierarchy() {
    rootView.wantsLayer = true
    guard let rootLayer = rootView.layer else { return }
    rootLayer.masksToBounds = false
    rootLayer.addSublayer(stackLayer)
    stackLayer.masksToBounds = false

    for _ in 0..<2 {
      let back = CALayer()
      back.cornerRadius = Self.cardCornerRadius
      back.cornerCurve = .continuous
      back.backgroundColor = NSColor(white: 0.14, alpha: 0.88).cgColor
      back.borderWidth = 1
      back.borderColor = NSColor.white.withAlphaComponent(0.12).cgColor
      back.shadowColor = NSColor.black.cgColor
      back.shadowOpacity = 0.24
      back.shadowRadius = 10
      back.shadowOffset = CGSize(width: 0, height: -4)
      back.isHidden = true
      stackLayer.addSublayer(back)
      backCardLayers.append(back)
    }

    cardLayer.cornerRadius = Self.cardCornerRadius
    cardLayer.cornerCurve = .continuous
    cardLayer.backgroundColor = NSColor(white: 0.10, alpha: 0.96).cgColor
    cardLayer.shadowColor = NSColor.black.cgColor
    cardLayer.shadowOpacity = 0.36
    cardLayer.shadowRadius = 16
    cardLayer.shadowOffset = CGSize(width: 0, height: -6)
    stackLayer.addSublayer(cardLayer)

    mediaClipLayer.cornerRadius = Self.cardCornerRadius
    mediaClipLayer.cornerCurve = .continuous
    mediaClipLayer.masksToBounds = true
    cardLayer.addSublayer(mediaClipLayer)

    placeholderLayer.backgroundColor = NSColor(white: 0.12, alpha: 1.0).cgColor
    mediaClipLayer.addSublayer(placeholderLayer)

    surfaceLayer.contentsGravity = .resizeAspect
    mediaClipLayer.addSublayer(surfaceLayer)

    controlFogLayer.colors = [
      NSColor.black.withAlphaComponent(0.46).cgColor,
      NSColor.black.withAlphaComponent(0.14).cgColor,
      NSColor.clear.cgColor,
    ]
    controlFogLayer.locations = [0, 0.55, 1]
    controlFogLayer.startPoint = CGPoint(x: 0.5, y: 1.0)
    controlFogLayer.endPoint = CGPoint(x: 0.5, y: 0.0)
    controlFogLayer.opacity = 0
    mediaClipLayer.addSublayer(controlFogLayer)

    completionOverlayLayer.backgroundColor = NSColor.black.withAlphaComponent(0.42).cgColor
    completionOverlayLayer.opacity = 0
    mediaClipLayer.addSublayer(completionOverlayLayer)

    borderLayer.cornerRadius = Self.cardCornerRadius
    borderLayer.cornerCurve = .continuous
    borderLayer.borderWidth = 1
    borderLayer.borderColor = NSColor.white.withAlphaComponent(0.18).cgColor
    cardLayer.addSublayer(borderLayer)

    // Bottom-left ambient status pill.
    statusPill.material = .hudWindow
    statusPill.blendingMode = .withinWindow
    statusPill.state = .active
    statusPill.wantsLayer = true
    statusPill.layer?.cornerRadius = 11
    statusPill.layer?.cornerCurve = .continuous
    statusPill.layer?.masksToBounds = true
    statusPill.layer?.borderWidth = 0.5
    statusPill.layer?.borderColor = NSColor.white.withAlphaComponent(0.18).cgColor

    statusDot.wantsLayer = true
    statusDot.layer?.cornerRadius = 3.5
    statusDot.layer?.backgroundColor = NSColor.systemGreen.cgColor

    statusIconView.imageScaling = .scaleProportionallyDown

    statusLabel.font = .systemFont(ofSize: 11, weight: .medium)
    statusLabel.textColor = NSColor.white.withAlphaComponent(0.92)
    statusLabel.lineBreakMode = .byTruncatingTail

    statusPill.addSubview(statusDot)
    statusPill.addSubview(statusIconView)
    statusPill.addSubview(statusLabel)
    rootView.addSubview(statusPill)

    // Completion app icon + checkmark overlay.
    completionIconView.imageScaling = .scaleProportionallyUpOrDown
    completionIconView.alphaValue = 0
    completionBadgeView.image = NSImage(
      systemSymbolName: "checkmark.circle.fill", accessibilityDescription: "Completed")
    completionBadgeView.contentTintColor = .systemGreen
    completionBadgeView.symbolConfiguration = .init(pointSize: 22, weight: .semibold)
    completionBadgeView.wantsLayer = true
    completionBadgeView.layer?.backgroundColor = NSColor.white.cgColor
    completionBadgeView.layer?.cornerRadius = 11
    completionBadgeView.alphaValue = 0
    rootView.addSubview(completionIconView)
    rootView.addSubview(completionBadgeView)

    // Top-right hover-revealed buttons.
    focusButton.alphaValue = 0
    closeButton.alphaValue = 0
    focusButton.target = self
    focusButton.action = #selector(handleFocusClick)
    closeButton.target = self
    closeButton.action = #selector(handleCloseClick)
    rootView.addSubview(focusButton)
    rootView.addSubview(closeButton)
    applyControlContrast(animated: false)
  }

  private func configureInteractions() {
    rootView.onHoverChanged = { [weak self] hovered in
      self?.setHovered(hovered)
    }
    rootView.onCardClicked = { [weak self] point in
      self?.handleCardClick(at: point)
    }
    rootView.onSecondaryClick = { [weak self] event in
      self?.presentContextMenu(for: event)
    }
    rootView.onDragMoved = { [weak self] delta in
      self?.dragPanel(by: delta)
    }
    rootView.onDragEnded = { [weak self] velocity in
      self?.snapToNearestCorner(velocity: velocity)
    }
    rootView.onResizeDelta = { [weak self] widthDelta in
      self?.resizeBy(widthDelta: widthDelta)
    }
    rootView.onResizeEnded = { [weak self] in
      guard let self else { return }
      self.onWidthSettled?(self.cardSize.width)
    }
    rootView.resizeCornerProvider = { [weak self] in
      guard let self else { return .topLeft }
      return self.innerResizeCorner()
    }
  }

  // MARK: - Presentation & Layout

  private func updateMetadata(for presentation: AgentDesktopPresentation) {
    let appName =
      presentation.target.appName.isEmpty ? "App" : presentation.target.appName
    let suffix = presentation.phase == .completed ? " · Done" : ""
    statusLabel.stringValue = "Okou · \(appName)\(suffix)"
    statusDot.layer?.backgroundColor =
      (presentation.phase == .completed ? NSColor.systemBlue : NSColor.systemGreen).cgColor

    let appIcon = NSRunningApplication(processIdentifier: presentation.target.pid)?.icon
    statusIconView.image = appIcon
    statusIconView.isHidden = appIcon == nil
    completionIconView.image =
      appIcon ?? NSImage(systemSymbolName: "macwindow", accessibilityDescription: appName)
  }

  private func updateBackStackLayers(count: Int) {
    for (index, layer) in backCardLayers.enumerated() {
      layer.isHidden = index >= count
    }
  }

  private func showAnimated() {
    guard let targetFrame = panelFrame(for: corner) else { return }
    isShown = true
    panel.setFrame(targetFrame, display: false)
    layoutLayers(in: targetFrame.size)

    panel.alphaValue = 0
    panel.orderFrontRegardless()

    CATransaction.begin()
    CATransaction.setDisableActions(true)
    cardLayer.transform = CATransform3DMakeScale(0.90, 0.90, 1)
    CATransaction.commit()

    let spring = CASpringAnimation(keyPath: "transform.scale")
    spring.fromValue = 0.90
    spring.toValue = 1.0
    spring.stiffness = 280
    spring.damping = 24
    spring.mass = 0.9
    spring.duration = spring.settlingDuration
    cardLayer.transform = CATransform3DIdentity
    cardLayer.add(spring, forKey: "appearScale")

    NSAnimationContext.runAnimationGroup { ctx in
      ctx.duration = 0.22
      ctx.timingFunction = CAMediaTimingFunction(name: .easeOut)
      panel.animator().alphaValue = 1
    }
  }

  private func hideAnimated() {
    guard isShown else { return }
    isShown = false
    showingCompletionForId = nil

    NSAnimationContext.runAnimationGroup(
      { ctx in
        ctx.duration = 0.20
        ctx.timingFunction = CAMediaTimingFunction(name: .easeIn)
        panel.animator().alphaValue = 0
      },
      completionHandler: { [weak self] in
        Task { @MainActor [weak self] in
          guard let self, !self.isShown else { return }
          self.panel.orderOut(nil)
          self.hideCompletionEffect()
          CATransaction.begin()
          CATransaction.setDisableActions(true)
          self.surfaceLayer.contents = nil
          CATransaction.commit()
        }
      })
  }

  private func layoutPanel(animated: Bool) {
    guard let targetFrame = panelFrame(for: corner) else { return }
    if animated {
      NSAnimationContext.runAnimationGroup { ctx in
        ctx.duration = 0.24
        ctx.timingFunction = CAMediaTimingFunction(controlPoints: 0.22, 1.0, 0.36, 1.0)
        panel.animator().setFrame(targetFrame, display: true)
      }
    } else {
      panel.setFrame(targetFrame, display: true)
    }
    layoutLayers(in: targetFrame.size)
  }

  private func layoutLayers(in containerSize: CGSize) {
    let pad = Self.shadowPadding
    let cardFrame = CGRect(
      x: pad, y: pad,
      width: max(1, containerSize.width - pad * 2),
      height: max(1, containerSize.height - pad * 2))

    CATransaction.begin()
    CATransaction.setDisableActions(true)
    stackLayer.frame = CGRect(origin: .zero, size: containerSize)
    cardLayer.frame = cardFrame
    cardLayer.shadowPath = CGPath(
      roundedRect: CGRect(origin: .zero, size: cardFrame.size),
      cornerWidth: Self.cardCornerRadius, cornerHeight: Self.cardCornerRadius, transform: nil)
    mediaClipLayer.frame = CGRect(origin: .zero, size: cardFrame.size)
    placeholderLayer.frame = mediaClipLayer.bounds
    surfaceLayer.frame = mediaClipLayer.bounds
    borderLayer.frame = CGRect(origin: .zero, size: cardFrame.size)
    controlFogLayer.frame = CGRect(
      x: 0, y: max(0, cardFrame.height - 64), width: cardFrame.width, height: 64)
    completionOverlayLayer.frame = mediaClipLayer.bounds

    let stackDirection: CGFloat = corner.isBottom ? 1 : -1
    for (idx, back) in backCardLayers.enumerated() where !back.isHidden {
      let depth = CGFloat(idx + 1)
      let insetX = depth * 10
      let backWidth = max(40, cardFrame.width - insetX * 2)
      let backHeight = max(40, cardFrame.height - depth * 6)
      let backY = cardFrame.minY + stackDirection * (depth * 9)
      back.frame = CGRect(
        x: cardFrame.minX + insetX, y: backY, width: backWidth, height: backHeight)
    }
    CATransaction.commit()

    rootView.cardRect = cardFrame

    // Top-right hover buttons inside the card.
    let buttonSize: CGFloat = 26
    let buttonInset: CGFloat = 10
    let buttonY = cardFrame.maxY - buttonInset - buttonSize
    closeButton.frame = CGRect(
      x: cardFrame.maxX - buttonInset - buttonSize, y: buttonY, width: buttonSize,
      height: buttonSize)
    focusButton.frame = CGRect(
      x: closeButton.frame.minX - 6 - buttonSize, y: buttonY, width: buttonSize, height: buttonSize)

    // Bottom-left ambient pill.
    let labelSize = statusLabel.fittingSize
    let hasIcon = !statusIconView.isHidden
    let pillWidth = min(
      cardFrame.width - 20, 10 + 7 + 6 + (hasIcon ? 14 + 5 : 0) + labelSize.width + 10)
    let pillHeight: CGFloat = 22
    statusPill.frame = CGRect(
      x: cardFrame.minX + 10, y: cardFrame.minY + 10, width: max(64, pillWidth), height: pillHeight)
    statusDot.frame = CGRect(x: 8, y: (pillHeight - 7) / 2, width: 7, height: 7)
    var textX: CGFloat = 21
    if hasIcon {
      statusIconView.frame = CGRect(x: 20, y: (pillHeight - 14) / 2, width: 14, height: 14)
      textX = 39
    }
    statusLabel.frame = CGRect(
      x: textX, y: (pillHeight - labelSize.height) / 2,
      width: max(20, statusPill.bounds.width - textX - 8), height: labelSize.height)

    // Centered completion icon + checkmark badge.
    let iconSize: CGFloat = 64
    completionIconView.frame = CGRect(
      x: cardFrame.midX - iconSize / 2, y: cardFrame.midY - iconSize / 2, width: iconSize,
      height: iconSize)
    completionBadgeView.frame = CGRect(
      x: completionIconView.frame.maxX - 20, y: completionIconView.frame.minY + 2, width: 22,
      height: 22)
  }

  private func showCompletionEffect(for presentation: AgentDesktopPresentation) {
    guard showingCompletionForId != presentation.id else { return }
    showingCompletionForId = presentation.id

    NSAnimationContext.runAnimationGroup { ctx in
      ctx.duration = 0.24
      ctx.timingFunction = CAMediaTimingFunction(name: .easeOut)
      completionOverlayLayer.opacity = 1
      completionIconView.animator().alphaValue = 1
      completionBadgeView.animator().alphaValue = 1
    }
  }

  private func hideCompletionEffect() {
    showingCompletionForId = nil
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    completionOverlayLayer.opacity = 0
    CATransaction.commit()
    completionIconView.alphaValue = 0
    completionBadgeView.alphaValue = 0
  }

  private func setHovered(_ hovered: Bool) {
    guard hovered != isHovered else { return }
    isHovered = hovered
    NSAnimationContext.runAnimationGroup { ctx in
      ctx.duration = 0.16
      ctx.timingFunction = CAMediaTimingFunction(name: .easeOut)
      controlFogLayer.opacity = hovered ? 1 : 0
      focusButton.animator().alphaValue = hovered ? 1 : 0
      closeButton.animator().alphaValue = hovered ? 1 : 0
    }
  }

  private func applyControlContrast(animated: Bool) {
    let apply = { [self] in
      focusButton.setDarkAppearance(useDarkControlIcons)
      closeButton.setDarkAppearance(useDarkControlIcons)
      controlFogLayer.colors =
        useDarkControlIcons
        ? [
          NSColor.white.withAlphaComponent(0.32).cgColor,
          NSColor.white.withAlphaComponent(0.08).cgColor,
          NSColor.clear.cgColor,
        ]
        : [
          NSColor.black.withAlphaComponent(0.46).cgColor,
          NSColor.black.withAlphaComponent(0.14).cgColor,
          NSColor.clear.cgColor,
        ]
    }
    if animated {
      NSAnimationContext.runAnimationGroup { ctx in
        ctx.duration = 0.2
        apply()
      }
    } else {
      apply()
    }
  }

  // MARK: - Drag, Snap, Resize, Actions

  private func dragPanel(by delta: CGPoint) {
    var origin = panel.frame.origin
    origin.x += delta.x
    origin.y += delta.y
    panel.setFrameOrigin(origin)
  }

  private func snapToNearestCorner(velocity: CGPoint) {
    guard let screen = activeScreen() else { return }
    let visible = screen.visibleFrame
    let currentCenter = CGPoint(x: panel.frame.midX, y: panel.frame.midY)
    // Velocity-projected landing point (feels natural like Codex's spring throw).
    let projected = CGPoint(
      x: currentCenter.x + velocity.x * 0.14,
      y: currentCenter.y + velocity.y * 0.14)

    let chosenCorner: FloatingPreviewCorner
    let left = projected.x < visible.midX
    let bottom = projected.y < visible.midY
    switch (left, bottom) {
    case (true, false): chosenCorner = .topLeft
    case (false, false): chosenCorner = .topRight
    case (true, true): chosenCorner = .bottomLeft
    case (false, true): chosenCorner = .bottomRight
    }

    corner = chosenCorner
    onCornerCommitted?(chosenCorner)
    layoutPanel(animated: true)
  }

  private func resizeBy(widthDelta: CGFloat) {
    let nextWidth = max(Self.minWidth, min(Self.maxWidth, preferredWidth + widthDelta))
    guard abs(nextWidth - preferredWidth) >= 0.5 else { return }
    preferredWidth = nextWidth
    layoutPanel(animated: false)
  }

  private func innerResizeCorner() -> FloatingPreviewCorner {
    switch corner {
    case .topLeft: .bottomRight
    case .topRight: .bottomLeft
    case .bottomLeft: .topRight
    case .bottomRight: .topLeft
    }
  }

  private func activeScreen() -> NSScreen? {
    if let screen = panel.screen { return screen }
    let center = CGPoint(x: panel.frame.midX, y: panel.frame.midY)
    if let match = NSScreen.screens.first(where: { $0.frame.contains(center) }) { return match }
    return NSScreen.main ?? NSScreen.screens.first
  }

  private func panelFrame(for corner: FloatingPreviewCorner) -> CGRect? {
    guard let screen = activeScreen() else { return nil }
    let visible = screen.visibleFrame
    let size = cardSize
    let pad = Self.shadowPadding
    let totalWidth = size.width + pad * 2
    let totalHeight = size.height + pad * 2

    let cardX =
      corner.isLeft
      ? visible.minX + Self.screenInset
      : visible.maxX - Self.screenInset - size.width
    let cardY =
      corner.isBottom
      ? visible.minY + Self.screenInset
      : visible.maxY - Self.screenInset - size.height

    return CGRect(x: cardX - pad, y: cardY - pad, width: totalWidth, height: totalHeight)
  }

  private func handleCardClick(at point: CGPoint) {
    // Clicking a back-stack card peeking behind promotes it to lead; clicking the lead card focuses its window.
    for (idx, back) in backCardLayers.enumerated() where !back.isHidden {
      if back.frame.contains(point), !cardLayer.frame.contains(point),
        presentations.indices.contains(idx + 1)
      {
        onPromoteItem?(presentations[idx + 1].id)
        return
      }
    }
    if let lead = presentations.first {
      onFocusWindow?(lead.target)
    }
  }

  @objc private func handleFocusClick() {
    guard let lead = presentations.first else { return }
    onFocusWindow?(lead.target)
  }

  @objc private func handleCloseClick() {
    guard let lead = presentations.first else { return }
    onDismissTask?(lead.id)
  }

  private func presentContextMenu(for event: NSEvent) {
    let menu = NSMenu()
    if let lead = presentations.first {
      let focus = NSMenuItem(
        title: "Focus \(lead.target.appName.isEmpty ? "Window" : lead.target.appName)",
        action: #selector(handleFocusClick), keyEquivalent: "")
      focus.target = self
      menu.addItem(focus)
      menu.addItem(.separator())

      let hideTask = NSMenuItem(
        title: "Hide for this task", action: #selector(handleCloseClick), keyEquivalent: "")
      hideTask.target = self
      menu.addItem(hideTask)
    }
    let hideAll = NSMenuItem(
      title: "Hide for all active tasks", action: #selector(handleHideAll), keyEquivalent: "")
    hideAll.target = self
    menu.addItem(hideAll)
    menu.addItem(.separator())
    let stop = NSMenuItem(
      title: "Stop Computer Use", action: #selector(handleStopComputerUse), keyEquivalent: "")
    stop.target = self
    menu.addItem(stop)
    NSMenu.popUpContextMenu(menu, with: event, for: rootView)
  }

  @objc private func handleHideAll() { onDismissAll?() }
  @objc private func handleStopComputerUse() { onStopComputerUse?() }
}

// MARK: - Supporting Views

private final class PreviewIconButton: NSButton {
  private let backdropLayer = CALayer()

  init(symbolName: String, toolTip: String) {
    super.init(frame: .zero)
    self.toolTip = toolTip
    self.isBordered = false
    self.bezelStyle = .regularSquare
    self.image = NSImage(systemSymbolName: symbolName, accessibilityDescription: toolTip)?
      .withSymbolConfiguration(.init(pointSize: 11, weight: .semibold))
    self.imagePosition = .imageOnly
    self.wantsLayer = true
    self.layer?.cornerRadius = 13
    self.layer?.cornerCurve = .continuous
    self.layer?.masksToBounds = true
    self.layer?.addSublayer(backdropLayer)
    setDarkAppearance(false)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override func layout() {
    super.layout()
    backdropLayer.frame = bounds
  }

  func setDarkAppearance(_ dark: Bool) {
    contentTintColor = dark ? NSColor.black.withAlphaComponent(0.85) : NSColor.white
    backdropLayer.backgroundColor =
      dark
      ? NSColor.white.withAlphaComponent(0.55).cgColor
      : NSColor.black.withAlphaComponent(0.45).cgColor
  }
}

private final class PreviewContainerView: NSView {
  var cardRect: CGRect = .zero
  var resizeCornerProvider: (() -> FloatingPreviewCorner)?
  var onHoverChanged: ((Bool) -> Void)?
  var onCardClicked: ((CGPoint) -> Void)?
  var onSecondaryClick: ((NSEvent) -> Void)?
  var onDragMoved: ((CGPoint) -> Void)?
  var onDragEnded: ((CGPoint) -> Void)?
  var onResizeDelta: ((CGFloat) -> Void)?
  var onResizeEnded: (() -> Void)?

  private enum InteractionMode {
    case none
    case dragging
    case resizing(FloatingPreviewCorner)
  }

  private var trackingArea: NSTrackingArea?
  private var interaction: InteractionMode = .none
  private var dragStartScreenPoint: CGPoint = .zero
  private var lastScreenPoint: CGPoint = .zero
  private var lastEventTime: TimeInterval = 0
  private var velocity: CGPoint = .zero
  private var moved = false

  override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

  override func updateTrackingAreas() {
    super.updateTrackingAreas()
    if let existing = trackingArea { removeTrackingArea(existing) }
    let area = NSTrackingArea(
      rect: bounds,
      options: [.mouseEnteredAndExited, .mouseMoved, .activeAlways, .inVisibleRect],
      owner: self,
      userInfo: nil)
    addTrackingArea(area)
    trackingArea = area
  }

  override func mouseEntered(with event: NSEvent) {
    onHoverChanged?(true)
  }

  override func mouseExited(with event: NSEvent) {
    onHoverChanged?(false)
    NSCursor.arrow.set()
  }

  override func mouseMoved(with event: NSEvent) {
    let point = convert(event.locationInWindow, from: nil)
    if isPointInResizeCorner(point) {
      NSCursor.crosshair.set()
    } else {
      NSCursor.arrow.set()
    }
  }

  override func rightMouseDown(with event: NSEvent) {
    onSecondaryClick?(event)
  }

  override func mouseDown(with event: NSEvent) {
    let point = convert(event.locationInWindow, from: nil)
    let screenPoint = NSEvent.mouseLocation
    dragStartScreenPoint = screenPoint
    lastScreenPoint = screenPoint
    lastEventTime = event.timestamp
    velocity = .zero
    moved = false

    if let resizeCorner = resizeCornerProvider?(), isPointInResizeCorner(point) {
      interaction = .resizing(resizeCorner)
    } else {
      interaction = .dragging
    }
  }

  override func mouseDragged(with event: NSEvent) {
    let screenPoint = NSEvent.mouseLocation
    let dx = screenPoint.x - lastScreenPoint.x
    let dy = screenPoint.y - lastScreenPoint.y
    let dt = max(0.001, event.timestamp - lastEventTime)
    velocity = CGPoint(x: dx / dt, y: dy / dt)
    lastScreenPoint = screenPoint
    lastEventTime = event.timestamp

    if hypot(screenPoint.x - dragStartScreenPoint.x, screenPoint.y - dragStartScreenPoint.y) > 4 {
      moved = true
    }

    switch interaction {
    case .dragging:
      onDragMoved?(CGPoint(x: dx, y: dy))
    case .resizing(let resizeCorner):
      let signedDelta = resizeCorner.isLeft ? -dx : dx
      onResizeDelta?(signedDelta)
    case .none:
      break
    }
  }

  override func mouseUp(with event: NSEvent) {
    let localPoint = convert(event.locationInWindow, from: nil)
    defer { interaction = .none }
    switch interaction {
    case .dragging:
      if moved {
        onDragEnded?(velocity)
      } else {
        onCardClicked?(localPoint)
      }
    case .resizing:
      onResizeEnded?()
    case .none:
      break
    }
  }

  private func isPointInResizeCorner(_ point: CGPoint) -> Bool {
    guard let resizeCorner = resizeCornerProvider?(), !cardRect.isEmpty else { return false }
    let extent = FloatingPreviewPanel.resizeHandleExtent
    let rect: CGRect
    switch resizeCorner {
    case .topLeft:
      rect = CGRect(x: cardRect.minX, y: cardRect.maxY - extent, width: extent, height: extent)
    case .topRight:
      rect = CGRect(
        x: cardRect.maxX - extent, y: cardRect.maxY - extent, width: extent, height: extent)
    case .bottomLeft:
      rect = CGRect(x: cardRect.minX, y: cardRect.minY, width: extent, height: extent)
    case .bottomRight:
      rect = CGRect(x: cardRect.maxX - extent, y: cardRect.minY, width: extent, height: extent)
    }
    return rect.contains(point)
  }
}
