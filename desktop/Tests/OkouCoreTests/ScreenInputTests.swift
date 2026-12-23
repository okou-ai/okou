import CoreGraphics
import XCTest

@testable import OkouCore
@testable import ScreenClipboard

final class ScreenInputTests: XCTestCase {
  @MainActor
  func testViewerShortcutsArriveAsNativeCommandCombinations() async throws {
    @MainActor final class Receiver {
      var events: [CGEvent] = []
      lazy var input = Input(
        bounds: CGRect(x: 0, y: 0, width: 800, height: 600), width: 800, height: 600,
        doubleClickInterval: 0.4, deliver: { [weak self] in self?.events.append($0) })

      func receive(_ data: Data) {
        // The node translates OKS2 command 2 to the helper's K command.
        guard data.count.isMultiple(of: 6) else { return XCTFail("Incomplete key packet") }
        for offset in stride(from: 0, to: data.count, by: 6) {
          XCTAssertEqual(data[offset], 2)
          let symbol = data[(offset + 2)..<(offset + 6)].reduce(0) { $0 << 8 | Int($1) }
          input.apply("K \(data[offset + 1]) \(symbol)")
        }
      }
    }

    let receiver = Receiver()
    let viewer = ComputerInput(
      format: DesktopFormat(width: 800, height: 600, codec: 1, pixelScroll: true),
      control: true, write: { await receiver.receive($0) },
      disconnected: { XCTFail("Unexpected disconnect") })
    viewer.present()
    let routing = ViewerShortcutRouting(target: .remote, sendTab: true, sendSpace: true)
    for code: UInt16 in [48, 49] {
      let shortcut = try XCTUnwrap(routing.shortcut(for: code))
      viewer.key(0xffeb, down: true)
      viewer.key(shortcut.rawValue, down: true)
      viewer.key(shortcut.rawValue, down: false)
      viewer.key(0xffeb, down: false)
    }
    await viewer.flush()
    XCTAssertEqual(
      receiver.events.map { $0.getIntegerValueField(.keyboardEventKeycode) },
      [55, 48, 48, 55, 55, 49, 49, 55])
    XCTAssertEqual(
      receiver.events.map { $0.flags.contains(.maskCommand) },
      [true, true, true, false, true, true, true, false])
    XCTAssertEqual(
      receiver.events.filter {
        $0.getIntegerValueField(.keyboardEventKeycode) != 55
      }.map(\.type), [.keyDown, .keyUp, .keyDown, .keyUp])
  }

  func testControlArrowShortcutsKeepNativeArrowFlagsOnPressAndRelease() {
    var events: [CGEvent] = []
    let input = Input(
      bounds: CGRect(x: 0, y: 0, width: 800, height: 600), width: 800, height: 600,
      doubleClickInterval: 0.4, deliver: { events.append($0) })
    let arrows: [(Int, Int64)] = [(0xff51, 123), (0xff52, 126), (0xff53, 124), (0xff54, 125)]
    let arrowFlags: CGEventFlags = [.maskControl, .maskSecondaryFn, .maskNumericPad]
    for (symbol, code) in arrows {
      events.removeAll()
      input.apply("K 1 \(0xffe3)")
      input.apply("K 1 \(symbol)")
      input.apply("K 0 \(symbol)")
      input.apply("K 0 \(0xffe3)")
      input.apply("K 1 32")
      input.apply("K 0 32")

      XCTAssertEqual(events.map { $0.getIntegerValueField(.keyboardEventKeycode) },
        [59, code, code, 59, 49, 49])
      XCTAssertEqual(events.map(\.flags), [.maskControl, arrowFlags, arrowFlags, [], [], []])
    }
  }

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
