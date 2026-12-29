import XCTest

@testable import OkouCore

final class DesktopUpdateProbeTests: XCTestCase {
  func testLaunchAndWakeShareOneSixHourSchedule() {
    let launch = ContinuousClock.now
    let sixHours = Duration.seconds(21_600)
    var probe = DesktopUpdateProbe()
    XCTAssertTrue(probe.beginIfDue(at: launch))
    XCTAssertFalse(probe.beginIfDue(at: launch + sixHours))
    XCTAssertNil(probe.finish(owner: nil))
    XCTAssertFalse(probe.beginIfDue(at: launch + sixHours - .seconds(1)))
    XCTAssertTrue(probe.beginIfDue(at: launch + sixHours))
    XCTAssertNil(probe.finish(owner: nil))

    let wake = launch + .seconds(86_400)
    XCTAssertTrue(probe.beginIfDue(at: wake))
    XCTAssertNil(probe.finish(owner: nil))
    XCTAssertFalse(probe.beginIfDue(at: wake))
    XCTAssertEqual(probe.nextCheck, wake + sixHours)
  }

  func testLocalCheckKeepsConfirmationAndRunsOnceAfterProbe() {
    let owner = DesktopSessionIdentity(userId: "u", sessionId: "s", organizationId: "org")
    var probe = DesktopUpdateProbe()
    XCTAssertFalse(probe.deferIfProbing(.local))
    XCTAssertTrue(probe.beginIfDue())
    XCTAssertTrue(probe.deferIfProbing(.remote(owner)))
    XCTAssertTrue(probe.deferIfProbing(.local))
    XCTAssertTrue(probe.deferIfProbing(.remote(owner)))
    XCTAssertEqual(probe.finish(owner: owner), .local)
    XCTAssertNil(probe.finish(owner: owner))
  }

  func testDeferredRemoteUpdateRequiresTheSameOwnerAndWorkspace() {
    let owner = DesktopSessionIdentity(userId: "u", sessionId: "s", organizationId: "org")
    let other = DesktopSessionIdentity(userId: "u", sessionId: "s", organizationId: "other")
    for current in [owner, other, nil] {
      var probe = DesktopUpdateProbe()
      XCTAssertTrue(probe.beginIfDue())
      XCTAssertTrue(probe.deferIfProbing(.remote(owner)))
      XCTAssertEqual(probe.finish(owner: current), current == owner ? .remote(owner) : nil)
    }
  }
}
