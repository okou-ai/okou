import SwiftUI

/// Restores a message and its viewport offset after explicit presentation changes.
/// Uses public scroll APIs without replacing the container's delegate.
@MainActor
final class ConversationScrollAnchor: NSObject {
  private let markers = NSHashTable<ConversationRowMarker>.weakObjects()
  private weak var scrollView: UIScrollView?
  private var position: ConversationReadingPosition?
  private var displayLink: CADisplayLink?
  private var settlingFrames = 0
  private var followsBottom = false
  private var reportedPosition: ConversationReadingPosition?
  private var keyboardAnimationDeadline: CFTimeInterval = 0
  private var keyboardAnimationOptions = UIView.AnimationOptions()
  var isScrolling = false {
    didSet { if !isScrolling { layoutDidChange() } }
  }
  var revealRow: (@MainActor (String) -> Void)?
  var viewportDidChange: (@MainActor () -> Void)?
  var readingPositionDidChange: (@MainActor (ConversationReadingPosition) -> Void)?
  var isPresentedMarker: (@MainActor (ConversationRowMarker) -> Bool)?
  var preservedPosition: ConversationReadingPosition? { position }

  init(position: ConversationReadingPosition?) {
    self.position = position
    super.init()
    NotificationCenter.default.addObserver(
      self, selector: #selector(keyboardWillChangeFrame(_:)),
      name: UIResponder.keyboardWillChangeFrameNotification, object: nil)
  }

  @objc private func keyboardWillChangeFrame(_ notification: Notification) {
    guard
      let duration = notification.userInfo?[UIResponder.keyboardAnimationDurationUserInfoKey]
        as? Double,
      let curve = notification.userInfo?[UIResponder.keyboardAnimationCurveUserInfoKey] as? UInt
    else { return }
    keyboardAnimationDeadline = CACurrentMediaTime() + duration
    keyboardAnimationOptions = UIView.AnimationOptions(rawValue: curve << 16)
      .union([.beginFromCurrentState, .allowUserInteraction])
  }

  func setContentInsets(_ insets: UIEdgeInsets, in scrollView: UIScrollView, animated: Bool) {
    // Shrinking the bottom inset can clamp the last row before the next anchor
    // correction. Include that offset change in the keyboard animation.
    let collapses = insets.bottom < scrollView.contentInset.bottom
    animateWithKeyboard(when: animated && collapses) {
      scrollView.contentInset = insets
      scrollView.verticalScrollIndicatorInsets = insets
    }
  }

  private func animateWithKeyboard(
    when enabled: Bool = true, _ changes: @escaping @MainActor () -> Void
  ) {
    let duration = keyboardAnimationDeadline - CACurrentMediaTime()
    guard enabled, duration > 0, !UIAccessibility.isReduceMotionEnabled else {
      changes()
      return
    }
    UIView.animate(withDuration: duration, delay: 0, options: keyboardAnimationOptions) {
      changes()
    }
  }

  private func setContentOffset(_ y: CGFloat, in scrollView: UIScrollView) {
    let offset = CGPoint(x: scrollView.contentOffset.x, y: y)
    // Frame-delayed anchor correction otherwise jumps ahead of the keyboard's native animation.
    animateWithKeyboard {
      scrollView.setContentOffset(offset, animated: false)
    }
  }

  func capture(messageID: String? = nil) -> ConversationReadingPosition? {
    guard let scrollView else { return nil }
    let top = scrollView.bounds.minY + scrollView.adjustedContentInset.top
    let bottom = scrollView.bounds.maxY - scrollView.adjustedContentInset.bottom
    let visible = markers.allObjects
      .filter { isEligible($0, in: scrollView) && (messageID.map($0.represents) ?? true) }
      .map { ($0.messageID, $0.convert($0.bounds, to: scrollView)) }
      .filter { $0.1.maxY > top && $0.1.minY < bottom }
      .min { $0.1.minY < $1.1.minY }
    guard let visible else { return nil }
    return ConversationReadingPosition(messageID: visible.0, offset: visible.1.minY - top)
  }

  func preserve(_ position: ConversationReadingPosition) {
    followsBottom = false
    if self.position != position {
      self.position = position
    }
    layoutDidChange()
  }

  func restore(_ position: ConversationReadingPosition) {
    // Revealing an already mounted row first snaps it to the top for one frame.
    // Only materialize the row below when no current native marker is available.
    preserve(position)
  }

  func followBottom() {
    position = nil
    followsBottom = true
    layoutDidChange()
  }

  func cancel() {
    position = nil
    followsBottom = false
    displayLink?.invalidate()
    displayLink = nil
    settlingFrames = 0
  }

  func layoutDidChange() {
    // Verify the correction after the native cell transaction settles.
    settlingFrames = 2
    scheduleFrame()
  }

  private func scheduleFrame() {
    guard position != nil || followsBottom || readingPositionDidChange != nil,
      !isScrolling, displayLink == nil
    else { return }
    // A main-queue yield can precede the native cell transaction. Correct on the next frame.
    let target = ConversationAnchorFrameTarget(anchor: self)
    let link = CADisplayLink(
      target: target, selector: #selector(ConversationAnchorFrameTarget.tick(_:)))
    displayLink = link
    link.add(to: .main, forMode: .common)
  }

  fileprivate func correctOnFrame(_ link: CADisplayLink) {
    guard displayLink === link else { return }
    link.invalidate()
    displayLink = nil
    correctPosition()
    if !isScrolling, let readingPositionDidChange, let captured = capture(),
      reportedPosition != captured
    {
      reportedPosition = captured
      readingPositionDidChange(captured)
    }
    if settlingFrames > 0 {
      settlingFrames -= 1
      scheduleFrame()
    }
  }

  fileprivate func register(_ marker: ConversationRowMarker) {
    guard marker.window != nil else { return }
    markers.add(marker)
    if let scroll = marker.enclosingScrollView, scrollView !== scroll {
      scrollView = scroll
    }
    layoutDidChange()
  }

  fileprivate func unregister(_ marker: ConversationRowMarker) {
    markers.remove(marker)
    layoutDidChange()
  }

  private func isEligible(_ marker: ConversationRowMarker, in scrollView: UIScrollView) -> Bool {
    marker.anchor === self && marker.window != nil && marker.enclosingScrollView === scrollView
      && (isPresentedMarker?(marker) ?? true)
  }

  private func correctPosition() {
    guard let scrollView, !isScrolling, !scrollView.isTracking, !scrollView.isDragging,
      !scrollView.isDecelerating
    else { return }
    // Commit pending native layout before measuring mounted row positions.
    scrollView.layoutIfNeeded()
    if followsBottom {
      let y = max(
        -scrollView.adjustedContentInset.top,
        scrollView.contentSize.height - scrollView.bounds.height
          + scrollView.adjustedContentInset.bottom)
      if abs(y - scrollView.contentOffset.y) > 0.5 {
        setContentOffset(y, in: scrollView)
        layoutDidChange()
      } else {
        followsBottom = false
      }
      return
    }
    guard let position else { return }
    guard
      let marker = markers.allObjects.first(where: {
        $0.represents(position.messageID) && isEligible($0, in: scrollView)
      })
    else {
      // Materialize a recycled anchor cell before correcting its viewport offset.
      if let revealRow {
        revealRow(position.messageID)
        // The ID is in the render window, but its cell transaction may not have committed yet.
        layoutDidChange()
      }
      return
    }
    let offset =
      marker.convert(marker.bounds, to: scrollView).minY
      - scrollView.bounds.minY - scrollView.adjustedContentInset.top
    let minimum = -scrollView.adjustedContentInset.top
    let maximum = max(
      minimum,
      scrollView.contentSize.height - scrollView.bounds.height
        + scrollView.adjustedContentInset.bottom)
    let y = min(maximum, max(minimum, scrollView.contentOffset.y + offset - position.offset))
    guard abs(y - scrollView.contentOffset.y) > 0.5 else { return }
    setContentOffset(y, in: scrollView)
    // Verify the resulting frame after native layout responds to this move.
    layoutDidChange()
  }
}

@MainActor
private final class ConversationAnchorFrameTarget: NSObject {
  weak var anchor: ConversationScrollAnchor?
  init(anchor: ConversationScrollAnchor) { self.anchor = anchor }
  @objc func tick(_ link: CADisplayLink) {
    guard let anchor else {
      link.invalidate()
      return
    }
    anchor.correctOnFrame(link)
  }
}

struct ConversationRowAnchor: UIViewRepresentable {
  let messageID: String
  let anchor: ConversationScrollAnchor
  var aliases: [String] = []

  func makeUIView(context: Context) -> ConversationRowMarker {
    let view = ConversationRowMarker()
    view.isUserInteractionEnabled = false
    return view
  }

  func updateUIView(_ view: ConversationRowMarker, context: Context) {
    view.anchor?.unregister(view)
    view.messageID = messageID
    view.aliases = aliases
    view.anchor = anchor
    anchor.register(view)
  }

  static func dismantleUIView(_ view: ConversationRowMarker, coordinator: ()) {
    view.anchor?.unregister(view)
    view.anchor = nil
  }
}

final class ConversationRowMarker: UIView {
  fileprivate(set) var messageID = ""
  fileprivate var aliases: [String] = []
  fileprivate func represents(_ id: String) -> Bool { messageID == id || aliases.contains(id) }
  fileprivate weak var anchor: ConversationScrollAnchor?

  var enclosingScrollView: UIScrollView? {
    var ancestor = superview
    while let view = ancestor {
      if let scroll = view as? UIScrollView { return scroll }
      ancestor = view.superview
    }
    return nil
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    if window == nil { anchor?.unregister(self) } else { anchor?.register(self) }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    anchor?.register(self)
  }
}
