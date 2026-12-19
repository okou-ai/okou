import SwiftUI

extension EnvironmentValues {
  @Entry var imagePreviewPan: (@MainActor (UIPanGestureRecognizer) -> Void)?
  @Entry var imagePreviewInMotion: Bool?
}

/// Keep the presenting chat under the image as it follows a one-finger vertical drag.
struct ImagePreviewSwipeDismiss<Content: View>: View {
  let dismiss: () -> Void
  @ViewBuilder let content: () -> Content
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var dragOffset: CGFloat = 0
  @State private var startedDown = true
  @State private var inMotion = false
  @State private var isLeaving = false

  var body: some View {
    GeometryReader { geometry in
      let insets = geometry.safeAreaInsets
      let height = geometry.size.height + insets.top + insets.bottom
      let progress = reduceMotion ? 0 : min(1, abs(dragOffset) / max(1, height * 0.25))
      let bottomRadius = OkouRadius.sheet * progress
      content()
        .environment(\.imagePreviewPan, { handle($0, height: height) })
        .environment(\.imagePreviewInMotion, inMotion)
        // Keep the same top edge at rest and in flight. A background that extends into
        // the status bar only while touching it would jump on the first frame of a drag.
        .padding(.top, OkouSpace.xs)
        .padding(.bottom, insets.bottom)
        .background(OkouColor.background, ignoresSafeAreaEdges: [])
        .clipShape(
          UnevenRoundedRectangle(
            topLeadingRadius: OkouRadius.sheet, bottomLeadingRadius: bottomRadius,
            bottomTrailingRadius: bottomRadius, topTrailingRadius: OkouRadius.sheet)
        )
        .scaleEffect(1 - 0.06 * progress)
        .offset(y: reduceMotion ? 0 : dragOffset)
        .opacity(reduceMotion && isLeaving ? 0 : 1)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background {
          OkouMediaColor.scrim.opacity(isLeaving ? 0 : 0.26 - 0.14 * progress)
            .ignoresSafeArea()
        }
        .contentShape(Rectangle())
        .gesture(
          ImagePreviewPan { pan in handle(pan, height: height) }
        )
        .allowsHitTesting(!isLeaving)
        .ignoresSafeArea(.container, edges: .bottom)
    }
    .presentationBackground(.clear)
    .accessibilityAction(.escape, dismiss)
  }

  private func handle(_ pan: UIPanGestureRecognizer, height: CGFloat) {
    guard !isLeaving else { return }
    let window = pan.view?.window
    var translation = pan.translation(in: window)
    if pan.state == .began {
      startedDown = pan.velocity(in: window).y >= 0
      inMotion = true
    }
    // Returning past the starting point cancels this pull, even on a fast reversal.
    translation.y = startedDown ? max(0, translation.y) : min(0, translation.y)
    switch pan.state {
    case .began, .changed:
      dragOffset = translation.y
    case .ended:
      let velocity = pan.velocity(in: window)
      if ImagePreviewPan.shouldDismiss(translation: translation, velocity: velocity) {
        withAnimation(OkouMotion.press) {
          isLeaving = true
          dragOffset = translation.y < 0 ? -height : height
        } completion: {
          // The preview has already left the screen. Do not slide the cover out a second time.
          var transaction = Transaction()
          transaction.disablesAnimations = true
          withTransaction(transaction) { dismiss() }
        }
      } else {
        settle()
      }
    case .failed, .cancelled:
      settle()
    default:
      break
    }
  }

  private func settle() {
    withAnimation(reduceMotion ? nil : OkouMotion.disclosure, completionCriteria: .removed) {
      dragOffset = 0
    } completion: {
      if dragOffset == 0 { inMotion = false }
    }
  }
}

struct ImagePreviewPan: UIGestureRecognizerRepresentable {
  let handle: (UIPanGestureRecognizer) -> Void

  func makeCoordinator(converter: CoordinateSpaceConverter) -> Coordinator {
    Coordinator()
  }

  func makeUIGestureRecognizer(context: Context) -> UIPanGestureRecognizer {
    let pan = UIPanGestureRecognizer()
    context.coordinator.configure(pan)
    return pan
  }

  func handleUIGestureRecognizerAction(_ pan: UIPanGestureRecognizer, context: Context) {
    handle(pan)
  }

  static func shouldDismiss(translation: CGPoint, velocity: CGPoint) -> Bool {
    let distance = translation.y
    guard abs(distance) > abs(translation.x) else { return false }
    return abs(distance) >= 96
      || (abs(distance) >= 16 && abs(velocity.y) >= 650 && distance * velocity.y > 0)
  }

  final class Coordinator: NSObject, UIGestureRecognizerDelegate {
    func configure(_ pan: UIPanGestureRecognizer) {
      pan.maximumNumberOfTouches = 1
      pan.cancelsTouchesInView = false
      pan.delegate = self
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
      guard let pan = gestureRecognizer as? UIPanGestureRecognizer else { return false }
      let direction = pan.velocity(in: pan.view)
      return abs(direction.y) > abs(direction.x)
    }

    func gestureRecognizer(
      _ gestureRecognizer: UIGestureRecognizer,
      shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer
    ) -> Bool {
      otherGestureRecognizer is UIPanGestureRecognizer
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch)
      -> Bool
    {
      // A zoomed image keeps its pan even at a scroll edge.
      var ancestor = touch.view
      while let view = ancestor {
        if view is UIControl { return false }
        if view is MessageImageWebView,
          gestureRecognizer.view?.isDescendant(of: view) != true
        {
          return false
        }
        if let scroll = view as? UIScrollView,
          scroll.isZooming || scroll.zoomScale > scroll.minimumZoomScale * 1.01
        {
          return false
        }
        ancestor = view.superview
      }
      return true
    }
  }
}
