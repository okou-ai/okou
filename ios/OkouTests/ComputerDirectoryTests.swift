import CCState
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComputerDirectoryTests: XCTestCase {
  func testEighteenComputersCanAuthorizeWhileOneHostAndTheAllowanceArePending() async throws {
    let slow = HTTPResponseGate()
    let allowance = HTTPResponseGate()
    let held = expectation(description: "Both unrelated reads are in flight")
    held.expectedFulfillmentCount = 2
    let authorized = expectation(description: "Every other host can open")
    authorized.expectedFulfillmentCount = 18
    let checks = Mutex<[String]>([])
    let connections = Mutex<[String]>([])
    let streamID = UUID()
    let fixture = ChatHTTPFixture.api { request in
      let url = try XCTUnwrap(request.url)
      switch url.path {
      case "/api/org":
        held.fulfill()
        await allowance.wait()
        return ChatHTTPResponse(body: #"{"computerLimit":20}"#)
      case "/api/remote-devices/directory":
        return computers(19)
      case "/api/node-tunnel/v3/connect":
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(url.query, "service=control")
        let body = try XCTUnwrap(
          JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
        let id = try XCTUnwrap(body["connectionId"] as? String)
        connections.withLock { $0.append(id) }
        authorized.fulfill()
        return ChatHTTPResponse(body: #"{"ticket":"control"}"#)
      case "/api/node-tunnel/v3/authorize-stream":
        XCTAssertEqual(request.httpMethod, "POST")
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body["connectionId"], host(19))
        XCTAssertEqual(body["sessionId"], streamID.uuidString.lowercased())
        XCTAssertEqual(body["operation"], "terminal")
        return ChatHTTPResponse(body: #"{"ticket":"terminal"}"#)
      default:
        guard url.path.hasPrefix("/api/computer-use/hosts/") else {
          throw URLError(.unsupportedURL)
        }
        checks.withLock { $0.append(url.lastPathComponent) }
        if url.lastPathComponent == host(1) {
          held.fulfill()
          await slow.wait()
        }
        return onlineComputer
      }
    }
    let graph = CCState.Store()
    let resources = makeResources(fixture, graph: graph)
    let limit = try graph.get(resources.computerLimit)
    let work = Task { @MainActor in
      let list = try await graph.get(resources.computers).value
      XCTAssertEqual(list.mine.map(\.computer.device.displayName), (1...19).map { "Mac \($0)" })
      for entry in list.mine { _ = try graph.get(entry.value) }
      for entry in list.mine.dropFirst() {
        let connection = try XCTUnwrap(entry.computer.connection)
        let computer = try await resources.readyComputer(
          id: entry.id, connectionID: connection.id, mode: .desktop)
        let session = try XCTUnwrap(computer.session(.desktop))
        _ = try await resources.authorize(session, request: .connect)
      }
      let last = try XCTUnwrap(list.mine.last)
      let target = try await graph.get(last.value).value
      let terminal = try XCTUnwrap(target.session(.terminal))
      return try await resources.authorize(terminal, request: .stream(sessionID: streamID))
    }
    await fulfillment(of: [held, authorized], timeout: 5)
    slow.open()
    allowance.open()
    let grant = try await work.value
    XCTAssertEqual(grant, Data(#"{"ticket":"terminal"}"#.utf8))
    let count = try await limit.value
    XCTAssertEqual(count, 20)
    XCTAssertEqual(connections.withLock { $0 }, (2...19).map(host))
    XCTAssertEqual(checks.withLock { $0.sorted() }, (1...19).map(host))
  }

  func testSharedComputerOrderTracksGrantsUntilRefresh() async throws {
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/remote-devices/directory":
        let rows = [11, 2, 3, 4].map { index in
          let access =
            index == 3 || index == 4
            ? #","lastAccessedAt":"2026-12-2\#(index)T12:00:00.000Z""# : ""
          return """
            {"id":"\(host(index))","displayName":"dev-\(index)","sharedWithMe":true,
            "serviceSessions":true,"supportsTunnelV3":true\(access),
            "connections":[{"id":"\(host(index))","kind":"standalone",
            "displayName":"dev-\(index)","supportsTerminal":true}]}
            """
        }
        return ChatHTTPResponse(body: #"{"devices":[\#(rows.joined(separator: ","))]}"#)
      case "/api/node-tunnel/v3/authorize-stream":
        return ChatHTTPResponse(body: #"{"ticket":"terminal"}"#)
      default:
        throw URLError(.unsupportedURL)
      }
    }
    let graph = CCState.Store()
    let resources = makeResources(fixture, graph: graph)
    func names(_ list: ComputerDirectoryRead) throws -> [String] {
      list.ordered(list.shared, recent: try graph.get(resources.recentAccess))
        .map(\.computer.device.displayName)
    }
    let list = try await graph.get(resources.computers).value
    XCTAssertEqual(try names(list), ["dev-4", "dev-3", "dev-2", "dev-11"])
    let target = try XCTUnwrap(list.shared.first { $0.computer.device.displayName == "dev-2" })
    let session = try XCTUnwrap(target.computer.session(.terminal))
    _ = try await resources.authorize(session, request: .stream(sessionID: UUID()))
    XCTAssertEqual(try names(list), ["dev-2", "dev-4", "dev-3", "dev-11"])
    await resources.reload()
    XCTAssertEqual(try names(list), ["dev-2", "dev-4", "dev-3", "dev-11"])
    let refreshed = try await graph.get(resources.computers).value
    XCTAssertEqual(try names(refreshed), ["dev-4", "dev-3", "dev-2", "dev-11"])
  }

  func testPriorityTakesNextSlotAndReusesTheExistingCheck() async throws {
    let gates = (1...6).map { _ in HTTPResponseGate() }
    defer { for gate in gates { gate.open() } }
    let running = expectation(description: "The first four checks hold the slots")
    running.expectedFulfillmentCount = 4
    let next = expectation(description: "One more check started")
    let order = Mutex<[Int]>([])
    let fixture = ChatHTTPFixture.api { request in
      let url = try XCTUnwrap(request.url)
      if url.path == "/api/remote-devices/directory" { return computers(6) }
      guard url.path.hasPrefix("/api/computer-use/hosts/"),
        let index = (1...6).first(where: { host($0) == url.lastPathComponent })
      else { throw URLError(.unsupportedURL) }
      let count = order.withLock {
        $0.append(index)
        return $0.count
      }
      if count <= 4 { running.fulfill() }
      if count == 5 { next.fulfill() }
      await gates[index - 1].wait()
      return onlineComputer
    }
    let graph = CCState.Store()
    let resources = makeResources(fixture, graph: graph)
    let list = try await graph.get(resources.computers).value
    let reads = try list.mine.map { try graph.get($0.value) }
    await fulfillment(of: [running], timeout: 3)
    XCTAssertEqual(order.withLock { $0.sorted() }, [1, 2, 3, 4])
    let target = try XCTUnwrap(list.mine.last)
    target.prioritize()
    gates[0].open()
    await fulfillment(of: [next], timeout: 3)
    XCTAssertEqual(order.withLock { $0.last }, 6)
    for gate in gates { gate.open() }
    let connection = try XCTUnwrap(target.computer.connection)
    let selected = try await resources.readyComputer(
      id: target.id, connectionID: connection.id, mode: .terminal)
    XCTAssertTrue(selected.canOpenTerminal)
    for read in reads { _ = try await read.value }
    XCTAssertEqual(order.withLock { $0.sorted() }, Array(1...6))
  }

  func testRetryOnlyChecksTheFailedComputerAndRemovalInvalidatesItsSession() async throws {
    let attempts = Mutex(0)
    let removed = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      let path = try XCTUnwrap(request.url?.path)
      switch path {
      case "/api/remote-devices/directory":
        return removed.withLock { $0 } ? ChatHTTPResponse(body: #"{"devices":[]}"#) : computers(1)
      case "/api/computer-use/hosts/\(host(1))":
        let first = attempts.withLock {
          $0 += 1
          return $0 == 1
        }
        if first {
          return ChatHTTPResponse(
            status: 403, body: #"{"error":{"code":"FORBIDDEN","message":"Access denied"}}"#)
        }
        return onlineComputer
      default:
        throw URLError(.unsupportedURL)
      }
    }
    let graph = CCState.Store()
    let resources = makeResources(fixture, graph: graph)
    let list = try await graph.get(resources.computers).value
    let entry = try XCTUnwrap(list.mine.first)
    let connection = try XCTUnwrap(entry.computer.connection)
    do {
      _ = try await resources.readyComputer(
        id: entry.id, connectionID: connection.id, mode: .desktop)
      XCTFail("An unavailable status cannot authorize a desktop")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 403)
    }
    resources.retry(entry)
    let online = try await graph.get(entry.value).value
    let session = try XCTUnwrap(online.session(.desktop))
    removed.withLock { $0 = true }
    await resources.reload()
    do {
      _ = try await resources.authorize(session, request: .connect)
      XCTFail("A removed computer cannot reuse a cached session")
    } catch is CancellationError {}
    XCTAssertEqual(attempts.withLock { $0 }, 2)
  }

  func testCancelledSelectionLeavesTheRowCheckRunningWithoutStartingASecondRead() async throws {
    let gate = HTTPResponseGate()
    let began = expectation(description: "The selected computer is checking")
    let checks = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      let path = try XCTUnwrap(request.url?.path)
      if path == "/api/remote-devices/directory" { return computers(1) }
      guard path == "/api/computer-use/hosts/\(host(1))" else { throw URLError(.unsupportedURL) }
      checks.withLock { $0 += 1 }
      began.fulfill()
      await gate.wait()
      return onlineComputer
    }
    let graph = CCState.Store()
    let resources = makeResources(fixture, graph: graph)
    let list = try await graph.get(resources.computers).value
    let entry = try XCTUnwrap(list.mine.first)
    let connection = try XCTUnwrap(entry.computer.connection)
    let choice = Task {
      try await resources.readyComputer(id: entry.id, connectionID: connection.id, mode: .desktop)
    }
    await fulfillment(of: [began], timeout: 3)
    choice.cancel()
    gate.open()
    do {
      _ = try await choice.value
      XCTFail("A late online result must not open a cancelled selection")
    } catch is CancellationError {}
    let row = try await graph.get(entry.value).value
    XCTAssertTrue(row.canOpenDesktop)
    XCTAssertEqual(checks.withLock { $0 }, 1)
  }

  private func makeResources(_ fixture: ChatHTTPFixture, graph: CCState.Store)
    -> RemoteDeviceResources
  {
    let tasks = LifecycleTasks()
    let resources = RemoteDeviceResources(
      client: fixture.client, graph: graph, lifetime: CCState.State(true), lifecycleTasks: tasks,
      sleep: { _ in throw CancellationError() })
    addTeardownBlock { @MainActor in
      resources.close()
      await tasks.close().value
      withExtendedLifetime(fixture) {}
    }
    return resources
  }
}

private func host(_ index: Int) -> String {
  String(format: "19400000-0000-4000-8000-%012d", index)
}

private func computers(_ count: Int) -> ChatHTTPResponse {
  let devices = (1...count).map { index in
    """
    {"id":"\(String(format: "19300000-0000-4000-8000-%012d", index))","displayName":"Mac \(index)",
    "supportsTunnelV3":true,"serviceSessions":true,
    "connections":[{"id":"\(host(index))","displayName":"Mac \(index)","kind":"desktop",
    "supportsRemoteDesktop":true,"supportsTerminal":true}]}
    """
  }
  return ChatHTTPResponse(body: #"{"devices":[\#(devices.joined(separator: ","))]}"#)
}

private let onlineComputer = ChatHTTPResponse(
  body: """
    {"status":"online","appVersion":"1.0","osVersion":"macOS",
    "permissions":{"screenRecording":true,"accessibility":true}}
    """)
