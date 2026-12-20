import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

private let hostID = "53000000-0000-4000-8000-000000000019"
private let targetID = "53000000-0000-4000-8000-000000000043"

private func computerDevice(
  id: String = targetID, connection: String = hostID,
  capabilities: String = #","supportsTunnelV3":true,"serviceSessions":true"#, options: String = ""
) throws -> ChatRemoteDevice {
  let json = """
    {"id":"\(id)","displayName":"Workstation","accessAllowed":false,"accessExpiresAt":null,
    "connections":[{"id":"\(connection)","displayName":"Workstation","kind":"desktop",
    "supportsRemoteDesktop":true,"supportsTerminal":true,"lastSeenAt":null,"sshDependencyIds":[]}]
    \(capabilities)\(options)}
    """
  return try APIClient.decoder().decode(ChatRemoteDevice.self, from: Data(json.utf8))
}

private func status(_ online: Bool) -> ChatHTTPResponse {
  ChatHTTPResponse(
    body: """
      {"id":"\(hostID)","displayName":"Workstation","appVersion":"1.0","osVersion":"Linux",
      "status":"\(online ? "online" : "offline")","supportedCapabilities":[],
      "permissions":{"screenRecording":true,"accessibility":true},
      "createdAt":"2026-11-01T10:00:00.000Z","lastSeenAt":"2026-11-01T10:01:00.000Z"}
      """)
}

private let allowance = ChatHTTPResponse(
  body: #"{"id":"org_fixture","name":"Computers","computerLimit":1}"#)

@Test func computerPresenceOnlyQueriesOwnedHostsAndKeepsSharedMembershipSeparate() async throws {
  let paths = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let path = try #require(request.url?.path)
    paths.withLock { $0.append(path) }
    if path == "/api/org" { return allowance }
    guard path == "/api/computer-use/hosts/\(hostID)" else { throw URLError(.unsupportedURL) }
    return status(false)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let shared = try computerDevice(
    id: hostID, connection: targetID, options: #","sharedWithMe":true"#)
  let directory = try await service.computers(for: [shared, computerDevice()])
  #expect(directory.used == 1)
  #expect(directory.full)
  #expect(directory.shared.first?.device == shared)
  #expect(
    directory.shared.first?.session(.terminal)?.connectionID.uuidString.lowercased() == targetID)
  let owned = try #require(directory.mine.first)
  #expect(owned.host?.status == "offline")
  #expect(owned.session(.desktop) == nil)
  #expect(owned.session(.terminal) == nil)
  #expect(paths.withLock { $0.sorted() } == ["/api/computer-use/hosts/\(hostID)", "/api/org"])
}

@Test(arguments: [true, false])
func personalSessionsAuthorizeOnlyTheRequestedOperation(streamGrants: Bool) async throws {
  let sessionID = UUID()
  let pairingKey = String(repeating: "A", count: 43)
  let writes = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let url = try #require(request.url)
    if url.path == "/api/org" { return allowance }
    if url.path == "/api/computer-use/hosts/\(hostID)" { return status(true) }
    #expect(request.httpMethod == "POST")
    let data = chatRequestBody(request)
    if url.path == "/api/node-tunnel/v3/connect" {
      #expect(url.query == "service=control")
      let json = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
      #expect(json["connectionId"] as? String == hostID)
      #expect(json["services"] as? [String] == ["svc:meta", "svc:fs", "svc:resources"])
      writes.withLock { $0.append("control") }
      return ChatHTTPResponse(
        body: """
          {"service":"control","ticket":"control-ticket","ticketExp":2000000000,
          "target":{"nodeId":"\(hostID)","endpointId":"\(String(repeating: "a", count: 64))",
          "relayUrls":[],"directAddrs":["192.0.2.1:4433"]}}
          """)
    }
    let route = streamGrants ? "v3/authorize-stream" : "pair-stream"
    guard matchesChatRequest(request, method: "POST", path: "/api/node-tunnel/\(route)") else {
      throw URLError(.unsupportedURL)
    }
    let body = try JSONDecoder().decode([String: String].self, from: data)
    #expect(body["connectionId"] == hostID)
    #expect(body["sessionId"] == sessionID.uuidString.lowercased())
    let operation = try #require(body["operation"])
    writes.withLock { $0.append(operation) }
    let id = UUID().uuidString.lowercased()
    if streamGrants {
      #expect(body["transport"] == nil)
      return try ChatHTTPResponse(json: ["id": id, "ticket": "\(operation)-ticket"])
    }
    #expect(body["transport"] == "iroh")
    return try ChatHTTPResponse(json: ["pairId": id, "pairingKey": pairingKey])
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let device = try computerDevice(
    options: #","services":[{"service":"exec","action":"deny","expiresAt":null}]"#)
  let snapshot = try await service.computers(for: [device])
  let computer = try #require(snapshot.mine.first)
  #expect(computer.access(at: .now) == .denied)
  for mode in [ChatComputer.Mode.desktop, .terminal] {
    let session = try #require(computer.session(mode))
    let connection = try await service.open(session)
    let control = try #require(JSONSerialization.jsonObject(with: connection) as? [String: Any])
    #expect(control["ticket"] as? String == "control-ticket")
    let target = try #require(control["target"] as? [String: Any])
    #expect(target["nodeId"] as? String == hostID)
    let stream = try await service.authorizeStream(
      session, sessionID: sessionID, streamGrants: streamGrants)
    let grant = try JSONDecoder().decode([String: String].self, from: stream)
    let id = try #require(grant[streamGrants ? "id" : "pairId"])
    #expect(UUID(uuidString: id) != nil)
    if streamGrants {
      #expect(grant["ticket"] == "\(mode.rawValue)-ticket")
    } else {
      #expect(grant["pairingKey"] == pairingKey)
    }
  }
  #expect(writes.withLock { $0 } == ["control", "desktop", "control", "terminal"])
}

@Test func refusedStreamGrantDoesNotRequestPairing() async throws {
  let attempts = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let path = try #require(request.url?.path)
    if path == "/api/org" { return allowance }
    attempts.withLock { $0.append(path) }
    return ChatHTTPResponse(
      status: 403, body: #"{"error":{"code":"FORBIDDEN","message":"Access denied"}}"#)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let device = try computerDevice(options: #","sharedWithMe":true"#)
  let snapshot = try await service.computers(for: [device])
  let session = try #require(snapshot.shared.first?.session(.desktop))
  do {
    _ = try await service.authorizeStream(session, sessionID: UUID(), streamGrants: true)
    Issue.record("A refused stream grant cannot open a desktop")
  } catch let error as APIClientError {
    #expect(error.statusCode == 403)
  }
  #expect(attempts.withLock { $0 } == ["/api/node-tunnel/v3/authorize-stream"])
}

@Test func computerRequiresBothV3AndServiceSessionsBeforeConnecting() async throws {
  let fixture = ChatHTTPFixture.api { request in
    #expect(request.url?.path == "/api/org")
    return allowance
  }
  let service = ChatRemoteDevices(client: fixture.client)
  for (capabilities, needsUpdate) in [
    ("", false),
    (#","serviceSessions":true"#, false),
    (#","supportsTunnelV3":true"#, false),
    (#","supportsTunnelV3":true,"serviceSessions":false"#, true),
    (#","supportsTunnelV3":false,"serviceSessions":true"#, true)
  ] {
    let device = try computerDevice(
      capabilities: capabilities, options: #","sharedWithMe":true"#)
    let directory = try await service.computers(for: [device])
    let computer = try #require(directory.shared.first)
    #expect(computer.session(.desktop) == nil)
    #expect(computer.session(.terminal) == nil)
    #expect(computer.needsUpdate == needsUpdate)
  }
}

@Test func offlineComputerFailsWithoutRetryingAnotherTransport() async throws {
  let attempts = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let url = try #require(request.url)
    if url.path == "/api/org" { return allowance }
    attempts.withLock { $0.append(url.path) }
    return ChatHTTPResponse(
      status: 409, body: #"{"error":{"code":"HOST_OFFLINE","message":"Offline"}}"#)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let device = try computerDevice(options: #","sharedWithMe":true"#)
  let directory = try await service.computers(for: [device])
  let session = try #require(directory.shared.first?.session(.terminal))
  do {
    _ = try await service.open(session)
    Issue.record("An offline computer cannot issue a Control ticket")
  } catch let error as APIClientError {
    #expect(error.statusCode == 409)
    #expect(error.serverCode == "HOST_OFFLINE")
  }
  #expect(attempts.withLock { $0 } == ["/api/node-tunnel/v3/connect"])
}

@Test func cancelledVerificationCannotStartAComputerSession() async throws {
  let requests = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let path = try #require(request.url?.path)
    requests.withLock { $0.append(path) }
    if path == "/api/org" { return allowance }
    if path == "/api/org/reverification" {
      return ChatHTTPResponse(body: #"{"enabled":true,"required":true}"#)
    }
    throw URLError(.unsupportedURL)
  }
  let client = APIClient(
    baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session,
    reverify: { throw CancellationError() }, bearerToken: { "local-test-session" })
  let service = ChatRemoteDevices(client: client)
  let device = try computerDevice(options: #","sharedWithMe":true"#)
  let snapshot = try await service.computers(for: [device])
  let session = try #require(snapshot.shared.first?.session(.desktop))
  await #expect(throws: CancellationError.self) {
    _ = try await service.open(session)
  }
  #expect(requests.withLock { $0 } == ["/api/org", "/api/org/reverification"])
}

@Test func timedAccessExpiresAndUnifiedChangesAffectOnlyTheChosenComputer() async throws {
  let changes = Mutex<[[String: String]]>([])
  let fixture = ChatHTTPFixture.api { request in
    if request.url?.path == "/api/org" { return allowance }
    guard request.url?.path == "/api/remote-devices/\(targetID)/service-access" else {
      throw URLError(.unsupportedURL)
    }
    let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
    changes.withLock { $0.append(body) }
    return ChatHTTPResponse(status: 204, body: "")
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let device = try computerDevice(
    options: """
      ,"sharedWithMe":true,"unifiedAccess":true,"accessDurations":["1h"],
      "services":[{"service":"exec","action":"allow","expiresAt":"2026-11-01T10:00:00.000Z"}]
      """)
  let snapshot = try await service.computers(for: [device])
  let computer = try #require(snapshot.shared.first)
  let expires = try #require(device.control.first?.expiresAt)
  #expect(computer.access(at: expires.addingTimeInterval(-1)) == .allowed(until: expires))
  #expect(computer.access(at: expires) == .ask)
  #expect(device.availablePolicies == [.oneHour, .denied])
  try await service.setControl(.oneHour, deviceID: device.id, unified: true)
  try await service.setControl(nil, deviceID: device.id, unified: true)
  #expect(
    changes.withLock { $0 } == [
      ["service": "mac", "action": "allow", "expiresIn": "1h"],
      ["service": "mac", "action": "ask"]
    ])
}
