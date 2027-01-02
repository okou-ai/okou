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
    let original = CGSize(width: visible.width * viewport.magnification, height: 448)
    let region = CGRect(origin: viewport.offset(in: visible, image: original), size: visible)
    XCTAssertEqual(region.midX / original.width, 0.7, accuracy: 0.001)
    XCTAssertEqual(region.midY / original.height, 0.5, accuracy: 0.001)
    XCTAssertEqual(original.width / visible.width, 3, accuracy: 0.001)
  }

  func testZoomContinuesFromTheSameFocalPointWhenThePagerAppears() {
    let viewport = MessageImageViewport()
    let visible = CGSize(width: 300, height: 600)
    viewport.record(
      zoom: 2, bounds: CGRect(x: 75, y: 600, width: 300, height: 600),
      image: CGSize(width: 600, height: 1_200))
    let paged = CGSize(width: 640, height: 1_280)
    let region = CGRect(origin: viewport.offset(in: visible, image: paged), size: visible)
    XCTAssertEqual(viewport.magnification, 2)
    XCTAssertEqual(region.midX / paged.width, 0.375, accuracy: 0.001)
    XCTAssertEqual(region.midY / paged.height, 0.75, accuracy: 0.001)
  }
}
