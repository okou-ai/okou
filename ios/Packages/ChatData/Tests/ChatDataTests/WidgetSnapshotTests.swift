import Foundation
import XCTest

@testable import ChatData

@MainActor
final class WidgetSnapshotTests: XCTestCase {
  func testWidgetKeepsThePublicationTimeWhenReopeningTheSameChats() throws {
    let directory = CacheTestDirectory(owner: self).url
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let store = OkouWidgetSnapshotStore(directory: directory)
    let legacy = """
      {
        "workspaceID": "home",
        "greetings": {"morning":"Morning","day":"Day","evening":"Evening","night":"Night"},
        "chats": [{"id":"report","title":"Report","state":"finished","isPinned":false,"activityAt":0}]
      }
      """
    try Data(legacy.utf8).write(to: directory.appendingPathComponent("okou-widget-snapshot.json"))
    let original = try XCTUnwrap(store.read())
    XCTAssertNil(original.publishedAt)
    XCTAssertEqual(original.chats.map(\.title), ["Report"])

    let before = Date.now
    try store.write(original)
    let after = Date.now
    let published = try XCTUnwrap(OkouWidgetSnapshotStore(directory: directory).read())
    let timestamp = try XCTUnwrap(published.publishedAt)
    XCTAssertGreaterThanOrEqual(timestamp, before)
    XCTAssertLessThanOrEqual(timestamp, after)
    XCTAssertEqual(published.chats, original.chats)
    XCTAssertEqual(try store.read()?.publishedAt, timestamp)
  }
}
