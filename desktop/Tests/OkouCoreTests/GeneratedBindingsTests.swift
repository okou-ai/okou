import Foundation
import XCTest

@testable import OkouCore

final class GeneratedBindingsTests: XCTestCase {
  private func decode<Value: Decodable>(_ type: Value.Type, _ json: String) throws -> Value {
    try APIResponse(status: 200, data: Data(json.utf8), body: .null, retryAfter: nil).decode(type)
  }

  func testConstantsMatchTheContractWireValues() {
    XCTAssertEqual(ApiConstants.clientTypeHeader, "X-Client-Type")
    XCTAssertEqual(ApiConstants.clientVersionHeader, "X-Client-Version")
    XCTAssertEqual(ApiConstants.clientSessionIdHeader, "X-Client-Session-Id")
    XCTAssertEqual(ApiConstants.clientRequestIdHeader, "X-Client-Request-Id")
    XCTAssertEqual(ApiConstants.clientTypeDesktop, "Desktop")
    XCTAssertEqual(ApiConstants.clientForceUpgradeStatus, 426)
    XCTAssertEqual(ApiConstants.desktopUpdateLineOkou, "ai-okou-desktop")
    XCTAssertEqual(ApiConstants.computerUseWorkspacesChangedEvent, "workspacesChanged")
    XCTAssertEqual(ApiConstants.computerUseAccessChangedEvent, "accessChanged")
  }

  func testRoutesResolveAgainstTheAPIOriginWithEncodedSegments() throws {
    let base = URL(string: "https://api.example.test")!
    XCTAssertEqual(ApiRoutes.computerUseHostRegister.method, "POST")
    XCTAssertEqual(
      try APIClient.url(for: ApiRoutes.computerUseHostRegister, baseURL: base).absoluteString,
      "https://api.example.test/api/computer-use/hosts/register")
    XCTAssertEqual(
      try APIClient.url(
        for: ApiRoutes.computerUseHostWorkspaceSkills(hostId: "host 1", workspaceId: "a/b"),
        baseURL: base
      ).absoluteString,
      "https://api.example.test/api/computer-use/hosts/host%201/workspaces/a%2Fb/skills")
    XCTAssertEqual(
      ApiRoutes.computerUseHostStop(hostId: "é%?#").path,
      "/api/computer-use/hosts/%C3%A9%25%3F%23/stop")
    XCTAssertEqual(ApiRoutes.desktopCompatibility.method, "GET")
    XCTAssertEqual(
      ApiRoutes.desktopProductDmgDownload(
        product: ApiConstants.desktopUpdateLineOkou, channel: "stable", platform: "darwin",
        arch: "arm64"
      ).path, "/api/desktop/updates/ai-okou-desktop/stable/darwin/arm64/dmg")
    XCTAssertEqual(ApiRoutes.platformRealtimeToken.path, "/api/realtime/token")
    XCTAssertEqual(ApiRoutes.platformRealtimeJwt.method, "GET")
    XCTAssertEqual(ApiRoutes.platformRealtimeJwt.path, "/api/realtime/token")
    XCTAssertEqual(ApiRoutes.authMe.path, "/api/auth/me")
    XCTAssertEqual(ApiRoutes.org.path, "/api/org")
    XCTAssertEqual(ApiRoutes.featureSwitches.path, "/api/feature-switches")
    XCTAssertEqual(
      ApiRoutes.enabledFeatureSwitches.path, "/api/feature-switches/enabled")
    XCTAssertEqual(ApiRoutes.remoteDevicesDirectory.method, "GET")
    XCTAssertEqual(ApiRoutes.remoteDevicesDirectory.path, "/api/remote-devices/directory")
    XCTAssertEqual(ApiRoutes.remoteDeviceSetAccess(deviceId: "dev 1").method, "PUT")
    XCTAssertEqual(
      ApiRoutes.remoteDeviceSetAccess(deviceId: "dev 1").path,
      "/api/remote-devices/dev%201/access")
    XCTAssertEqual(ApiRoutes.personalModelProviderUpsert.method, "POST")
    XCTAssertEqual(ApiRoutes.personalModelProviderUpsert.path, "/api/me/model-providers")
  }

  func testPublishedHostResponsesDecodeForRendezvous() throws {
    let registration = try decode(
      ComputerUseHostRegistration.self,
      #"""
      {
        "hostId":"00000000-0000-0000-0000-000000000001","connectionGeneration":3,
        "rendezvous":true,"livenessMode":"presence","presenceOnly":true,
        "commandNotifications":{"channelName":"host-channel","eventName":"commandsChanged"}
      }
      """#)
    XCTAssertTrue(registration.rendezvous)
    XCTAssertEqual(registration.connectionGeneration, 3)
    let state = try decode(
      ComputerUseHostState.self, #"{"ok":true,"hostId":"host","hasPendingCommands":false}"#)
    XCTAssertTrue(state.ok)
  }

  func testRegistrationDecodesRendezvous() throws {
    let registration = try decode(
      ComputerUseHostRegistration.self,
      #"{"hostId":"00000000-0000-0000-0000-000000000001","connectionGeneration":3,"#
        + #""rendezvous":true}"#)
    XCTAssertEqual(registration.connectionGeneration, 3)
    XCTAssertTrue(registration.rendezvous)
  }

  func testStateAndUpgradeRequiredDecode() throws {
    let state = try decode(
      ComputerUseHostState.self, #"{"ok":true,"hostId":"host"}"#)
    XCTAssertTrue(state.ok)
    let upgrade = try decode(
      DesktopUpgradeRequired.self,
      #"{"error":{"code":"DESKTOP_UPDATE_REQUIRED","message":"Update"},"#
        + #""minimumSupportedVersion":"0.51.0"}"#)
    XCTAssertEqual(upgrade.minimumSupportedVersion, "0.51.0")
    XCTAssertEqual(upgrade.error.code, "DESKTOP_UPDATE_REQUIRED")
  }

  func testCompatibilityPolicyAndIdentityResponsesDecode() throws {
    XCTAssertNil(
      try decode(DesktopCompatibilityPolicy.self, #"{"minimumSupportedVersion":null}"#)
        .minimumSupportedVersion)
    XCTAssertEqual(
      try decode(DesktopCompatibilityPolicy.self, #"{"minimumSupportedVersion":"0.51.0"}"#)
        .minimumSupportedVersion, "0.51.0")
    let user = try decode(
      AuthenticatedUser.self, #"{"userId":"user_1","email":"a@b.test","orgId":null}"#)
    XCTAssertNil(user.orgId)
    XCTAssertNil(user.sessionId)
    let workspace = try decode(
      CurrentOrganization.self, #"{"id":"org_1","name":"Okou","role":"owner"}"#)
    XCTAssertEqual(workspace.role, CurrentOrganization.Role(rawValue: "owner"))
    XCTAssertNil(workspace.tier)
    let switches = try decode(
      FeatureSwitches.self, #"{"switches":{},"effectiveSwitches":{"_debug":true}}"#)
    XCTAssertEqual(switches.effectiveSwitches["_debug"], true)
    let enabledSwitches = try decode(
      EnabledFeatureSwitches.self, #"{"enabled":["_debug","desktopShell"]}"#)
    XCTAssertEqual(enabledSwitches.enabled, ["_debug", "desktopShell"])
    let failure = try decode(ApiError.self, #"{"error":{"code":"CONFLICT","message":"Done"}}"#)
    XCTAssertEqual(failure.error.code, "CONFLICT")
    let upsert = try decode(
      PersonalModelProviderUpsertResult.self,
      #"""
      {
        "provider": {
          "id": "00000000-0000-0000-0000-000000000001",
          "type": "antigravity",
          "framework": "claude-code",
          "accountEmail": "member@example.test",
          "planType": "Google AI Pro",
          "needsReconnect": false,
          "lastRefreshErrorCode": null,
          "createdAt": "2026-01-01T00:00:00.000Z",
          "updatedAt": "2026-01-01T00:00:00.000Z"
        },
        "created": true
      }
      """#)
    XCTAssertTrue(upsert.created)
    XCTAssertEqual(upsert.provider.id, "00000000-0000-0000-0000-000000000001")
    XCTAssertEqual(upsert.provider.type, .antigravity)
    XCTAssertEqual(upsert.provider.accountEmail, "member@example.test")
    XCTAssertEqual(upsert.provider.planType, "Google AI Pro")
  }

  func testDecodeFailuresNameTheMissingField() {
    XCTAssertThrowsError(try decode(ComputerUseHostState.self, #"{"ok":true}"#)) { error in
      XCTAssertEqual((error as? DesktopFailure)?.code, "invalid_response")
      XCTAssertTrue((error as? DesktopFailure)?.message.contains("missing hostId") == true)
    }
  }

  func testRequiredNullableFieldsRejectAMissingKeyButAcceptNull() throws {
    XCTAssertThrowsError(try decode(DesktopCompatibilityPolicy.self, "{}")) { error in
      XCTAssertTrue(
        (error as? DesktopFailure)?.message.contains("missing minimumSupportedVersion") == true)
    }
    XCTAssertThrowsError(
      try decode(AuthenticatedUser.self, #"{"userId":"user_1","email":"a@b.test"}"#))
    let encoded = try JSONEncoder().encode(DesktopCompatibilityPolicy(minimumSupportedVersion: nil))
    XCTAssertEqual(String(decoding: encoded, as: UTF8.self), #"{"minimumSupportedVersion":null}"#)
  }
}
