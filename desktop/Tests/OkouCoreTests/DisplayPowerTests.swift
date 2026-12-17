import XCTest

@testable import ScreenClipboard

@MainActor
final class DisplayPowerTests: XCTestCase {
  func testSleepingDisplayAppearsAfterWakeAndStaysAwakeUntilDisconnect() async throws {
    var active = Set<UInt32>()
    let power = DisplayPower(
      asleep: { true },
      wake: {
        active.insert(1)
        return 1
      },
      preventSleep: {
        active.insert(2)
        return 2
      },
      release: { XCTAssertNotNil(active.remove($0)) })
    var queries = 0
    var captured: [Int] = []
    try await power.withAwakeDisplay(find: {
      XCTAssertEqual(active, [1, 2])
      queries += 1
      return queries == 1 ? nil : 42
    }) { display in
      XCTAssertTrue(active.contains(2))
      captured.append(display)
    }
    XCTAssertEqual(captured, [42])
    XCTAssertTrue(active.isEmpty)
  }

  func testDisplayLookupFailureReleasesBothAssertions() async throws {
    var released = Set<UInt32>()
    let power = DisplayPower(
      asleep: { true }, wake: { 1 }, preventSleep: { 2 },
      release: { released.insert($0) })
    do {
      try await power.withAwakeDisplay(find: { () -> Int? in
        throw CancellationError()
      }) { _ in
        XCTFail("No display available")
      }
      XCTFail("Lookup cancellation should propagate")
    } catch is CancellationError {
      XCTAssertEqual(released, [1, 2])
    }
  }

  func testOverlappingSessionsReleaseOnlyTheirOwnHoldOnFailure() async throws {
    var active = Set<UInt32>()
    let power = DisplayPower(
      asleep: { false },
      wake: {
        XCTFail("Already awake")
        return nil
      },
      preventSleep: {
        let id = UInt32(active.count + 1)
        active.insert(id)
        return id
      },
      release: { XCTAssertNotNil(active.remove($0)) })
    try await power.withAwakeDisplay(find: { 42 }) { _ in
      do {
        try await power.withAwakeDisplay(find: { 42 }) { _ in
          XCTAssertEqual(active, [1, 2])
          throw CancellationError()
        }
        XCTFail("Capture cancellation should propagate")
      } catch is CancellationError {
        XCTAssertEqual(active, [1])
      }
    }
    XCTAssertTrue(active.isEmpty)
  }
}
