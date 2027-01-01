import XCTest

@testable import Okou

@MainActor
final class MessageImageViewportTests: XCTestCase {
  func testOriginalKeepsTheSameDetailAcrossResolutionsAndLetterboxing() {
    let viewport = MessageImageViewport()
    let visible = CGSize(width: 300, height: 600)
    viewport.record(
      zoom: 3, bounds: CGRect(origin: CGPoint(x: 480, y: -75), size: visible),
      image: CGSize(width: 900, height: 450))

    // A rounded thumbnail and the decoded original can have slightly different aspect ratios.
    let bitmap = CGRect(x: 0, y: 0, width: visible.width * viewport.magnification, height: 448)
    let webImage = bitmap.offsetBy(
      dx: 0, dy: (visible.height * viewport.magnification - bitmap.height) / 2)
    for image in [bitmap, webImage] {
      let origin = viewport.offset(in: visible, image: image)
      let region = CGRect(origin: origin, size: visible)
      XCTAssertEqual((region.midX - image.minX) / image.width, 0.7, accuracy: 0.001)
      XCTAssertEqual((region.midY - image.minY) / image.height, 0.5, accuracy: 0.001)
      XCTAssertEqual(image.width / region.width, 3, accuracy: 0.001)
    }
  }

  func testPaintDuringPinchUsesTheFinalFocalPoint() {
    let viewport = MessageImageViewport()
    viewport.interacting = true
    var zoom: CGFloat?
    var point: CGPoint?
    viewport.whenSettled {
      zoom = viewport.magnification
      point = viewport.center
    }
    XCTAssertNil(zoom)
    viewport.record(
      zoom: 2, bounds: CGRect(x: 75, y: 600, width: 300, height: 600),
      image: CGSize(width: 600, height: 1_200))
    viewport.interacting = false
    XCTAssertEqual(zoom, 2)
    XCTAssertEqual(point, CGPoint(x: 0.375, y: 0.75))
  }
}
