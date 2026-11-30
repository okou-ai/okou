import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import Testing

@Test func remoteDeviceDirectoryConnectionCanMoveToAnotherDevice() async throws {
  let destination = UUID()
  let connectionID = UUID()
  let requests = Mutex<[String]>([])
  let fixture = ChatHTTPFixture { request in
    let path = try #require(request.url?.path)
    requests.withLock { $0.append("\(request.httpMethod ?? "") \(path)") }
    if request.httpMethod == "PUT" { return ChatHTTPResponse(status: 204, body: "") }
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

  let movePath = "/api/remote-devices/\(destination.uuidString.lowercased())/connections/ssh"
  let recorded = requests.withLock { $0 }
  #expect(
    recorded == [
      "GET /api/remote-devices/directory",
      "PUT \(movePath)/\(connectionID.uuidString.lowercased())"
    ])
}
