import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

@Test func remoteDeviceDirectoryConnectionCanMoveToAnotherDevice() async throws {
  let destination = UUID()
  let connectionID = UUID()
  let requests = Mutex<[String]>([])
  let movePath =
    "/api/remote-devices/\(destination.uuidString.lowercased())/connections/ssh/\(connectionID.uuidString.lowercased())"
  let fixture = ChatHTTPFixture { request in
    let path = try #require(request.url?.path)
    requests.withLock { $0.append("\(request.httpMethod ?? "") \(path)") }
    if request.httpMethod == "PUT", path == movePath {
      return ChatHTTPResponse(status: 204, body: "")
    }
    guard request.httpMethod == "GET", path == "/api/remote-devices/directory" else {
      throw URLError(.unsupportedURL)
    }
    return ChatHTTPResponse(
      body: """
        {"devices":[{"id":"\(UUID())","displayName":"Build Mac","accessAllowed":true,
        "accessExpiresAt":null,"connections":[{"id":"\(connectionID)","kind":"ssh",
        "displayName":"Build login","lastSeenAt":null,"sshDependencyIds":[]}]}]}
        """)
  }
  let service = ChatRemoteDevices(client: fixture.client)
  let devices = try await service.list()
  let connection = try #require(devices.first?.connections.first)
  #expect(connection.id == connectionID)
  try await service.move(connection, to: destination)

  let recorded = requests.withLock { $0 }
  #expect(
    recorded == [
      "GET /api/remote-devices/directory",
      "PUT \(movePath)"
    ])
}

@Test func remoteDeviceCanBeRenamedAndDeleted() async throws {
  let device = UUID()
  let requests = Mutex<[(request: String, body: Data)]>([])
  let path = "/api/remote-devices/\(device.uuidString.lowercased())"
  let fixture = ChatHTTPFixture { request in
    guard request.url?.path == path else { throw URLError(.unsupportedURL) }
    requests.withLock {
      $0.append((request: "\(request.httpMethod ?? "") \(path)", body: chatRequestBody(request)))
    }
    if request.httpMethod == "DELETE" { return ChatHTTPResponse(status: 204, body: "") }
    guard request.httpMethod == "PATCH" else { throw URLError(.unsupportedURL) }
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
