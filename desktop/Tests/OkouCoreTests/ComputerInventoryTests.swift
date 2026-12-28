import Foundation
import XCTest

@testable import OkouCore

private final class InventoryServer: @unchecked Sendable {
  struct State {
    var devices: [RemoteDeviceDirectory.DevicesElement] = []
    var directories = 0
    var holdDirectory = false
    var resumeDirectory: (() -> Void)?
    var checks: [String] = []
    var holdChecks = false
    var cancelled: Set<String> = []
  }

  private let lock = NSLock()
  private var state = State()
  var snapshot: State { lock.withLock { state } }

  func update(_ change: (inout State) -> Void) {
    lock.withLock { change(&state) }
  }
}

private let server = InventoryServer()

private final class InventoryAPI: URLProtocol {
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func stopLoading() {
    server.update { $0.cancelled.insert(request.url!.lastPathComponent) }
  }

  override func startLoading() {
    guard let path = request.url?.path else { return XCTFail("Missing URL") }
    XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer test")
    let state = server.snapshot
    if request.httpMethod == "GET", path == "/api/remote-devices/directory" {
      server.update { $0.directories += 1 }
      let directory = RemoteDeviceDirectory(devices: state.devices)
      if state.holdDirectory {
        server.update { $0.resumeDirectory = { self.reply(directory) } }
      } else {
        reply(directory)
      }
    } else if let device = state.devices.first(where: { path == "/api/computer-use/hosts/\($0.id)" }
    ) {
      server.update { $0.checks.append(device.id) }
      if !state.holdChecks {
        reply(ComputerPresence(id: device.id, osVersion: "macOS", status: .online, lastSeenAt: ""))
      }
    } else {
      XCTFail("Unexpected request for \(path)")
    }
  }

  func reply(_ body: some Encodable) {
    let response = HTTPURLResponse(
      url: request.url!, statusCode: 200, httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "application/json"])!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: try! JSONEncoder().encode(body))
    client?.urlProtocolDidFinishLoading(self)
  }
}

@MainActor
final class ComputerInventoryTests: XCTestCase {
  private var checks: [String] { server.snapshot.checks }
  private var directories: Int { server.snapshot.directories }

  private func device(_ name: String, shared: Bool = false, accessed: String? = nil)
    -> RemoteDeviceDirectory.DevicesElement
  {
    let id = UUID().uuidString.lowercased()
    return .init(
      id: id, displayName: name, accessAllowed: false, accessExpiresAt: nil,
      connections: [.init(id: id, kind: .desktop, displayName: name, lastSeenAt: nil)],
      sharedWithMe: shared, lastAccessedAt: accessed)
  }

  private func client() -> ComputerClient {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [InventoryAPI.self]
    return ComputerClient(
      api: APIClient(
        baseURL: URL(string: "https://inventory.test")!, version: "1",
        session: URLSession(configuration: config)),
      version: "1", helper: URL(fileURLWithPath: "/unused"), token: { _ in "test" },
      reverify: { XCTFail("Unexpected verification prompt") },
      onAccess: { _ in XCTFail("Directory reads must not count as access") })
  }

  private func waitFor(_ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now.advanced(by: .seconds(4))
    while !condition() {
      guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
      try await Task.sleep(for: .milliseconds(10))
    }
  }

  func testEachGroupShowsRecentAccessThenNaturalNamesAndStableIDs() async throws {
    let older = "2026-12-23T12:00:00.123Z"
    let newer = "2026-12-23T12:00:00.456Z"
    let twins = [device("Studio"), device("Studio")].sorted { $0.id < $1.id }
    let latest = device("Office", accessed: newer)
    let devices = [
      device("Mac 10"), twins[1], device("Shared 10", shared: true, accessed: older),
      device("Mac 2"), device("Home", accessed: older), twins[0], latest,
      device("Shared 1", shared: true), device("Shared 2", shared: true, accessed: older),
      device("Shared 3", shared: true, accessed: "2026-12-24T00:00:00Z"),
    ]
    server.update { $0 = .init(devices: devices) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.start(client(), localHost: nil)
    try await waitFor { !list.loading }
    XCTAssertEqual(list.selection, latest.id)
    let owned = list.computers.filter { !$0.shared }
    XCTAssertEqual(owned.map(\.name), ["Office", "Home", "Mac 2", "Mac 10", "Studio", "Studio"])
    XCTAssertEqual(owned.suffix(2).map(\.id), twins.map(\.id))
    let results = ComputerDirectory(list.computers, presence: list.presence, query: "shared")
    XCTAssertEqual(
      results.matching(.shared).map(\.name), ["Shared 3", "Shared 2", "Shared 10", "Shared 1"])
  }

  func testGrantsOutliveAnOlderReadAndReconcileWithoutChangingSelection() async throws {
    let first = device("First", accessed: "2026-12-24T12:00:00.000Z")
    let second = device("Second")
    let third = device("Third")
    let shared = device("Shared", shared: true)
    let other = device("Other", shared: true)
    server.update { $0 = .init(devices: [first, second, third, other, shared]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.start(client(), localHost: nil)
    try await waitFor { !list.loading }
    list.selection = second.id
    try await waitFor { !list.loading }
    XCTAssertEqual(list.computers.first?.id, first.id)
    list.recordAccess(to: second.id)
    XCTAssertEqual(list.computers.first?.id, second.id)
    XCTAssertEqual(directories, 1)

    server.update { $0.holdDirectory = true }
    list.reload()
    try await waitFor { server.snapshot.resumeDirectory != nil }
    list.recordAccess(to: third.id)
    list.recordAccess(to: shared.id)
    XCTAssertEqual(list.computers.map(\.id), [third.id, second.id, first.id, shared.id, other.id])
    let resume = try XCTUnwrap(server.snapshot.resumeDirectory)
    server.update {
      $0.holdDirectory = false
      $0.resumeDirectory = nil
    }
    resume()
    try await waitFor { !list.loading }
    XCTAssertEqual(list.computers.map(\.id), [third.id, first.id, second.id, shared.id, other.id])
    XCTAssertEqual(list.selection, second.id)

    list.reload()
    try await waitFor { !list.loading }
    XCTAssertEqual(list.computers.map(\.id), [first.id, second.id, third.id, other.id, shared.id])
    XCTAssertEqual(list.selection, second.id)
    XCTAssertEqual(checks, [first.id, second.id])
  }

  func testDesktopQualityFollowsEachComputerUntilTheWorkspaceIsReset() async throws {
    let first = device("Studio")
    let second = device("Studio")
    server.update { $0 = .init(devices: [first, second]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.start(client(), localHost: nil)
    try await waitFor { !list.loading }
    let office = try XCTUnwrap(list.computers.first { $0.id == first.id })
    let home = try XCTUnwrap(list.computers.first { $0.id == second.id })
    list.rememberDesktopQuality(.ultraHD, for: office)
    XCTAssertEqual(list.desktopQuality(for: home), .fullHD)
    list.rememberDesktopQuality(.quadHD, for: home)

    list.stop()
    list.start(client(), localHost: nil)
    try await waitFor { !list.loading }
    let reopened = try XCTUnwrap(list.computers.first { $0.id == first.id })
    XCTAssertEqual(list.desktopQuality(for: reopened), .ultraHD)
    XCTAssertEqual(list.desktopQuality(for: home), .quadHD)
    list.rememberDesktopQuality(.fullHD, for: reopened)
    XCTAssertEqual(list.desktopQuality(for: office), .fullHD)
    XCTAssertEqual(ComputerInventory().desktopQuality(for: home), .fullHD)
  }

  func testSearchAndStatusFiltersReadOnlyNeededHostsAndReuseFreshResults() async throws {
    let local = device("This Mac")
    let selected = device("Studio", accessed: "2026-12-23T12:00:00.000Z")
    let row = device("Main office")
    let distant = device("Back office")
    let hidden = device("Home")
    let shared = device("Shared office", shared: true)
    server.update { $0 = .init(devices: [local, selected, row, distant, hidden, shared]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.display(query: "", filter: .all, rows: [row.id, shared.id])
    list.start(client(), localHost: local.id)
    try await waitFor { !list.loading }
    XCTAssertTrue(list.computers.contains { $0.connection.id == local.id })
    XCTAssertEqual(list.selection, selected.id)
    XCTAssertEqual(checks.sorted(), [selected.id, row.id].sorted())

    let firstChecks = checks
    list.display(query: "office", filter: .online, rows: [row.id])
    try await waitFor { !list.loading }
    XCTAssertEqual(checks, firstChecks + [distant.id])
    XCTAssertEqual(list.selection, selected.id)
    XCTAssertEqual(directories, 1)

    server.update { $0.devices = [local, hidden, shared] }
    list.display(query: "", filter: .all, rows: [])
    list.reload()
    try await waitFor { !list.loading }
    XCTAssertEqual(directories, 2)
    XCTAssertEqual(list.selection, hidden.id)
    XCTAssertEqual(list.presence.keys.sorted(), [hidden.id])
    XCTAssertEqual(checks.count, 4)
  }

  func testHiddenSelectionStaysLiveAndSharedFilterSkipsUnrelatedComputers() async throws {
    let selected = device("Studio", accessed: "2026-12-23T12:00:00.000Z")
    let match = device("Office")
    let other = device("Home")
    let shared = device("Shared office", shared: true)
    server.update { $0 = .init(devices: [selected, match, other, shared]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.display(query: "office", filter: .shared, rows: [shared.id])
    list.start(client(), localHost: nil)
    try await waitFor { !list.loading }
    XCTAssertEqual(checks, [selected.id])
    XCTAssertEqual(list.selection, selected.id)
    list.display(query: "office", filter: .offline, rows: [])
    try await waitFor { !list.loading }
    XCTAssertEqual(checks, [selected.id, match.id])
    XCTAssertEqual(list.selection, selected.id)
    XCTAssertEqual(directories, 1)
  }

  func testHidingCancelsInflightWorkAndReopeningChecksSelectionAndSearchRows() async throws {
    let devices = (1...18).map { device("Mac \($0)") }
    let client = client()
    let list = ComputerInventory()
    defer { list.stop() }
    server.update { $0 = .init(devices: devices, holdChecks: true) }
    list.display(query: "", filter: .online, rows: [])
    list.start(client, localHost: nil)
    try await waitFor { self.checks.count >= 4 }
    list.stop()
    list.reload()
    list.display(query: "Mac 18", filter: .all, rows: [devices[17].id])
    try await waitFor { server.snapshot.cancelled.isSuperset(of: self.checks) }
    XCTAssertEqual(checks.count, 4)
    XCTAssertTrue(list.presence.isEmpty)

    server.update { $0.holdChecks = false }
    list.start(client, localHost: nil)
    try await waitFor { !list.loading }
    XCTAssertEqual(directories, 2)
    XCTAssertEqual(list.selection, devices[0].id)
    XCTAssertEqual(checks.dropFirst(4).sorted(), [devices[0].id, devices[17].id].sorted())
    XCTAssertEqual(list.presence[devices[0].id]?.status, .online)
    XCTAssertEqual(list.presence[devices[17].id]?.status, .online)
  }
}
