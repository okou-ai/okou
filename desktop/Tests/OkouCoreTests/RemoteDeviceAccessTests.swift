import Foundation
import XCTest

@testable import OkouCore

final class RemoteDeviceAccessTests: XCTestCase {
  func testDirectKindsKeepStandaloneAccessAndExcludePhones() throws {
    let data = Data(
      """
      {"devices":[
        {"id":"node","displayName":"Build","accessAllowed":false,"accessExpiresAt":null,
         "connections":[{"id":"node","kind":"standalone","displayName":"Build","lastSeenAt":null}]},
        {"id":"phone","displayName":"Pixel","accessAllowed":false,"accessExpiresAt":null,
         "connections":[{"id":"phone","kind":"android","displayName":"Pixel","lastSeenAt":null}]}
      ]}
      """.utf8)
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: data)
    XCTAssertEqual(
      RemoteDeviceAccessState.from(directory: directory, deviceId: "node")?.displayName, "Build")
    XCTAssertNil(RemoteDeviceAccessState.from(directory: directory, deviceId: "phone"))
  }

  func testFormatRemainingUsesCalmAdaptiveUnits() {
    XCTAssertNil(RemoteDeviceAccessState.formatRemaining(0))
    XCTAssertNil(RemoteDeviceAccessState.formatRemaining(-10))
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(1), "<1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(59.9), "<1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(60), "1m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(54 * 60), "54m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3599), "1h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3600), "1h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(3594), "59m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(84 * 60), "1h 24m")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(2 * 3600 - 1), "2h")
    XCTAssertEqual(RemoteDeviceAccessState.formatRemaining(24 * 3600), "24h")
  }

  func testNextRefreshDelayAdvancesToEachBoundaryAndExpiry() throws {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "dev-1", displayName: "lisa",
      services: [.init(service: .exec, action: .allow, expiresAt: now.addingTimeInterval(3600).ISO8601Format())])

    // Starts at "1h", transitions to "59m" after the 5s grace window.
    let firstDelay = try XCTUnwrap(state.nextRefreshDelay(at: now))
    XCTAssertEqual(firstDelay, 5.1, accuracy: 0.05)
    let afterFirst = now.addingTimeInterval(firstDelay)
    XCTAssertEqual(state.accessLabel(at: afterFirst), "59m left")

    // Final minute wakes immediately after expiry to transition to .off.
    let nearExpiry = now.addingTimeInterval(3600 - 30)
    XCTAssertEqual(state.accessLabel(at: nearExpiry), "<1m left")
    let finalDelay = try XCTUnwrap(state.nextRefreshDelay(at: nearExpiry))
    XCTAssertEqual(finalDelay, 30.1, accuracy: 0.05)
    XCTAssertEqual(state.phase(at: nearExpiry.addingTimeInterval(finalDelay)), .off)
  }

  func testPartialControlIsNotShownAsAllowed() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let expiry = now.addingTimeInterval(30).ISO8601Format()
    let commands = ServicePolicy(service: .exec, action: .allow, expiresAt: expiry)
    let files = ServicePolicy(service: .fs, action: .deny, expiresAt: nil)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac",
      services: [commands, files, .init(service: .desktop, action: .ask, expiresAt: nil)])
    XCTAssertEqual(state.menuItemTitle(at: now), "Agent access · Access still active")
    let expired = now.addingTimeInterval(30)
    XCTAssertEqual(state.phase(at: expired), .off)
    XCTAssertEqual(state.menuItemTitle(at: expired), "Agent access · Blocked")
  }

  func testTrayReevaluatesMixedDeadlinesAfterSleep() throws {
    let start = try XCTUnwrap(RemoteDeviceAccessState.parseISO8601("2030-01-01T00:00:00Z"))
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac",
      services: [
        .init(service: .exec, action: .allow, expiresAt: "2030-01-01T00:03:00Z"),
        .init(service: .fs, action: .allow, expiresAt: "2030-01-01T00:01:00.500Z"),
      ])
    let first = start.addingTimeInterval(60.5)
    let last = start.addingTimeInterval(180)
    let initial = state.presentation(at: start)
    XCTAssertEqual(initial.phase, .timed(expiresAt: first, remaining: 60.5, label: "1m"))
    XCTAssertEqual(initial.menuItemTitle, "Agent access · 1m left")

    let partial = state.presentation(at: first)
    XCTAssertEqual(partial.phase, .timed(expiresAt: last, remaining: 119.5, label: "2m"))
    XCTAssertEqual(partial.menuItemTitle, "Agent access · Access still active")
    let expired = state.presentation(at: last)
    XCTAssertEqual(expired.phase, .off)
    XCTAssertEqual(expired.menuItemTitle, "Agent access · Ask every time")
    XCTAssertNil(state.nextRefreshDelay(at: last))
  }

  func testMalformedDeadlineDoesNotGrantPermanentAccess() {
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac",
      services: [.init(service: .exec, action: .allow, expiresAt: "invalid")])
    let presentation = state.presentation(at: Date(timeIntervalSince1970: 1_700_000_000))
    XCTAssertEqual(presentation.phase, .off)
    XCTAssertEqual(presentation.label, "Ask every time")
  }

  func testTrayFollowsActiveControlDeadlinesWithoutCountingForward() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac",
      services: [
        .init(service: .exec, action: .allow, expiresAt: nil),
        .init(service: .fs, action: .allow,
              expiresAt: now.addingTimeInterval(3600).ISO8601Format()),
        .init(service: .forward, action: .allow,
              expiresAt: now.addingTimeInterval(60).ISO8601Format()),
      ])
    XCTAssertEqual(state.accessLabel(at: now), "1h left")
    XCTAssertEqual(state.accessLabel(at: now.addingTimeInterval(60)), "59m left")
    XCTAssertEqual(state.phase(at: now.addingTimeInterval(3600)), .always)
    XCTAssertEqual(state.accessLabel(at: now.addingTimeInterval(3600)), "Access still active")
  }

  func testForwardAloneDoesNotLightTheTrayOrEnableControl() {
    let now = Date(timeIntervalSince1970: 1_700_000_000)
    let state = RemoteDeviceAccessState(
      deviceId: "mac", displayName: "Mac",
      services: [
        .init(service: .exec, action: .ask, expiresAt: nil),
        .init(service: .forward, action: .allow, expiresAt: nil),
      ])
    XCTAssertEqual(state.menuItemTitle(at: now), "Agent access · Ask every time")
    XCTAssertEqual(state.phase(at: now), .off)
  }

  func testTeamLimitFiltersTheComputerMenuWithoutRemovingRevocation() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":false,"accessExpiresAt":null,
      "accessDurations":["1h","24h","7d","14d"],
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null}],
      "services":[{"service":"exec","action":"ask","expiresAt":null}]}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, deviceId: "mac"))
    XCTAssertEqual(state.serviceOptions, [.ask, .hour, .day, .week, .twoWeeks, .deny])
    XCTAssertEqual(ServiceAccessOption.twoWeeks.requestBody(),
      .object(["service": .string("control"), "action": .string("allow"), "expiresIn": .string("14d")]))
  }

  func testBatchAccessKeepsIndividualDeadlinesAndDenials() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":true,"accessExpiresAt":null,
      "batchAccess":true,
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null}],
      "services":[{"service":"exec","action":"allow","expiresAt":"2030-01-01T00:00:00Z"},
      {"service":"fs","action":"deny","expiresAt":null}],
      "resourcePolicy":{"action":"allow","expiresAt":null}}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, deviceId: "mac"))
    let expiry = try XCTUnwrap(RemoteDeviceAccessState.parseISO8601("2030-01-01T00:00:00Z"))
    XCTAssertEqual(state.menuItemTitle(at: expiry.addingTimeInterval(-60)), "Agent access · Access still active")
    XCTAssertEqual(state.accessLabel(at: expiry), "Access still active")
    XCTAssertEqual(ServiceAccessOption.hour.requestBody(),
      .object(["service": .string("control"), "action": .string("allow"), "expiresIn": .string("1h")]))
  }

  func testResourcePolicyIsIndependentOfFileAccess() throws {
    let json = """
      {"devices":[{"id":"mac","displayName":"Mac","accessAllowed":true,"accessExpiresAt":null,
      "connections":[{"id":"mac","kind":"desktop","displayName":"Mac","lastSeenAt":null}],
      "services":[{"service":"fs","action":"allow","expiresAt":null}],
      "resourcePolicy":{"action":"deny","expiresAt":null}}]}
      """
    let directory = try JSONDecoder().decode(RemoteDeviceDirectory.self, from: Data(json.utf8))
    let state = try XCTUnwrap(RemoteDeviceAccessState.from(directory: directory, deviceId: "mac"))
    XCTAssertEqual(
      state.services,
      [
        ServicePolicy(service: .fs, action: .allow, expiresAt: nil),
        ServicePolicy(service: .resources, action: .deny, expiresAt: nil),
      ])
  }

  func testDirectoryLookupMatchesTheComputerByDeviceId() {
    let directory = RemoteDeviceDirectory(devices: [
      .init(
        id: "phone", displayName: "Pixel", accessAllowed: false, accessExpiresAt: nil,
        connections: [
          .init(
            id: "phone", kind: .android, displayName: "Pixel", lastSeenAt: nil)
        ]),
      .init(
        id: "dev-unknown", displayName: "box", accessAllowed: true, accessExpiresAt: nil,
        connections: [
          .init(
            id: "dev-unknown", kind: .init(rawValue: "unknown"), displayName: "box", lastSeenAt: nil)
        ]),
      .init(
        id: "dev-mac", displayName: "lisa", accessAllowed: true,
        accessExpiresAt: "2026-12-10T15:00:00.000Z",
        connections: [
          .init(
            id: "dev-mac", kind: .desktop, displayName: "lisa", lastSeenAt: nil)
        ], services: [.init(service: .exec, action: .allow, expiresAt: "2026-12-10T15:00:00.000Z")]),
    ])

    let found = RemoteDeviceAccessState.from(directory: directory, deviceId: "dev-mac")
    XCTAssertEqual(found?.deviceId, "dev-mac")
    XCTAssertEqual(found?.displayName, "lisa")
    XCTAssertEqual(found?.services.first?.action, .allow)
    XCTAssertNil(RemoteDeviceAccessState.from(directory: directory, deviceId: "phone"))
    XCTAssertNil(RemoteDeviceAccessState.from(directory: directory, deviceId: "dev-unknown"))
    XCTAssertNil(RemoteDeviceAccessState.from(directory: directory, deviceId: "host-missing"))
  }
}
