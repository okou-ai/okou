import UIKit
import XCTest

@testable import Okou

@MainActor
final class DesktopGestureTests: XCTestCase {
  private let picture = DesktopGeometry(
    fitted: CGRect(x: 0, y: 140, width: 320, height: 180), scale: 1, anchor: .zero)

  func testDriftBeforePinchingNeverSendsAScrollEvenIfThePanEndsLast() throws {
    var gesture = DesktopTwoFingerGesture.idle
    let center = CGPoint(x: 160, y: 220)
    let drift = CGPoint(x: 0, y: -11)
    XCTAssertNil(gesture.scroll(.began, at: center, translation: drift))
    let zoom = try XCTUnwrap(gesture.pinch(.began, at: center, scale: 2, in: picture))
    XCTAssertGreaterThan(zoom.scale, picture.scale)
    let movement = CGPoint(x: 0, y: -50)
    XCTAssertNil(gesture.scroll(.changed, at: center, translation: movement))
    _ = gesture.pinch(.ended, at: center, scale: 1, in: zoom)
    XCTAssertNil(gesture.scroll(.ended, at: center, translation: movement))
  }

  func testPinchCanStartInTheLetterboxWithoutMakingItClickable() throws {
    var gesture = DesktopTwoFingerGesture.idle
    let margin = CGPoint(x: 80, y: 110)
    XCTAssertNil(picture.point(margin))
    let zoom = try XCTUnwrap(gesture.pinch(.began, at: margin, scale: 2, in: picture))
    XCTAssertGreaterThan(zoom.scale, picture.scale)
    XCTAssertNil(gesture.scroll(.began, at: margin, translation: CGPoint(x: 40, y: 0)))
    let fit = try XCTUnwrap(gesture.pinch(.changed, at: margin, scale: 0.5, in: zoom))
    XCTAssertEqual(fit.scale, picture.scale)
  }

  func testParallelScrollKeepsItsTargetAndIgnoresLateFingerSpread() throws {
    var gesture = DesktopTwoFingerGesture.idle
    let target = CGPoint(x: 160, y: 230)
    XCTAssertNil(gesture.scroll(.began, at: target, translation: .zero))
    let delta = CGPoint(x: 0, y: -40)
    let moved = CGPoint(x: 160, y: 190)
    let scroll = try XCTUnwrap(gesture.scroll(.changed, at: moved, translation: delta))
    XCTAssertEqual(scroll.start, target)
    XCTAssertEqual(scroll.delta, delta)
    XCTAssertNil(gesture.pinch(.began, at: moved, scale: 1.1, in: picture))
    let more = CGPoint(x: 0, y: -2)
    let next = try XCTUnwrap(gesture.scroll(.changed, at: moved, translation: more))
    XCTAssertNil(next.start)
    XCTAssertEqual(next.delta, more)
  }

  func testShortScrollCommitsOnLiftAndDiscardsCancelledMotion() throws {
    var gesture = DesktopTwoFingerGesture.idle
    let location = CGPoint(x: 160, y: 235)
    let small = CGPoint(x: 0, y: 5)
    XCTAssertNil(gesture.scroll(.began, at: location, translation: small))
    XCTAssertNil(gesture.scroll(.cancelled, at: location, translation: small))
    XCTAssertNil(gesture.scroll(.began, at: location, translation: small))
    let scroll = try XCTUnwrap(gesture.scroll(.ended, at: .zero, translation: small))
    XCTAssertEqual(scroll.start, CGPoint(x: 160, y: 230))
    XCTAssertEqual(scroll.delta, small)
  }
}
