import ChatData
import ChatDataTestSupport
import XCTest

private let controlPath = "/api/remote-devices/\(fixtureRun)/service-access"
private let directoryPath = "/api/remote-devices/directory"

private func workstation(_ req: URLRequest) throws -> ChatHTTPResponse {
  try req.require("GET", directoryPath)
  guard req.value(forHTTPHeaderField: "X-Okou-Service-Access") == "1" else {
    throw URLError(.unsupportedURL)
  }
  return .init(
    body: """
      {"devices":[{"id":"\(fixtureRun)","displayName":"Desk","connections":[],"services":[{"service":"exec","action":"ask"},{"service":"forward","action":"allow","expiresAt":"\(fixtureDate)"}],"accessDurations":["1h","7d"]}]}
      """)
}

@MainActor
final class ServiceAccessTests: XCTestCase {
  private func approval(_ api: ChatHTTPFixture, service: String) throws
    -> ChatRemoteDeviceApprovalAction
  {
    let path =
      "/chats/\(fixtureThread)?remoteConnectionApproval=\(fixtureRun)&actionId=\(eventIdentity(3))&reason=Open+notes&remoteService=\(service)"
    return try XCTUnwrap(
      ChatRemoteDeviceApprovalAction.parse(path, webURL: api.baseURL, threadID: fixtureThread))
  }

  func testAccessToTheNetworkDoesNotAuthorizeKeyboardControl() async throws {
    let api = ChatHTTPFixture.api { try workstation($0) }
    let list = try await ChatRemoteDevices(client: api.client).list()
    let pc = try XCTUnwrap(list.first)
    let when = try Date("2026-09-17T09:59:59Z", strategy: .iso8601)
    XCTAssertTrue(pc.hasAccess(for: try approval(api, service: "forward"), at: when))
    XCTAssertFalse(pc.hasAccess(for: try approval(api, service: "desktop"), at: when))
    XCTAssertFalse(pc.hasNetworkAccess(at: when.addingTimeInterval(1)))
  }

  func testTheDeviceCanLimitTheDurationOfAnApproval() async throws {
    let trace = RequestEvidence()
    let api = trace.server { try workstation($0) }
    let service = ChatRemoteDevices(client: api.client)
    let devices = try await service.list()
    let action = try approval(api, service: "control")
    XCTAssertEqual(action.choices(in: devices), [.oneHour, .sevenDays])
    do {
      try await service.approve(action, on: XCTUnwrap(devices.first), duration: .always)
      XCTFail("Unlimited grant escaped device policy")
    } catch { XCTAssertEqual((error as? URLError)?.code, .noPermissionsToReadFile) }
    XCTAssertEqual(try trace.single().httpMethod, "GET")
  }

  func testApprovingAFileRequestCarriesTheOriginatingThreadAndChosenLifetime() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.httpMethod == "GET" { return try workstation(req) }
      try req.require("PUT", controlPath)
      return .init(status: 204, body: "")
    }
    let service = ChatRemoteDevices(client: api.client)
    let devices = try await service.list()
    let action = try approval(api, service: "fs")
    try await service.approve(action, on: XCTUnwrap(devices.first), duration: .sevenDays)
    let grant = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(grant["threadId"]?.string?.lowercased(), fixtureThread)
    XCTAssertEqual(grant["service"]?.string, "control")
    XCTAssertEqual(grant["expiresIn"]?.string, "7d")
    XCTAssertEqual(grant["action"]?.string, "approve")
  }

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

  func testShellCardWithAForeignCallbackCanBeRecognizedButCannotBeApproved() throws {
    let origin = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let link =
      "/computer-use/shell/authorize/\(fixtureRun)?callbackPrompt=continue&threadId=\(newThread)"
    let card = try XCTUnwrap(
      ChatComputerAuthorizationAction.parse(link, webURL: origin, threadID: fixtureThread))
    XCTAssertEqual(card.kind, .shell)
    XCTAssertFalse(card.isValid)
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
