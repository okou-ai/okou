import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

@Test func remoteDeviceDirectoryListsDeviceConnections() async throws {
  let connectionID = UUID()
  let phoneID = UUID()
  let requests = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    let path = try #require(request.url?.path)
    guard request.httpMethod == "GET", path == "/api/remote-devices/directory" else {
      throw URLError(.unsupportedURL)
    }
    requests.withLock { $0.append("\(request.httpMethod ?? "") \(path)") }
    return ChatHTTPResponse(
      body: """
        {"devices":[{"id":"\(connectionID)","displayName":"Build Mac","accessAllowed":true,
        "accessExpiresAt":null,"connections":[{"id":"\(connectionID)","kind":"desktop",
        "displayName":"Build Mac","lastSeenAt":null,"sshDependencyIds":[]}]},
        {"id":"\(phoneID)","displayName":"Pixel","services":[],"supportsTunnelV3":true,
        "connections":[{"id":"\(phoneID)","kind":"desktop","hostKind":"android",
        "displayName":"Pixel","lastSeenAt":null,"sshDependencyIds":[]}]}]}
        """)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let devices = try await service.list()
  let connection = try #require(devices.first?.connections.first)
  #expect(connection.id == connectionID)
  #expect(connection.kind == .desktop)
  let phone = try #require(devices.last)
  #expect(phone.id == phoneID)
  #expect(phone.connections.first?.resolvedKind == .android)
  #expect(phone.control.isEmpty)

  let recorded = requests.withLock { $0 }
  #expect(recorded == ["GET /api/remote-devices/directory"])
}

@Test func remoteDeviceCanBeRenamedAndDeleted() async throws {
  let device = UUID()
  let requests = Mutex<[(request: String, body: Data)]>([])
  let path = "/api/remote-devices/\(device.uuidString.lowercased())"
  let fixture = ChatHTTPFixture.api { request in
    guard request.url?.path == path else { throw URLError(.unsupportedURL) }
    guard ["PATCH", "DELETE"].contains(request.httpMethod ?? "") else {
      throw URLError(.unsupportedURL)
    }
    requests.withLock {
      $0.append((request: "\(request.httpMethod ?? "") \(path)", body: chatRequestBody(request)))
    }
    if request.httpMethod == "DELETE" { return ChatHTTPResponse(status: 204, body: "") }
    return ChatHTTPResponse(
      body: """
        {"id":"\(device)","displayName":"Build Mac","accessAllowed":false,"accessExpiresAt":null}
        """)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  try await service.rename(deviceID: device, displayName: "Build Mac")
  try await service.delete(deviceID: device)

  let recorded = requests.withLock { $0 }
  #expect(recorded.map(\.request) == ["PATCH \(path)", "DELETE \(path)"])
  let rename = try JSONDecoder().decode(
    [String: String].self, from: try #require(recorded.first?.body))
  #expect(rename == ["displayName": "Build Mac"])
}

@Test func cancelledVerificationPreventsDeviceApprovalButNotRevocation() async throws {
  let device = UUID()
  let accessPath = "/api/remote-devices/\(device.uuidString.lowercased())/service-access"
  let writes = Mutex<[(request: String, body: Data)]>([])
  let fixture = ChatHTTPFixture.api { request in
    if request.httpMethod == "GET", request.url?.path == "/api/remote-devices/directory" {
      return ChatHTTPResponse(
        body: """
          {"devices":[{"id":"\(device)","displayName":"Build Mac","accessAllowed":false,
          "accessExpiresAt":null,"connections":[{"id":"\(device)","kind":"desktop",
          "displayName":"Build Mac","lastSeenAt":null,"sshDependencyIds":[]}],
          "services":[{"service":"exec","action":"ask","expiresAt":null}]}]}
          """)
    }
    if request.url?.path == "/api/org/reverification" {
      return ChatHTTPResponse(body: #"{"enabled":true,"required":true}"#)
    }
    let write = "\(request.httpMethod ?? "") \(request.url?.path ?? "")"
    writes.withLock { $0.append((request: write, body: chatRequestBody(request))) }
    guard write == "PUT \(accessPath)" else { throw URLError(.unsupportedURL) }
    return ChatHTTPResponse(status: 204, body: "")
  }
  let client = APIClient(
    baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session,
    reverify: { throw CancellationError() }, bearerToken: { "local-test-session" })
  let service = ChatRemoteDevices(client: client)
  let devices = try await service.list()
  let computer = try #require(devices.first)
  let thread = UUID().uuidString
  let link =
    "/chats/\(thread)?remoteConnectionApproval=\(device)&remoteService=control&reason=Build&actionId=\(UUID())"
  let action = try #require(
    ChatRemoteDeviceApprovalAction.parse(link, webURL: fixture.baseURL, threadID: thread))
  await #expect(throws: CancellationError.self) {
    try await service.approve(action, on: computer)
  }
  try await service.setControl(.denied, deviceID: device)
  let recorded = writes.withLock { $0 }
  #expect(recorded.map(\.request) == ["PUT \(accessPath)"])
  let policy = try JSONDecoder().decode(
    [String: String].self, from: try #require(recorded.first?.body))
  #expect(policy == ["service": "control", "action": "deny"])
}
