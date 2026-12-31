import ChatData
import ChatDataTestSupport
import XCTest

private let controlPath = "/api/remote-devices/\(fixtureRun)/service-access"
private let directoryPath = "/api/remote-devices/directory"

@MainActor
final class ServiceAccessTests: XCTestCase {
  func testStoppingNetworkSharingDoesNotRevokeOtherComputerServices() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("PUT", controlPath)
      return .init(status: 204, body: "")
    }
    let id = try XCTUnwrap(UUID(uuidString: fixtureRun))
    try await ChatRemoteDevices(client: api.client).stopNetworkAccess(deviceID: id)
    XCTAssertEqual(
      try trace.single().fields(),
      .object(["service": .string("forward"), "action": .string("ask")]))
  }

  func testCancellingIdentityVerificationSendsNoControlGrant() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("GET", "/api/org/reverification")
      return try .init(json: ["required": true])
    }
    let client = APIClient(
      baseURL: api.baseURL, clientVersion: api.clientVersion, session: api.session,
      reverify: { throw CancellationError() }, bearerToken: { "local-test-session" })
    do {
      let id = try XCTUnwrap(UUID(uuidString: fixtureRun))
      try await ChatRemoteDevices(client: client).setControl(.always, deviceID: id)
      XCTFail("Grant succeeded after cancellation")
    } catch is CancellationError {
      XCTAssertEqual(try trace.single().url?.path, "/api/org/reverification")
    }
  }

  func testAndroidComputerCapabilitiesFollowAdvertisedFlags() throws {
    let basicData = Data(
      """
      {"id":"\(fixtureRun)","displayName":"Pixel","supportsTunnelV3":true,"serviceSessions":true,
       "connections":[{"id":"\(fixtureRun)","kind":"android","displayName":"Pixel"}]}
      """.utf8)
    let basic = ChatComputer(
      device: try JSONDecoder().decode(ChatRemoteDevice.self, from: basicData))
    XCTAssertTrue(basic.isAndroid)
    XCTAssertFalse(basic.supports(.desktop))
    XCTAssertFalse(basic.supports(.terminal))
    XCTAssertFalse(basic.supportsResources)

    let capableData = Data(
      """
      {"id":"\(fixtureRun)","displayName":"Pixel","supportsTunnelV3":true,"serviceSessions":true,
       "supportsResources":true,
       "connections":[{"id":"\(fixtureRun)","kind":"android","displayName":"Pixel",
         "supportsTerminal":true,"supportsRemoteDesktop":true}]}
      """.utf8)
    let capable = ChatComputer(
      device: try JSONDecoder().decode(ChatRemoteDevice.self, from: capableData))
    XCTAssertTrue(capable.isAndroid)
    XCTAssertTrue(capable.supports(.desktop))
    XCTAssertTrue(capable.supports(.terminal))
    XCTAssertTrue(capable.supportsResources)
  }
}
