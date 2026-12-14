import Foundation
import Network
import XCTest

@testable import OkouCore

final class ScreenSharingTests: XCTestCase {
  func testChecksTheScreenSharingGreetingBeforeReportingAvailability() async throws {
    let server = Process()
    let output = Pipe()
    server.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
    server.arguments = [
      "-u", "-c",
      #"""
      import socket
      with socket.socket() as listener:
          listener.bind(("127.0.0.1", 0))
          listener.listen()
          listener.settimeout(10)
          print(listener.getsockname()[1], flush=True)
          for greeting in (b"RFB 003.889\n", b"HTTP/1.1 200", b""):
              with listener.accept()[0] as client:
                  client.sendall(greeting)
                  client.settimeout(5)
                  assert client.recv(1) == b""
      """#,
    ]
    server.standardOutput = output
    try server.run()
    defer {
      if server.isRunning {
        server.terminate()
        server.waitUntilExit()
      }
    }
    let line = String(decoding: output.fileHandleForReading.availableData, as: UTF8.self)
    let port = try XCTUnwrap(NWEndpoint.Port(line.trimmingCharacters(in: .whitespacesAndNewlines)))
    let sharing = await ScreenSharing.isAvailable(port: port)
    let otherService = await ScreenSharing.isAvailable(port: port)
    let silentService = await ScreenSharing.isAvailable(port: port)
    server.waitUntilExit()
    XCTAssertEqual(server.terminationStatus, 0)
    XCTAssertTrue(sharing)
    XCTAssertFalse(otherService)
    XCTAssertFalse(silentService)
  }
}
