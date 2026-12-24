import Foundation
import XCTest

@testable import OkouCore

private final class InventoryServer: @unchecked Sendable {
  struct State {
    var devices: [RemoteDeviceDirectory.DevicesElement] = []
    var directories = 0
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
    if path == "/api/remote-devices/directory" {
      server.update { $0.directories += 1 }
      reply(RemoteDeviceDirectory(devices: state.devices))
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

  private func device(_ name: String, shared: Bool = false) -> RemoteDeviceDirectory.DevicesElement
  {
    let id = UUID().uuidString.lowercased()
    return .init(
      id: id, displayName: name, accessAllowed: false, accessExpiresAt: nil,
      connections: [.init(id: id, kind: .desktop, displayName: name, lastSeenAt: nil)],
      sharedWithMe: shared)
  }

  private func client() -> ComputerClient {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [InventoryAPI.self]
    return ComputerClient(
      api: APIClient(
        baseURL: URL(string: "https://inventory.test")!, version: "1",
        session: URLSession(configuration: config)),
      version: "1", helper: URL(fileURLWithPath: "/unused"), token: { _ in "test" },
      reverify: { XCTFail("Unexpected verification prompt") })
  }

  private func waitFor(_ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now.advanced(by: .seconds(4))
    while !condition() {
      guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
      try await Task.sleep(for: .milliseconds(10))
    }
  }

  func testSearchAndStatusFiltersReadOnlyNeededHostsAndReuseFreshResults() async throws {
    let local = device("This Mac")
    let selected = device("Studio")
    let row = device("Main office")
    let distant = device("Back office")
    let hidden = device("Home")
    let shared = device("Shared office", shared: true)
    server.update { $0 = .init(devices: [local, selected, row, distant, hidden, shared]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.display(query: "", filter: .all, rows: [row.id, shared.id])
    list.start(client(), excluding: local.id)
    try await waitFor { !list.loading }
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
    let selected = device("Studio")
    let match = device("Office")
    let other = device("Home")
    let shared = device("Shared office", shared: true)
    server.update { $0 = .init(devices: [selected, match, other, shared]) }
    let list = ComputerInventory()
    defer { list.stop() }
    list.display(query: "office", filter: .shared, rows: [shared.id])
    list.start(client(), excluding: nil)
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
    list.start(client, excluding: nil)
    try await waitFor { self.checks.count >= 4 }
    list.stop()
    list.reload()
    list.display(query: "Mac 18", filter: .all, rows: [devices[17].id])
    try await waitFor { server.snapshot.cancelled.isSuperset(of: self.checks) }
    XCTAssertEqual(checks.count, 4)
    XCTAssertTrue(list.presence.isEmpty)

    server.update { $0.holdChecks = false }
    list.start(client, excluding: nil)
    try await waitFor { !list.loading }
    XCTAssertEqual(directories, 2)
    XCTAssertEqual(list.selection, devices[0].id)
    XCTAssertEqual(checks.dropFirst(4).sorted(), [devices[0].id, devices[17].id].sorted())
    XCTAssertEqual(list.presence[devices[0].id]?.status, .online)
    XCTAssertEqual(list.presence[devices[17].id]?.status, .online)
  }
}
