import Foundation
import XCTest

@testable import Okou

final class OkouTaskActivityTests: XCTestCase {
  private typealias Item = OkouTaskActivityAttributes.Item

  private func item(_ id: String, _ state: Item.State) -> Item {
    Item(
      id: id, title: id, emoji: nil, state: state, startedAt: Date(timeIntervalSince1970: 0),
      endedAt: nil, detail: nil)
  }

  func testContentLeadsWithTheUrgentTasksAndCountsEveryTask() {
    let state = OkouTaskActivityAttributes.ContentState(
      tasks: [
        item("stopped", .stopped), item("finished", .finished), item("queued", .queued),
        item("first working", .working), item("failed", .failed), item("waiting", .needsYou),
        item("second working", .working)
      ],
      updatedAt: Date(timeIntervalSince1970: 60))

    XCTAssertEqual(state.items.map(\.id), ["waiting", "first working", "second working"])
    XCTAssertEqual(state.lead?.id, "waiting")
    XCTAssertEqual(state.needsYou, 1)
    XCTAssertEqual(state.working, 2)
    XCTAssertEqual(state.queued, 1)
    XCTAssertEqual(state.ended, 3)
    XCTAssertEqual(state.total, 7)
  }

  func testQueuedTasksLeadEndedOnes() {
    let state = OkouTaskActivityAttributes.ContentState(
      tasks: [item("stopped", .stopped), item("finished", .finished), item("queued", .queued)],
      updatedAt: Date(timeIntervalSince1970: 60))

    XCTAssertEqual(state.items.map(\.id), ["queued", "finished", "stopped"])
  }

  func testContentRoundTripsThroughThePushPayloadShape() throws {
    let state = OkouTaskActivityAttributes.ContentState(
      tasks: [item("waiting", .needsYou)], updatedAt: Date(timeIntervalSince1970: 60))
    let data = try JSONEncoder().encode(state)
    let object = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])

    XCTAssertEqual(
      Set(object.keys), ["items", "needsYou", "working", "queued", "ended", "updatedAt"])
    XCTAssertEqual(
      try JSONDecoder().decode(OkouTaskActivityAttributes.ContentState.self, from: data), state)
  }
}
