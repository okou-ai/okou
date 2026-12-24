import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class OkouAvatarTests: XCTestCase {
  func testPlaybackExcludesScrollAndVisibilityPauses() {
    var clock = OkouAvatarClock()
    let start = Date(timeIntervalSinceReferenceDate: 1_000)
    let hero = OkouAvatarMood.idle.hero
    func played(_ seconds: TimeInterval) -> TimeInterval {
      clock.time(for: .idle, at: start.addingTimeInterval(seconds)) - hero
    }
    XCTAssertEqual(played(0), 0, accuracy: 0.0001)
    clock.setRunning(true, at: start)
    XCTAssertEqual(played(-0.5), 0, accuracy: 0.0001)
    XCTAssertEqual(played(1.2), 1.2, accuracy: 0.0001)
    clock.setRunning(false, at: start.addingTimeInterval(1.2))
    clock.setRunning(false, at: start.addingTimeInterval(4))
    XCTAssertEqual(played(5), 1.2, accuracy: 0.0001)
    clock.setRunning(true, at: start.addingTimeInterval(5))
    XCTAssertEqual(played(5.5), 1.7, accuracy: 0.0001)
  }

  func testCollectionControllerTogglesAvatarScrollActivityAcrossScrollLifecycle() throws {
    let origin = try XCTUnwrap(URL(string: "https://avatar-scroll.invalid"))
    let view = ConversationCollectionView(
      rows: [],
      markdown: MessageMarkdownCache(baseURL: origin),
      renderContext: { _ in
        MessageRenderPlan.Context(
          webURL: origin, action: nil, permissionMember: nil, artifacts: nil)
      },
      anchor: ConversationScrollAnchor(),
      scroll: ConversationCollectionScroll(),
      followsBottom: true,
      phaseChanged: { _ in },
      metricsChanged: { _ in },
      rowsPresented: { _ in },
      refresh: {},
      content: { _, _ in EmptyView() })
    let controller = ConversationCollectionController(source: view)
    defer { controller.stop() }
    // Queued scroll requests before viewDidLoad must not crash or mark scroll active.
    controller.scrollTo("conversation-bottom", anchor: .bottom, animated: true)
    XCTAssertFalse(controller.scrollActivity.isScrolling)

    controller.loadViewIfNeeded()
    let scrollView = UIScrollView()

    XCTAssertFalse(controller.scrollActivity.isScrolling)

    // Drag without deceleration pauses on begin and resumes on end.
    controller.scrollViewWillBeginDragging(scrollView)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.scrollViewDidEndDragging(scrollView, willDecelerate: false)
    XCTAssertFalse(controller.scrollActivity.isScrolling)

    // Drag with deceleration remains paused until deceleration ends.
    controller.scrollViewWillBeginDragging(scrollView)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.scrollViewDidEndDragging(scrollView, willDecelerate: true)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.scrollViewDidEndDecelerating(scrollView)
    XCTAssertFalse(controller.scrollActivity.isScrolling)

    // Non-animated scrollTo interrupting deceleration clears scroll activity without waiting
    // for a deceleration delegate callback that UIKit suppresses on setContentOffset.
    controller.scrollViewWillBeginDragging(scrollView)
    controller.scrollViewDidEndDragging(scrollView, willDecelerate: true)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.scrollTo("conversation-bottom", anchor: .bottom, animated: false)
    XCTAssertFalse(controller.scrollActivity.isScrolling)

    // Animated scroll completion and controller stop clear scroll activity.
    controller.scrollViewWillBeginDragging(scrollView)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.scrollViewDidEndScrollingAnimation(scrollView)
    XCTAssertFalse(controller.scrollActivity.isScrolling)

    controller.scrollViewWillBeginDragging(scrollView)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    controller.stop()
    XCTAssertFalse(controller.scrollActivity.isScrolling)
  }
}
