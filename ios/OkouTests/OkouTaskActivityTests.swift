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

  /// The API pushes this shape (`ios-live-activities.service.ts`): Swift reference-date seconds,
  /// with an item's absent emoji, end and detail left out.
  func testDecodesTheContentStateTheAPIPushes() throws {
    let json = """
      {"items":[{"id":"thread-1","title":"Summarize the Q4 pipeline","emoji":"📊","state":"working",\
      "startedAt":786000000,"detail":"Pulling open opportunities"},{"id":"thread-2",\
      "title":"Draft the launch brief","state":"finished","startedAt":786000100.5,\
      "endedAt":786000200}],"needsYou":0,"working":1,"queued":0,"ended":1,"updatedAt":786000300}
      """
    let state = try JSONDecoder().decode(
      OkouTaskActivityAttributes.ContentState.self, from: Data(json.utf8))

    XCTAssertEqual(state.items.map(\.state), [.working, .finished])
    XCTAssertEqual(state.items.first?.emoji, "📊")
    XCTAssertEqual(state.items.first?.startedAt, Date(timeIntervalSinceReferenceDate: 786_000_000))
    XCTAssertNil(state.items.last?.emoji)
    XCTAssertNil(state.items.last?.detail)
    XCTAssertEqual(state.items.last?.endedAt, Date(timeIntervalSinceReferenceDate: 786_000_200))
    XCTAssertEqual(state.total, 2)
    XCTAssertEqual(state.updatedAt, Date(timeIntervalSinceReferenceDate: 786_000_300))
  }
}
