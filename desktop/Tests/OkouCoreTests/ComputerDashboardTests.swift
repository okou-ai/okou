import AppKit
import SwiftUI
import XCTest

@testable import ComputerDashboardUI
@testable import OkouCore

private let connectionId = "50000000-0000-0000-0000-000000000001"
private let head = "HTTP/1.0 200 OK\r\nContent-Type: text/event-stream\r\n\r\n"
private let sample = """
  {"os":"macOS","host":"工作室","cores":8,"load":2.3,"cpuIdle":75.0,"memoryTotal":1024,\
  "memoryAvailable":256,"diskAvailable":null,"diskTotal":null,"tx":1.0,"rx":2.0,"future":true}
  """

private final class DashboardAPI: URLProtocol, @unchecked Sendable {
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func stopLoading() {}

  override func startLoading() {
    guard let url = request.url else { return XCTFail("Missing URL") }
    let json: String
    let status: Int
    let requiresVerification = url.host == "verify.test"
    let viewer = requiresVerification || url.host == "viewer.test" || url.host == "revoked.test"
    switch (request.httpMethod, url.path) {
    case ("GET", "/api/org/reverification") where viewer:
      XCTAssertNil(url.query)
      status = 200
      json = #"{"enabled":true,"required":\#(requiresVerification)}"#
    case ("POST", "/api/node-tunnel/v3/connect"), ("POST", "/api/node-tunnel/v3/authorize-stream"):
      XCTAssertEqual(
        request.value(forHTTPHeaderField: "Authorization"),
        requiresVerification ? "Bearer fresh" : "Bearer test")
      var data = request.httpBody ?? Data()
      if let input = request.httpBodyStream {
        input.open()
        defer { input.close() }
        var bytes = [UInt8](repeating: 0, count: 1024)
        while input.hasBytesAvailable {
          let read = input.read(&bytes, maxLength: bytes.count)
          guard read > 0 else { break }
          data.append(contentsOf: bytes.prefix(read))
        }
      }
      let body = try? JSONDecoder().decode(JSONValue.self, from: data)
      XCTAssertEqual(body?["connectionId"].string, connectionId)
      if url.path == ApiRoutes.nodeV3AuthorizeStream.path {
        XCTAssertNil(url.query)
        XCTAssertEqual(body?["sessionId"].string, "40000000-0000-0000-0000-000000000002")
        let operation = try? XCTUnwrap(body?["operation"].string)
        if url.host == "revoked.test" {
          XCTAssertEqual(operation, "terminal")
          status = 403
          json = #"{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Access denied"}}"#
          break
        }
        XCTAssertEqual(url.host, "viewer.test")
        status = 200
        json = """
          {"id":"30000000-0000-0000-0000-000000000003","ticket":"\(operation ?? "")-grant"}
          """
        break
      }
      XCTAssertEqual(url.query, "service=control")
      XCTAssertEqual(body?["services"], .strings(viewer ? ["svc:meta"] : ["svc:resources"]))
      if url.host == "denied.test" {
        status = 403
        json = #"{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Access denied"}}"#
      } else {
        status = 200
        json = """
          {"service":"control","ticket":"monitor","target":{"nodeId":"\(connectionId)","endpointId":"local",\
          "relayUrls":[],"directAddrs":["127.0.0.1:1"],"relayRegions":{"relay.test":"apac"}}}
          """
      }
    default:
      XCTFail("Unexpected request for \(url.path)")
      client?.urlProtocol(self, didFailWithError: ComputerFailure.denied)
      return
    }
    let response = HTTPURLResponse(
      url: url, statusCode: status, httpVersion: nil, headerFields: nil)!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: Data(json.utf8))
    client?.urlProtocolDidFinishLoading(self)
  }
}

@MainActor
final class ComputerDashboardTests: XCTestCase {
  private func computer(
    _ name: String, id: String = connectionId, shared: Bool = false,
    resources: Bool = true, desktop: Bool = false, terminal: Bool = false,
    agent: Bool = false, localHost: String? = nil
  ) throws -> RemoteComputer {
    try XCTUnwrap(
      RemoteComputer(
        .init(
          id: name, displayName: name, accessAllowed: false, accessExpiresAt: nil,
          connections: [
            .init(
              supportsTerminal: terminal, supportsAgent: agent, supportsRemoteDesktop: desktop, id: id,
              kind: shared ? .standalone : .desktop, displayName: name, lastSeenAt: nil)
          ], sharedWithMe: shared, supportsResources: resources, supportsTunnelV3: true,
          serviceSessions: true),
        localHost: localHost))
  }

  private func client(
    _ host: String, helper: URL = URL(fileURLWithPath: "/unused"),
    reverify: @escaping @MainActor @Sendable () async throws -> Void = {
      XCTFail("Unexpected verification prompt")
    },
    onAccess: @escaping @MainActor @Sendable (String) -> Void = { _ in
      XCTFail("Only a successful interactive grant counts as access")
    }
  ) -> ComputerClient {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [DashboardAPI.self]
    return ComputerClient(
      api: APIClient(
        baseURL: URL(string: "https://\(host)")!, version: "1",
        session: URLSession(configuration: config)),
      version: "1", helper: helper, token: { refresh in refresh ? "fresh" : "test" },
      reverify: reverify, onAccess: onAccess)
  }

  func testSearchAndOverviewOnlyCountConfirmedPresenceOnOwnedDevices() async throws {
    let studio = try computer("Studio")
    let offline = try computer("Home Mac", id: UUID().uuidString)
    let unknown = try computer("Mac mini", id: UUID().uuidString)
    let shared = try computer("Shared Mac", id: UUID().uuidString, shared: true)
    let devices = [shared, studio, offline, unknown]
    let presence: [String: ComputerPresence] = [
      connectionId: .init(id: connectionId, osVersion: "", status: .online, lastSeenAt: ""),
      offline.connection.id: .init(
        id: offline.connection.id, osVersion: "", status: .offline, lastSeenAt: ""),
      unknown.connection.id: .init(id: connectionId, osVersion: "", status: .offline, lastSeenAt: ""),
      shared.connection.id: .init(
        id: shared.connection.id, osVersion: "", status: .online, lastSeenAt: ""),
    ]
    let all = ComputerDirectory(devices, presence: presence, query: "")
    XCTAssertEqual(all.selected(nil), studio)
    XCTAssertEqual(all.matching(.all), devices)
    XCTAssertEqual(all.matching(.online), [studio])
    XCTAssertEqual(all.matching(.offline), [offline])
    XCTAssertEqual(all.matching(.unknown), [unknown])
    XCTAssertEqual(all.matching(.shared), [shared])
    let results = ComputerDirectory(devices, presence: presence, query: "  maC ")
    XCTAssertEqual(results.matching(.all), [shared, offline, unknown])
    XCTAssertEqual(results.selected(studio.id), offline)
    XCTAssertEqual(results.selected(shared.id), shared)
    XCTAssertEqual(results.matching(.online), [])
  }

  func testDesktopAccessIsIndependentOfResourceSupport() async throws {
    let legacy = try computer("Legacy", resources: false, desktop: true)
    let offer = try await client("viewer.test").offer(for: legacy)
    XCTAssertEqual(offer.target.nodeId, connectionId)
    for device in [legacy, try computer("Shared", shared: true, resources: false)] {
      do {
        try await client("monitor.test").monitor(
          device, network: { _ in XCTFail() }, receive: { _ in XCTFail() })
        XCTFail("Unsupported monitoring must not open a tunnel")
      } catch ComputerFailure.unsupported {}
    }
  }

  func testOwnedAndSharedDesktopsRequireVerificationAndUseTheRefreshedToken() async throws {
    for device in [
      try computer("Studio", desktop: true),
      try computer("Shared", shared: true, desktop: true),
      try computer("Shared without monitoring", shared: true, resources: false, desktop: true),
    ] {
      for control in [false, true] {
        var prompted = false
        let cancelled = client("verify.test") {
          prompted = true
          throw CancellationError()
        }
        do {
          try await cancelled.view(
            device, control: control, connected: { _ in XCTFail() }, resetVideo: {},
            decode: { _, _, _ in XCTFail() })
          XCTFail("Cancelling verification must stop the viewer")
        } catch is CancellationError {
          XCTAssertTrue(prompted, "\(device.name) control=\(control)")
        }
      }
      var prompted = false
      let verified = client("verify.test") { prompted = true }
      let offer = try await verified.offer(for: device)
      XCTAssertTrue(prompted, device.name)
      XCTAssertEqual(offer.target.nodeId, connectionId)
    }
  }

  func testTerminalsRequireVerificationAndUseTheRefreshedToken() async throws {
    for device in [
      try computer("Build", resources: false, terminal: true),
      try computer("Shared", shared: true, resources: false, terminal: true),
      try computer("This Mac", desktop: true, terminal: true, localHost: connectionId),
    ] {
      var prompted = false
      let cancelled = client("verify.test") {
        prompted = true
        throw CancellationError()
      }
      do {
        try await cancelled.terminal(
          device, network: { _ in XCTFail() }, connected: { _ in XCTFail() })
        XCTFail("Cancelling verification must stop the terminal")
      } catch is CancellationError {
        XCTAssertTrue(prompted)
      }
      prompted = false
      let verified = client("verify.test") { prompted = true }
      let offer = try await verified.offer(for: device, purpose: .terminal)
      XCTAssertTrue(prompted)
      XCTAssertEqual(offer.target.nodeId, connectionId)
    }
  }

  func testThisMacRejectsDesktopEvenWhenTheHostAdvertisesScreenSharing() async throws {
    let local = try computer("This Mac", desktop: true, terminal: true, localHost: connectionId)
    do {
      _ = try await client("viewer.test").offer(for: local, purpose: .desktop)
      XCTFail("This Mac cannot view its own desktop")
    } catch ComputerFailure.unsupported {}
  }

  func testSharedDashboardRespectsServerDenial() async throws {
    let device = try computer("Shared", shared: true)
    do {
      try await client("denied.test").monitor(
        device, network: { _ in XCTFail() }, receive: { _ in XCTFail() })
      XCTFail("A rejected connection must stop monitoring")
    } catch ComputerFailure.denied {}
  }

  func testRouteUsesRegionOnlyForRecognizedRelaysWithLiveLatency() throws {
    func network(_ data: String) throws -> ComputerNetwork {
      try JSONDecoder().decode(ComputerNetwork.self, from: Data(data.utf8))
    }
    let relay = try network(#"{"direct":false,"pathRelay":"test","rttMs":7}"#)
    XCTAssertEqual(relay.localized(regions: ["test": "cn-beijing"]).route, "Beijing")
    XCTAssertEqual(relay.localized(regions: ["test": "unknown"]).route, "Relay")
    XCTAssertEqual(try network(#"{"direct":true,"rttMs":8}"#).route, "Direct")
    XCTAssertEqual(try network(#"{"direct":false}"#).route, "—")
  }

  func testIncompleteUnavailableAndInvalidDataNeverBecomeZeroReadings() async throws {
    var events = ResourceStream()
    let body = sample.replacingOccurrences(of: #""memoryTotal":1024"#, with: #""memoryTotal":0"#)
      .replacingOccurrences(
        of: #""diskAvailable":null,"diskTotal":null"#, with: #""diskAvailable":10,"diskTotal":100"#)
    let bytes = Data((head + "data: \(body)\n\n: keepalive\n\n").utf8)
    var values: [ComputerResources] = []
    for byte in bytes { values += try events.consume(Data([byte])) }
    XCTAssertEqual(values.count, 2)
    let value = try XCTUnwrap(values.last)
    XCTAssertEqual(value.host, "工作室")
    XCTAssertEqual(value.disk?.percent, 90)
    XCTAssertNil(value.memory)
    var history = ComputerTraffic()
    let now = ContinuousClock.now
    for step in 0..<32 { history.append(value, at: now + .seconds(step)) }
    XCTAssertEqual(history.points.count, 30)
    history.append(value, at: now + .seconds(61))
    XCTAssertEqual(history.points.count, 1)
    for invalid in [
      "HTTP/1.0 403 Denied\r\n\r\n", head + "data: broken\n\n",
      head + String(repeating: "x", count: 65_536),
    ] {
      var failure = ResourceStream()
      XCTAssertThrowsError(try failure.consume(Data(invalid.utf8)))
    }
  }

  private func makePeer() throws -> URL {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    addTeardownBlock { try FileManager.default.removeItem(at: directory) }
    let helper = directory.appendingPathComponent("mux")
    try Data(Self.peer.utf8).write(to: helper)
    try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: helper.path)
    return helper
  }

  func testRejectedStreamGrantDoesNotRecordAccess() async throws {
    let client = try client("revoked.test", helper: makePeer())
    let computer = try computer("Shared", shared: true, terminal: true)
    do {
      try await client.terminal(computer, network: { _ in }, connected: { _ in XCTFail() })
      XCTFail("A rejected grant must stop the terminal")
    } catch ComputerFailure.denied {}
  }

  func testAgentUsesNamedAttachmentAndNewViewerIDAfterScreenRestore() async throws {
    let computer = try computer("This Mac", terminal: true, agent: true, localHost: connectionId)
    let client = try client("viewer.test", helper: makePeer(), onAccess: { _ in })
    var screens = [Data]()
    var output = Data()
    do {
      try await client.terminal(computer, agentName: "my-repo", network: { _ in }) { terminal in
        terminal.display = { [weak terminal] event in
          switch event {
          case .snapshot(_, let bytes): screens.append(bytes)
          case .control(true):
            guard let terminal, let id = terminal.current else { return XCTFail("Missing viewer") }
            terminal.end(id)
            terminal.resize(columns: 98, rows: 30)
            terminal.input(Data("hello".utf8))
          case .output(let bytes): output.append(bytes)
          default: break
          }
        }
      }
      XCTFail("Detach should return to the disconnected viewer")
    } catch ComputerFailure.agentUnavailable {}
    XCTAssertEqual(screens, [Data("test".utf8), Data()])
    XCTAssertEqual(output, Data("ok".utf8))
  }

  func testTerminalOnlyHostCreatesShellAndWaitsForControlBeforeAllowingInput() async throws {
    try await assertInteractiveTerminal(computer("Build", resources: false, terminal: true))
  }

  func testThisMacCanSendInputAndReadOutputThroughItsOwnTerminal() async throws {
    try await assertInteractiveTerminal(
      computer("This Mac", desktop: true, terminal: true, localHost: connectionId))
  }

  private func assertInteractiveTerminal(_ computer: RemoteComputer) async throws {
    var accessed: String?
    let client = try client("viewer.test", helper: makePeer(), onAccess: { accessed = $0 })
    let echoed = expectation(description: "Interactive terminal output")
    let task = Task {
      try await client.terminal(computer, network: { _ in }) { terminal in
        XCTAssertEqual(accessed, computer.id)
        terminal.display = { [weak terminal] event in
          switch event {
          case .control(true): terminal?.input(Data("echo test".utf8))
          case .output(let data):
            XCTAssertEqual(data, Data("test".utf8))
            echoed.fulfill()
          default: break
          }
        }
      }
    }
    let result = await XCTWaiter.fulfillment(of: [echoed], timeout: 10)
    task.cancel()
    _ = await task.result
    XCTAssertEqual(result, .completed)
  }

  func testClipboardUsesLiveDesktopGrantAndStopsWhenControlIsReleased() async throws {
    var accessed: String?
    let client = try client("viewer.test", helper: makePeer(), onAccess: { accessed = $0 })
    let computer = try computer("Display", desktop: true)
    let received = expectation(description: "Remote acknowledged the local clipboard")
    var transfer: Task<Void, Never>?
    let task = Task {
      try await client.view(
        computer, quality: .quadHD,
        connected: { input in
          XCTAssertEqual(accessed, computer.id)
          transfer = Task { @MainActor in
            do {
              let clipboard = try XCTUnwrap(input.clipboard)
              while !input.hasVideo { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertFalse(input.controlling, "Opening Desktop must wait for Take control")
              input.setClipboardFocus(true)
              XCTAssertFalse(clipboard.ready)
              XCTAssertEqual(clipboard.status, .unavailable)
              input.control(true)
              XCTAssertEqual(clipboard.status, .paused)
              input.setClipboardFocus(true)
              while clipboard.remote == nil { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.remote, .text("remote"))
              input.setClipboardFocus(true)
              XCTAssertEqual(clipboard.remote, .text("remote"))
              clipboard.send(.text(String(repeating: "x", count: 70_000)))
              while clipboard.status == .sending { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.status, .sent)
              let png = try XCTUnwrap(
                Data(
                  base64Encoded:
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
                ))
              clipboard.send(.image(png))
              while clipboard.remote == nil { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.remote, .image(png))
              XCTAssertTrue(clipboard.ready)

              // Opening the panel pauses input partway through the next message.
              input.setClipboardFocus(false)
              XCTAssertTrue(input.controlling)
              XCTAssertEqual(clipboard.status, .paused)
              XCTAssertEqual(clipboard.remote, .image(png))
              XCTAssertTrue(clipboard.canTransfer)
              clipboard.send(.text("manual"))
              while clipboard.status == .sending { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.status, .sent)
              XCTAssertNil(clipboard.remote)

              let board = NSPasteboard(name: .init("ai.okou.test.\(UUID().uuidString)"))
              defer { board.releaseGlobally() }
              board.setString("local", forType: .string)
              let local = ViewerPasteboard(board: board, canAccess: { true })
              input.setClipboardFocus(true)
              while clipboard.remote == nil { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.remote, .text("fresh"))
              input.setClipboardFocus(false)
              XCTAssertEqual(board.string(forType: .string), "local")
              XCTAssertTrue(local.copy(try XCTUnwrap(clipboard.remote)))
              XCTAssertEqual(board.string(forType: .string), "fresh")
              clipboard.deactivate()
              XCTAssertNil(clipboard.remote)
              XCTAssertEqual(clipboard.status, .paused)

              // X11 keeps the selection alive until the remote owner changes.
              clipboard.send(.text("selection"))
              while clipboard.status == .sending { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.status, .sent)
              clipboard.send(.text("replacement"))
              while clipboard.status != .paused { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertNil(clipboard.remote)
              input.setClipboardFocus(true)
              while clipboard.remote == nil { try await Task.sleep(for: .milliseconds(10)) }
              XCTAssertEqual(clipboard.remote, .text("resumed"))
              input.control(false)
              XCTAssertFalse(clipboard.ready)
              XCTAssertFalse(clipboard.canTransfer)
              XCTAssertNil(clipboard.remote)
              received.fulfill()
            } catch is CancellationError {
              return
            } catch {
              XCTFail("Unexpected transfer failure: \(error)")
            }
          }
        }, resetVideo: {},
        decode: { data, codec, key in
          XCTAssertEqual(data, Data([42]))
          XCTAssertTrue(key)
          XCTAssertEqual(codec, 1)
        })
    }
    let result = await XCTWaiter.fulfillment(of: [received], timeout: 10)
    transfer?.cancel()
    task.cancel()
    _ = await task.result
    XCTAssertEqual(result, .completed)
  }

  func testSelectedSharedComputerLoadsDashboardWithoutASecondClick() async throws {
    _ = NSApplication.shared
    let shared = try computer("Shared", shared: true, terminal: true)
    let directory = ComputerDirectory([shared], presence: [:], query: "")
    let selected = try XCTUnwrap(directory.selected(nil))
    let loaded = expectation(description: "The dashboard identifies the shared host")
    let dashboard = ComputerDashboard(
      computer: selected, client: try client("monitor.test", helper: makePeer()),
      presence: nil, loading: false, visible: true, revision: UUID(), refresh: {},
      identify: { sample in
        XCTAssertEqual(sample.host, "工作室")
        XCTAssertEqual(sample.cpu, 25)
        XCTAssertEqual(sample.memory?.percent, 75)
        loaded.fulfill()
      })
    let window = NSWindow(contentViewController: NSHostingController(rootView: dashboard))
    window.isReleasedWhenClosed = false
    window.setContentSize(NSSize(width: 760, height: 600))
    window.orderFront(nil)
    defer { window.close() }
    let result = await XCTWaiter.fulfillment(of: [loaded], timeout: 10)
    XCTAssertEqual(result, .completed)
  }

  func testOwnedAndSharedDashboardsStreamResourcesWithoutReverification() async throws {
    let helper = try makePeer()
    let client = client("monitor.test", helper: helper)
    for device in [
      try computer("Studio", desktop: true),
      try computer("Shared", shared: true, desktop: true),
      try computer("Monitor only"),
      try computer("Shared monitor only", shared: true),
    ] {
      await assertLiveResources(client, device)
    }
  }

  private func assertLiveResources(_ client: ComputerClient, _ device: RemoteComputer) async {
    let route = expectation(description: "Live relay and latency")
    let events = expectation(description: "Snapshot followed by an unchanged sample")
    events.expectedFulfillmentCount = 2
    let monitor = Task {
      try await client.monitor(
        device,
        network: { sample in
          XCTAssertEqual(sample.route, "Asia Pacific")
          XCTAssertEqual(sample.rttMs, 42)
          route.fulfill()
        },
        receive: { data in
          XCTAssertEqual(data.cpu, 25)
          XCTAssertEqual(data.memory?.percent, 75)
          XCTAssertNil(data.disk)
          XCTAssertEqual(data.tx, 1)
          XCTAssertEqual(data.rx, 2)
          events.fulfill()
        })
    }
    let result = await XCTWaiter.fulfillment(of: [events, route], timeout: 10)
    monitor.cancel()
    _ = await monitor.result
    XCTAssertEqual(result, .completed)
  }

  /// Stand in for the bundled executable only. Exercise real API, session, FIN and mux framing.
  private static let peer = #"""
    #!/usr/bin/python3
    import json, socket, struct, sys, tempfile
    assert sys.argv[1:3] == ["iroh", "mux"] and "--watch-network" in sys.argv
    def frame(data):
        return struct.pack(">I", len(data)) + data
    def message(data):
        return frame(json.dumps(data).encode())
    def read(stream):
        return stream.read(struct.unpack(">I", stream.read(4))[0])
    with tempfile.TemporaryDirectory(dir="/tmp") as root, socket.socket(socket.AF_UNIX) as listener:
        path = root + "/stream"
        listener.bind(path)
        listener.listen()
        print(json.dumps(dict(type="ready", streamProtocol=4, remoteEndpointId="local", path=path)), flush=True)
        control, _ = listener.accept()
        control.sendall(struct.pack(">I", 1))
        hello = read(control.makefile("rb"))
        assert json.loads(hello[4:])["ticket"] == "monitor"
        control.sendall(frame(message(dict(type="welcome", version=3, nodeId="\#(connectionId)", endpointId="local",
            kind="desktop", streamGrants=True, screenFeatures=["clipboard"], services=["svc:control"], sessionId="40000000-0000-0000-0000-000000000002"))))
        channel, _ = listener.accept()
        channel.sendall(struct.pack(">I", 2))
        request = channel.makefile("rb")
        opening = json.loads(read(request)[4:])
        if opening["operation"] == "desktop":
            assert opening == dict(target="svc:control", operation="desktop", authorization={"ticket":"desktop-grant"})
            channel.sendall(frame(message(dict(type="opened"))) + frame(b"OKS2"))
            assert read(request) == b"\x13"
            channel.sendall(frame(struct.pack(">HHBB",2560,1440,1,0)))
            assert read(request) == bytes(4)
            channel.sendall(frame(b"\x01" + frame(bytes([42]))))
            assert read(request) == bytes(1)
            def clipboard(stream_id, ready=9):
                clip, _ = listener.accept()
                clip.sendall(struct.pack(">I", stream_id))
                data = clip.makefile("rb")
                grant = {"desktop":"30000000-0000-0000-0000-000000000003"}
                assert json.loads(read(data)[4:]) == dict(target="svc:control", operation="desktop", authorization=grant)
                clip.sendall(frame(message(dict(type="opened"))) + frame(bytes([ready])+bytes(4)))
                return clip, data
            ack = b"\x06"+frame(bytes(4))
            changed = b"\x08"+frame(b"")
            clip, data = clipboard(3)
            clip.sendall(frame(b"\x01"+frame(b"remote")))
            assert read(data) + read(data) == b"\x01"+frame(b"x"*70000)
            clip.sendall(frame(ack))
            image = read(data)
            assert image[0] == 2 and image[5:13] == b"\x89PNG\r\n\x1a\n"
            assert struct.unpack(">I", image[1:5])[0] == len(image) - 5
            clip.sendall(frame(ack+changed+image+b"\x01"+struct.pack(">I", 100)+b"partial"))
            assert data.read(1) == b""
            clip, data = clipboard(4)
            assert read(data) == b"\x01"+frame(b"manual")
            clip.sendall(frame(ack))
            assert data.read(1) == b""
            clip, data = clipboard(5)
            clip.sendall(frame(b"\x01"+frame(b"fresh")))
            assert data.read(1) == b""
            clip, data = clipboard(6, 11)
            assert read(data) == b"\x01"+frame(b"selection")
            clip.sendall(frame(ack))
            assert read(data) == b"\x01"+frame(b"replacement")
            clip.sendall(frame(ack+changed))
            assert data.read(1) == b""
            clip, data = clipboard(7)
            clip.sendall(frame(b"\x01"+frame(b"resumed")))
            sys.stdin.buffer.read()
            sys.exit(0)
        if opening == dict(target="svc:control", operation="terminal", authorization={"ticket":"agent-grant"}):
            channel.sendall(frame(message(dict(type="opened"))))
            assert json.loads(read(request)[4:]) == dict(type="attach", name="my-repo")
            for index in (1, 2):
                view = "20000000-0000-0000-0000-00000000000" + str(index)
                channel.sendall(frame(message(dict(type="snapshot", id=view, name="my-repo",
                    cols=80, rows=24, bytes=4 if index == 1 else 0))))
                if index == 1:
                    channel.sendall(frame(message(dict(type="output", data="dGU=")))
                                    + frame(message(dict(type="output", data="c3Q="))))
                assert json.loads(read(request)[4:]) == dict(type="resize", id=view, cols=98, rows=30)
                assert json.loads(read(request)[4:]) == dict(type="input", id=view, data="hello")
            channel.sendall(frame(message(dict(type="output", data="b2s=")))
                            + frame(message(dict(type="detached"))))
            sys.stdin.buffer.read()
            sys.exit(0)
        if opening["operation"] == "terminal":
            assert opening == dict(target="svc:control", operation="terminal", authorization={"ticket":"terminal-grant"})
            channel.sendall(frame(message(dict(type="opened"))))
            assert json.loads(read(request)[4:]) == dict(type="list")
            channel.sendall(frame(message(dict(type="list",ids=[]))))
            assert json.loads(read(request)[4:]) == dict(type="create")
            shell = "20000000-0000-0000-0000-000000000004"
            channel.sendall(frame(message(dict(type="snapshot",id=shell,cols=80,rows=24)))
                            + frame(message(dict(type="control",control=True))))
            assert json.loads(read(request)[4:]) == dict(type="input",id=shell,data="echo test")
            channel.sendall(frame(message(dict(type="output",data="dGVzdA=="))))
            sys.stdin.buffer.read()
            sys.exit(0)
        assert opening == dict(target="svc:control", operation="resources")
        channel.sendall(frame(message(dict(type="opened"))))
        get = read(request)
        assert get.startswith(b"GET /v1/resources HTTP/1.1\r\n") and b"Accept: text/event-stream\r\n" in get
        assert read(request) == b""
        print(json.dumps(dict(direct=False, pathRelay="relay.test", rttMs=42)), flush=True)
        body = ('\#(sample)').encode()
        channel.sendall(frame(b"HTTP/1.0 200 OK\r\nContent-Type: text/event-stream\r\n\r\nda")
            + frame(b"ta: " + body + b"\n\n: keepalive\n\n"))
        sys.stdin.buffer.read()
    """#
}
