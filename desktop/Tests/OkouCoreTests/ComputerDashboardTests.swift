import Foundation
import XCTest

@testable import OkouCore

private let hostID = "50000000-0000-0000-0000-000000000001"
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
    let viewer = requiresVerification || url.host == "viewer.test"
    switch (request.httpMethod, url.path) {
    case ("GET", "/api/org/reverification") where viewer:
      XCTAssertNil(url.query)
      status = 200
      json = #"{"enabled":true,"required":\#(requiresVerification)}"#
    case ("POST", "/api/node-tunnel/v3/connect"):
      XCTAssertEqual(url.query, "service=control")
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
      XCTAssertEqual(body?["connectionId"].string, hostID)
      XCTAssertEqual(body?["services"], .strings(viewer ? ["svc:meta"] : ["svc:resources"]))
      if url.host == "denied.test" {
        status = 403
        json = #"{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Access denied"}}"#
      } else {
        status = 200
        json = """
          {"service":"control","ticket":"monitor","target":{"nodeId":"\(hostID)","endpointId":"local",\
          "relayUrls":[],"directAddrs":["127.0.0.1:1"],"relayRegions":{"relay.test":"apac"}}}
          """
      }
    default:
      XCTFail("Unexpected request for \(url.path)")
      client?.urlProtocol(self, didFailWithError: ComputerFailure.denied)
      return
    }
    let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: nil)!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: Data(json.utf8))
    client?.urlProtocolDidFinishLoading(self)
  }
}

@MainActor
final class ComputerDashboardTests: XCTestCase {
  private func computer(
    _ name: String, id: String = hostID, shared: Bool = false,
    resources: Bool = true, desktop: Bool = false
  ) throws -> RemoteComputer {
    try XCTUnwrap(
      RemoteComputer(
        .init(
          id: name, displayName: name, accessAllowed: false, accessExpiresAt: nil,
          connections: [
            .init(
              supportsRemoteDesktop: desktop, id: id, kind: .desktop,
              hostKind: shared ? .standalone : .desktop, displayName: name, lastSeenAt: nil,
              sshDependencyIds: [])
          ], sharedWithMe: shared, supportsResources: resources, supportsTunnelV3: true,
          serviceSessions: true),
        excluding: nil))
  }

  private func client(
    _ host: String, helper: URL = URL(fileURLWithPath: "/unused"),
    reverify: @escaping @MainActor @Sendable () async throws -> Void = {
      XCTFail("Unexpected verification prompt")
    }
  ) -> ComputerClient {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [DashboardAPI.self]
    return ComputerClient(
      api: APIClient(
        baseURL: URL(string: "https://\(host)")!, version: "1",
        session: URLSession(configuration: config)),
      version: "1", helper: helper, token: { refresh in refresh ? "fresh" : "test" },
      reverify: reverify)
  }

  func testSearchAndOverviewOnlyCountConfirmedPresenceOnOwnedDevices() async throws {
    let studio = try computer("Studio")
    let offline = try computer("Home Mac", id: UUID().uuidString)
    let unknown = try computer("Mac mini", id: UUID().uuidString)
    let shared = try computer("Shared Mac", id: UUID().uuidString, shared: true)
    let devices = [shared, studio, offline, unknown]
    let presence: [String: ComputerPresence] = [
      hostID: .init(id: hostID, osVersion: "", status: .online, lastSeenAt: ""),
      offline.connection.id: .init(
        id: offline.connection.id, osVersion: "", status: .offline, lastSeenAt: ""),
      unknown.connection.id: .init(id: hostID, osVersion: "", status: .offline, lastSeenAt: ""),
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
    XCTAssertEqual(offer.target.nodeId, hostID)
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
      XCTAssertEqual(offer.target.nodeId, hostID)
    }
  }

  func testSharedDashboardRespectsServerDenial() async throws {
    let device = try computer("Shared", shared: true)
    do {
      try await client("denied.test").monitor(
        device, network: { _ in XCTFail() }, receive: { _ in XCTFail() })
      XCTFail("A rejected connection must stop monitoring")
    } catch ComputerFailure.denied {}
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

  func testOwnedAndSharedDashboardsStreamResourcesWithoutReverification() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let helper = directory.appendingPathComponent("mux")
    try Data(Self.peer.utf8).write(to: helper)
    try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: helper.path)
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
          XCTAssertEqual(sample.route, "Relay · Asia Pacific")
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
        control.sendall(frame(message(dict(type="welcome", version=3, nodeId="\#(hostID)", endpointId="local",
            kind="desktop", services=["svc:control"], sessionId="40000000-0000-0000-0000-000000000002"))))
        channel, _ = listener.accept()
        channel.sendall(struct.pack(">I", 2))
        request = channel.makefile("rb")
        assert json.loads(read(request)[4:]) == dict(target="svc:control", operation="resources")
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
