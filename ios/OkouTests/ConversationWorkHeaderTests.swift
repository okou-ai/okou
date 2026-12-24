import Foundation
import XCTest

@testable import Okou

@MainActor
final class ConversationWorkHeaderTests: XCTestCase {
  func testDurationMatchesExpectedFormattingAcrossBucketsAndBoundaries() {
    let start = Date(timeIntervalSinceReferenceDate: 10_000)
    let intervals: [TimeInterval] = [
      -10, 0, 0.4, 1, 15, 59.4, 59.6, 60, 90, 125, 3_569, 3_570, 3_600, 3_660, 3_900, 7_380
    ]

    for interval in intervals {
      let end = start.addingTimeInterval(interval)
      XCTAssertEqual(
        ConversationWorkHeader.duration(from: start, until: end),
        referenceDuration(from: start, until: end),
        "interval=\(interval)")
    }
  }

  func testReusableFormattersStayConsistentAcrossAlternatingBuckets() {
    let start = Date(timeIntervalSinceReferenceDate: 20_000)
    let sequence: [TimeInterval] = [12, 3_900, 180, 5, 7_260, 59.6, 45, 3_600]

    for interval in sequence {
      let end = start.addingTimeInterval(interval)
      let actual = ConversationWorkHeader.duration(from: start, until: end)
      XCTAssertFalse(actual.isEmpty)
      XCTAssertEqual(actual, referenceDuration(from: start, until: end), "interval=\(interval)")
    }
  }

  private func referenceDuration(from startTime: Date, until date: Date) -> String {
    let seconds = max(1, date.timeIntervalSince(startTime).rounded())
    let formatter = DateComponentsFormatter()
    formatter.unitsStyle = .short
    formatter.allowedUnits =
      seconds < 60 ? [.second] : (seconds < 3600 ? [.minute] : [.hour, .minute])
    formatter.maximumUnitCount = 2
    return formatter.string(from: seconds < 60 ? seconds : (seconds / 60).rounded() * 60)
      ?? "\(Int(seconds)) sec"
  }
}
