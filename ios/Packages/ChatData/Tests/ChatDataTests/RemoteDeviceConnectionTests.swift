import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

@Test func remoteDeviceDirectoryListsDeviceConnections() async throws {
  let connectionID = UUID()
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
        "displayName":"Build Mac","lastSeenAt":null,"sshDependencyIds":[]}]}]}
        """)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let devices = try await service.list()
  let connection = try #require(devices.first?.connections.first)
  #expect(connection.id == connectionID)
  #expect(connection.kind == .desktop)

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
  let writes = Mutex<[String]>([])
  let fixture = ChatHTTPFixture.api { request in
    if request.url?.path == "/api/org/reverification" {
      return ChatHTTPResponse(body: #"{"enabled":true,"required":true}"#)
    }
    writes.withLock { $0.append(request.url?.path ?? "") }
    return ChatHTTPResponse(body: "{}")
  }
  let client = APIClient(
    baseURL: fixture.baseURL, clientVersion: fixture.clientVersion, session: fixture.session,
    reverify: { throw CancellationError() }, bearerToken: { "local-test-session" })
  let service = ChatRemoteDevices(client: client)
  let device = UUID()
  await #expect(throws: CancellationError.self) {
    try await service.approve(deviceID: device, threadID: UUID())
  }
  try await service.setPolicy(.denied, deviceID: device)
  let paths = writes.withLock { $0 }
  #expect(paths == ["/api/remote-devices/\(device.uuidString.lowercased())/access"])
}
