import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

private let hostID = "53000000-0000-4000-8000-000000000019"
private let targetID = "53000000-0000-4000-8000-000000000043"

private func computerDevice(
  id: String = targetID, connection: String = hostID, options: String = ""
) throws -> ChatRemoteDevice {
  let json = """
    {"id":"\(id)","displayName":"Workstation","accessAllowed":false,"accessExpiresAt":null,
    "connections":[{"id":"\(connection)","displayName":"Workstation","kind":"desktop",
    "supportsRemoteDesktop":true,"supportsTerminal":true,"lastSeenAt":null,"sshDependencyIds":[]}]
    \(options)}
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

@Test func personalSessionsUseTheConnectionIDWithoutChangingAgentAccess() async throws {
  let writes = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let url = try #require(request.url)
    if url.path == "/api/org" { return allowance }
    if url.path == "/api/computer-use/hosts/\(hostID)" { return status(true) }
    let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
    #expect(body == ["connectionId": hostID])
    #expect(request.httpMethod == "POST")
    writes.withLock { $0.append(url.path + (url.query.map { "?\($0)" } ?? "")) }
    return ChatHTTPResponse(body: "{}")
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let device = try computerDevice(
    options: #","services":[{"service":"exec","action":"deny","expiresAt":null}]"#)
  let snapshot = try await service.computers(for: [device])
  let computer = try #require(snapshot.mine.first)
  #expect(computer.access(at: .now) == .denied)
  let desktop = try #require(computer.session(.desktop))
  let terminal = try #require(computer.session(.terminal))
  _ = try await service.open(desktop)
  _ = try await service.open(terminal)
  #expect(
    writes.withLock { $0 } == [
      "/api/node-tunnel/desktop?screen=native", "/api/node-tunnel/terminal"
    ])
}

@Test func tunnelV3DoesNotFallBackAndPairsOnlyWithTheRequestedOperation() async throws {
  let sessionID = UUID()
  let calls = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let url = try #require(request.url)
    if url.path == "/api/org" { return allowance }
    calls.withLock { $0.append(url.path) }
    let data = chatRequestBody(request)
    if url.path == "/api/node-tunnel/v3/connect" {
      #expect(url.query == "service=control")
      let json = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
      #expect(json["connectionId"] as? String == hostID)
      #expect(json["services"] as? [String] == ["svc:meta", "svc:fs", "svc:resources"])
    } else {
      let body = try JSONDecoder().decode([String: String].self, from: data)
      #expect(
        body == [
          "connectionId": hostID, "operation": "terminal", "transport": "iroh",
          "sessionId": sessionID.uuidString.lowercased()
        ])
    }
    return ChatHTTPResponse(body: "{}")
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let v3 = #","sharedWithMe":true,"tunnelV3Enabled":true"#
  let old = try await service.computers(for: [computerDevice(options: v3)])
  let unsupported = try #require(old.shared.first)
  #expect(unsupported.needsUpdate)
  #expect(unsupported.session(.terminal) == nil)
  let device = try computerDevice(options: v3 + #","supportsTunnelV3":true,"serviceSessions":true"#)
  let updated = try await service.computers(for: [device])
  let session = try #require(updated.shared.first?.session(.terminal))
  _ = try await service.open(session)
  _ = try await service.pair(session, sessionID: sessionID)
  #expect(calls.withLock { $0 } == ["/api/node-tunnel/v3/connect", "/api/node-tunnel/pair-stream"])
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
