import CoreGraphics
import XCTest

@testable import ScreenClipboard

final class ScreenInputTests: XCTestCase {
  func testRepeatedPointerClicksSetAppKitClickCountOnBothEdges() {
    var events: [CGEvent] = []
    let input = Input(
      bounds: CGRect(x: 0, y: 0, width: 800, height: 600), width: 1600, height: 1200,
      doubleClickInterval: 0.4, deliver: { events.append($0) })

    func click(_ x: Int, at time: TimeInterval) {
      input.apply("P 0 \(x) 200", at: time)
      input.apply("P 1 \(x) 200", at: time)
      input.apply("P 0 \(x) 200", at: time)
    }
    click(100, at: 1)
    click(100, at: 1.2)
    let pair = events.filter { $0.type != .mouseMoved }
    XCTAssertEqual(pair.map(\.type), [.leftMouseDown, .leftMouseUp, .leftMouseDown, .leftMouseUp])
    XCTAssertEqual(pair.map { $0.getIntegerValueField(.mouseEventClickState) }, [1, 1, 2, 2])

    events.removeAll()
    click(100, at: 2)
    click(100, at: 2.6)
    click(200, at: 2.7)
    input.apply("W 200 200 0 12", at: 2.8)
    click(200, at: 2.9)
    input.release()
    click(200, at: 3)
    let downs = events.filter { $0.type == .leftMouseDown }
    XCTAssertEqual(downs.map { $0.getIntegerValueField(.mouseEventClickState) }, [1, 1, 1, 1, 1])
  }
}
