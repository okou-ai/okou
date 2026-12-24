import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class OkouAvatarTests: XCTestCase {
  func testEveryNodeWrittenByRigExistsInArtworkAndVisibleShapesArePopulated() {
    let validIDs = artworkNodeIDs(OkouAvatarArtwork.scene)
    for mood in OkouAvatarMood.allCases {
      for time in [0.0, mood.hero, mood.cycle * 0.5] {
        let frame = OkouAvatarRig.frame(mood, at: time)
        let written = Set(frame.transforms.keys)
          .union(frame.opacities.keys)
          .union(frame.paths.keys)
        XCTAssertEqual(written.subtracting(validIDs), [], "\(mood.rawValue)@\(time)")

        let visible = visibleShapes(in: OkouAvatarArtwork.scene, frame: frame)
        XCTAssertFalse(visible.isEmpty, "\(mood.rawValue)@\(time)")
        for shape in visible {
          XCTAssertFalse(shape.path.isEmpty, "\(mood.rawValue)@\(time):\(shape.id ?? "unnamed")")
        }
      }
    }
  }

  func testIdleFrameSkipsInactiveOverlaysAndDeadPathsWhilePreservingMotion() {
    let hero = OkouAvatarRig.frame(.idle, at: OkouAvatarMood.idle.hero)
    let later = OkouAvatarRig.frame(.idle, at: 3.0)
    let blink = OkouAvatarRig.frame(.idle, at: 1.98)

    for frame in [hero, later, blink] {
      XCTAssertTrue(frame.paths.isEmpty)
      XCTAssertTrue(frame.opacities.isEmpty)
      XCTAssertTrue(frame.torsoClipped)
      XCTAssertNil(frame.transforms["character-motion"])
      XCTAssertNil(frame.transforms["eyes-track"])
      XCTAssertNil(frame.transforms["nose"])
      XCTAssertNil(frame.transforms["cheeks"])
      XCTAssertNil(frame.transforms["mouth-o"])
      XCTAssertNil(frame.transforms["eye-left-star"])
      XCTAssertNil(frame.transforms["eye-right-star"])
      XCTAssertNil(frame.transforms["confetti-0"])
      XCTAssertNil(frame.transforms["sleep-z-0"])
      XCTAssertNil(frame.transforms["think-dot-0"])
      XCTAssertNil(frame.transforms["sparkle-0"])
      XCTAssertNil(frame.transforms["teardrop-left"])
      XCTAssertNil(frame.transforms["sweat-drop"])
      XCTAssertNil(frame.transforms["kiss-heart-0"])
      XCTAssertNil(frame.transforms["anger-vein"])
      XCTAssertNil(frame.transforms["question-mark"])
      XCTAssertNil(frame.transforms["dizzy-star-0"])
      XCTAssertNil(frame.transforms["focus-marks"])
    }

    XCTAssertNotEqual(hero.transforms["head-motion"], later.transforms["head-motion"])
    XCTAssertEqual(
      hero.transforms, OkouAvatarRig.frame(.idle, at: OkouAvatarMood.idle.hero).transforms)

    let visibleIDs = visibleNodeIDs(in: OkouAvatarArtwork.scene, frame: hero)
    XCTAssertTrue(visibleIDs.contains("eye-left-dot"))
    XCTAssertTrue(visibleIDs.contains("eye-right-dot"))
    XCTAssertTrue(visibleIDs.contains("brow-left"))
    XCTAssertTrue(visibleIDs.contains("brow-right"))
    XCTAssertTrue(visibleIDs.contains("smile"))
    XCTAssertFalse(visibleIDs.contains("party-confetti"))
    XCTAssertFalse(visibleIDs.contains("sleep-marks"))
    XCTAssertFalse(visibleIDs.contains("focus-marks"))
  }

  func testAllMoodsResolveExpectedVisibleOverlaysAndGuardEdgeCases() {
    let expectedVisible: [(OkouAvatarMood, [String])] = [
      (.sleepy, ["sleep-marks", "sleep-z-0"]),
      (.think, ["thinking-marks", "think-dot-0"]),
      (.surprise, ["surprise-marks", "mouth-o"]),
      (.happy, ["happy-marks", "sparkle-0", "eye-left-smile", "cheeks"]),
      (.wink, ["eye-left-dot", "eye-right-smile", "happy-marks"]),
      (.angry, ["anger-marks", "anger-vein", "anger-steam"]),
      (.cry, ["tears", "tear-stream-left", "mouth-cry", "eye-left-cry"]),
      (.sweat, ["sweat-drop"]),
      (.cool, ["glasses", "happy-marks"]),
      (.kiss, ["kiss-hearts", "kiss-heart-0", "mouth-kiss"]),
      (.confused, ["question-mark"]),
      (.dizzy, ["dizzy-stars", "dizzy-star-0", "eye-left-spiral"]),
      (.please, ["eye-left-shine", "eye-right-shine"]),
      (.focus, ["focus-marks"])
    ]
    for (mood, requiredIDs) in expectedVisible {
      let frame = OkouAvatarRig.frame(mood, at: mood.hero)
      let visible = visibleNodeIDs(in: OkouAvatarArtwork.scene, frame: frame)
      for id in requiredIDs {
        XCTAssertTrue(visible.contains(id), "\(mood.rawValue) missing \(id)")
      }
    }

    // Focus sets p.anger = 0.5, below the 0.6 anger-marks threshold.
    let focusFrame = OkouAvatarRig.frame(.focus, at: OkouAvatarMood.focus.hero)
    let focusVisible = visibleNodeIDs(in: OkouAvatarArtwork.scene, frame: focusFrame)
    XCTAssertFalse(focusVisible.contains("anger-marks"))
    XCTAssertNil(focusFrame.transforms["anger-vein"])
    XCTAssertNotNil(focusFrame.paths["brow-left"])

    // Laugh activates big-laugh mouth and explicitly hides its default-opaque tongue child.
    let laughFrame = OkouAvatarRig.frame(.laugh, at: OkouAvatarMood.laugh.hero)
    let laughVisible = visibleNodeIDs(in: OkouAvatarArtwork.scene, frame: laughFrame)
    XCTAssertTrue(laughVisible.contains("mouth-big-laugh"))
    XCTAssertTrue(laughVisible.contains("big-laugh-teeth"))
    XCTAssertFalse(laughVisible.contains("big-laugh-tongue"))

    // Blended-mouth moods still generate their deformed smile path (and brows where applicable).
    for mood in [OkouAvatarMood.nod, .shake, .shy, .pout] {
      let frame = OkouAvatarRig.frame(mood, at: mood.hero)
      XCTAssertNotNil(frame.paths["smile"], "\(mood.rawValue) missing smile path")
    }

    // Party prep (t = 0.3) produces negative p.hop; character-motion must still translate downward.
    let partyPrep = OkouAvatarRig.frame(.party, at: 0.3)
    XCTAssertFalse(partyPrep.torsoClipped)
    XCTAssertGreaterThan(partyPrep.transforms["character-motion"]?.ty ?? 0, 0)
    let partyHero = OkouAvatarRig.frame(.party, at: OkouAvatarMood.party.hero)
    let partyVisible = visibleNodeIDs(in: OkouAvatarArtwork.scene, frame: partyHero)
    XCTAssertTrue(partyVisible.contains("party-confetti"))
    XCTAssertTrue(partyVisible.contains("mouth-party"))
    XCTAssertTrue(partyVisible.contains("eye-left-star"))
    XCTAssertFalse(partyVisible.contains("smile"))
  }

  func testClockPreservesContinuousTimeAcrossScrollAndVisibilityPauses() {
    var clock = OkouAvatarClock()
    let base = Date(timeIntervalSinceReferenceDate: 1_000)
    let hero = OkouAvatarMood.idle.hero

    XCTAssertTrue(clock.isPaused)
    XCTAssertEqual(clock.time(for: .idle, at: base), hero, accuracy: 0.0001)

    // Appears while idle and advances normally.
    clock.setRunning(true, at: base)
    XCTAssertFalse(clock.isPaused)
    XCTAssertEqual(
      clock.time(for: .idle, at: base.addingTimeInterval(1.2)), hero + 1.2, accuracy: 0.0001)

    // Backward clock skew never steps time before the resumed point.
    XCTAssertEqual(
      clock.time(for: .idle, at: base.addingTimeInterval(-0.5)), hero, accuracy: 0.0001)

    // Active scroll pauses without losing played progress and holds still while scrolling.
    clock.setRunning(false, at: base.addingTimeInterval(1.2))
    XCTAssertTrue(clock.isPaused)
    XCTAssertEqual(clock.played, 1.2, accuracy: 0.0001)
    XCTAssertEqual(
      clock.time(for: .idle, at: base.addingTimeInterval(5.0)), hero + 1.2, accuracy: 0.0001)

    // Settling resumes continuously from played with zero jump.
    clock.setRunning(true, at: base.addingTimeInterval(5.0))
    XCTAssertEqual(
      clock.time(for: .idle, at: base.addingTimeInterval(5.0)), hero + 1.2, accuracy: 0.0001)
    XCTAssertEqual(
      clock.time(for: .idle, at: base.addingTimeInterval(5.5)), hero + 1.7, accuracy: 0.0001)

    // Disappearing while already paused does not double-count played time.
    clock.setRunning(false, at: base.addingTimeInterval(5.5))
    clock.setRunning(false, at: base.addingTimeInterval(8.0))
    XCTAssertEqual(clock.played, 1.7, accuracy: 0.0001)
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

    // Simulating UIKit still reporting scroll flags synchronously during the delegate callback:
    // the deferred post-delegate turn reconciles scrollActivity back to false.
    controller.scrollViewDidEndDecelerating(scrollView)
    controller.scrollActivity.setScrolling(true)
    XCTAssertTrue(controller.scrollActivity.isScrolling)
    let settled = expectation(description: "Post-delegate scroll settle runs")
    DispatchQueue.main.async { settled.fulfill() }
    wait(for: [settled], timeout: 1)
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

private struct ResolvedShape {
  let id: String?
  let path: Path
}

private func artworkNodeIDs(_ root: OkouAvatarNode) -> Set<String> {
  var ids = Set<String>()
  func collect(_ node: OkouAvatarNode) {
    if let id = node.id { ids.insert(id) }
    if case .some(.shape(let clip)) = node.clip { ids.insert(clip) }
    if case .group(let children) = node.content {
      for child in children { collect(child) }
    }
  }
  collect(root)
  return ids
}

private func visibleNodeIDs(in root: OkouAvatarNode, frame: OkouAvatarFrame) -> Set<String> {
  var ids = Set<String>()
  func visit(_ node: OkouAvatarNode) {
    let opacity = node.id.flatMap { frame.opacities[$0] } ?? node.opacity
    guard opacity > 0 else { return }
    if let id = node.id { ids.insert(id) }
    if case .group(let children) = node.content {
      for child in children { visit(child) }
    }
  }
  visit(root)
  return ids
}

private func visibleShapes(in root: OkouAvatarNode, frame: OkouAvatarFrame) -> [ResolvedShape] {
  var shapes: [ResolvedShape] = []
  func visit(_ node: OkouAvatarNode) {
    let opacity = node.id.flatMap { frame.opacities[$0] } ?? node.opacity
    guard opacity > 0 else { return }
    switch node.content {
    case .group(let children):
      for child in children { visit(child) }
    case .shape(let shape):
      let path = node.id.flatMap { frame.paths[$0] } ?? shape.path
      shapes.append(ResolvedShape(id: node.id, path: path))
    }
  }
  visit(root)
  return shapes
}
