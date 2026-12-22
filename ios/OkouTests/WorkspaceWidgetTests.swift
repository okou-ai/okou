import CCStateSwiftUI
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class WorkspaceWidgetTests: XCTestCase {
  func testFirstWidgetPublishesCurrentDraftAndLastRemovalStopsUpdatesUntilReadded() async throws {
    let otherID = "40000000-0000-4000-8000-000000000009"
    let fixture = workspaceStoreFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        return threadSnapshot(title: "Plan", threadIDs: [storeThreadID, otherID])
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = fixture.workspace()
    defer { await store.close().value }
    let system = WidgetSystemFixture()
    let widgets = WorkspaceWidgets(system: system)
    defer { widgets.clear() }
    let host = UIHostingController(
      rootView: StoreProvider(store.graph) {
        WorkspaceWidgetUpdates(widgets: widgets, store: store, workspaceID: "team", name: nil)
      })
    let window = try await mountNativeHost(host)
    defer { unmount(window) }

    let started = expectation(description: "WidgetKit is still checking the initial configuration")
    let gate = HTTPResponseGate()
    system.configurations = {
      started.fulfill()
      await gate.wait()
      return ["ai.okou.controls.new-chat", "ai.okou.controls.voice"]
    }
    let startup = widgets.setPhase(.inactive)
    defer { await finishCheck(startup, releasing: gate) }
    await fulfillment(of: [started], timeout: 3)
    let activation = widgets.setPhase(.active)
    defer { await finishCheck(activation, releasing: gate) }
    await store.refresh([.threadList])
    store.selectChat(storeThreadID)
    let chat = try XCTUnwrap(store.selectedConversation)
    XCTAssertEqual(chat.thread.title, "Plan")
    XCTAssertNil(system.snapshot)

    gate.open()
    await startup?.value
    await activation?.value
    chat.draft = "Not sent"
    await store.refresh([.threadList])
    XCTAssertEqual(chat.draft, "Not sent")
    XCTAssertNil(system.snapshot)
    XCTAssertNil(widgets.publicationID)

    // Home and Lock Screen instances share the same status kind and timeline.
    system.configurations = { ["ai.okou.widgets.status", "ai.okou.widgets.status"] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    try await eventually { system.state(of: storeThreadID) == .draft }
    XCTAssertEqual(system.snapshot?.workspaceID, "team")
    XCTAssertEqual(system.state(of: otherID), .idle)
    let firstPublication = try XCTUnwrap(widgets.publicationID)

    system.configurations = { ["ai.okou.widgets.status"] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    store.selectChat(otherID)
    let other = try XCTUnwrap(store.selectedConversation)
    other.draft = "Another draft"
    try await eventually { system.state(of: otherID) == .draft }
    XCTAssertEqual(system.state(of: storeThreadID), .draft)

    // A failed check must not suppress changes for an installed widget.
    system.configurations = { throw URLError(.timedOut) }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    other.draft = ""
    try await eventually { system.state(of: otherID) == .idle }

    system.configurations = { [] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    let previous = system.snapshot
    other.draft = "Edited while no widget was configured"
    widgets.publish(snapshot("Removed"), for: firstPublication)
    XCTAssertEqual(system.snapshot, previous)

    // Re-adding a widget must publish the latest data without another edit.
    system.configurations = { ["ai.okou.widgets.status"] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    try await eventually { system.state(of: otherID) == .draft }
    widgets.publish(snapshot("Stale"), for: firstPublication)
    XCTAssertEqual(system.state(of: storeThreadID), .draft)

    // Even identical content must reach a new timeline after the last widget was removed.
    system.configurations = { [] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    let unchanged = try XCTUnwrap(system.snapshot)
    let priorUpdates = system.updates.count
    system.configurations = { ["ai.okou.widgets.status"] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    try await eventually { system.updates.dropFirst(priorUpdates).contains(unchanged) }
  }

  func testLookupFailureKeepsPublishingUntilASuccessfulCheckRulesOutWidgets() async throws {
    let system = WidgetSystemFixture()
    let widgets = WorkspaceWidgets(system: system)
    defer { widgets.clear() }
    system.configurations = { throw URLError(.timedOut) }
    await widgets.setPhase(.active)?.value
    let publication = try XCTUnwrap(widgets.publicationID)
    let initial = snapshot("First")
    widgets.publish(initial, for: publication)
    XCTAssertEqual(system.snapshot, initial)

    system.configurations = { [] }
    widgets.setPhase(.background)
    await widgets.setPhase(.active)?.value
    widgets.publish(snapshot("Updated"), for: publication)
    XCTAssertEqual(system.snapshot, initial)
    widgets.clear()
    XCTAssertNil(system.snapshot)
  }

  func testLateEmptyResultCannotStopPublishingAfterANewerActivation() async throws {
    let system = WidgetSystemFixture()
    let widgets = WorkspaceWidgets(system: system)
    defer { widgets.clear() }
    let started = expectation(description: "The first lookup is pending")
    let gate = HTTPResponseGate()
    // WidgetKit can deliver a result after the waiting task has been cancelled.
    let reply = Task { await gate.wait() }
    defer { await finishCheck(reply, releasing: gate) }
    system.configurations = {
      started.fulfill()
      await reply.value
      return []
    }
    let first = widgets.setPhase(.active)
    defer { await finishCheck(first, releasing: gate) }
    await fulfillment(of: [started], timeout: 3)
    widgets.setPhase(.background)
    system.configurations = { ["ai.okou.widgets.status"] }
    await widgets.setPhase(.active)?.value
    let current = try XCTUnwrap(widgets.publicationID)
    gate.open()
    await first?.value

    let updated = snapshot("Latest")
    widgets.publish(updated, for: current)
    XCTAssertEqual(system.snapshot, updated)
  }

  func testWorkspaceClearFencesAnOutstandingCheckAndAnAlreadyScheduledWrite() async throws {
    let system = WidgetSystemFixture()
    let old = WorkspaceWidgets(system: system)
    let current = WorkspaceWidgets(system: system)
    defer {
      old.clear()
      current.clear()
    }
    system.configurations = { ["ai.okou.widgets.status"] }
    await old.setPhase(.active)?.value
    let previous = try XCTUnwrap(old.publicationID)
    let privateChat = snapshot("Private")
    old.publish(privateChat, for: previous)
    XCTAssertEqual(system.snapshot, privateChat)

    let started = expectation(description: "The previous workspace is waiting for WidgetKit")
    let gate = HTTPResponseGate()
    system.configurations = {
      started.fulfill()
      await gate.wait()
      return ["ai.okou.widgets.status"]
    }
    old.setPhase(.background)
    let pending = old.setPhase(.active)
    defer { await finishCheck(pending, releasing: gate) }
    await fulfillment(of: [started], timeout: 3)
    old.clear()
    XCTAssertNil(system.snapshot)

    system.configurations = { ["ai.okou.widgets.status"] }
    await current.setPhase(.active)?.value
    let replacement = snapshot("Current")
    current.publish(replacement, for: try XCTUnwrap(current.publicationID))
    gate.open()
    await pending?.value
    old.publish(privateChat, for: previous)
    XCTAssertNil(old.publicationID)
    XCTAssertEqual(system.snapshot, replacement)
  }

  private func finishCheck(_ check: Task<Void, Never>?, releasing gate: HTTPResponseGate) async {
    check?.cancel()
    gate.open()
    await check?.value
  }

  private func snapshot(_ title: String) -> OkouWidgetSnapshot {
    OkouWidgetPublishing.snapshot(
      workspaceID: title,
      threads: [
        ChatThread(id: "chat", title: title, createdAt: .now, updatedAt: .now, sortAt: .now)
      ], name: nil, hasDraft: { _ in false })
  }
}

@MainActor
private final class WidgetSystemFixture: StatusWidgetSystem {
  var configurations: @MainActor () async throws -> [String] = { [] }
  private(set) var updates: [OkouWidgetSnapshot] = []
  var snapshot: OkouWidgetSnapshot? { updates.last }

  func currentKinds() async throws -> [String] { try await configurations() }
  func publish(_ snapshot: OkouWidgetSnapshot) { updates.append(snapshot) }
  func clear() { updates.removeAll() }

  func state(of id: String) -> OkouWidgetSnapshot.Chat.State? {
    snapshot?.chats.first { $0.id == id }?.state
  }
}
