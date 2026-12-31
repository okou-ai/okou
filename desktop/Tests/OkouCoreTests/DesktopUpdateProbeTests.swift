import XCTest

@testable import OkouCore

final class DesktopUpdateProbeTests: XCTestCase {
  func testLaunchAndWakeShareOneDailySchedule() {
    let launch = ContinuousClock.now
    let day = Duration.seconds(86_400)
    var probe = DesktopUpdateProbe()
    XCTAssertTrue(probe.beginIfDue(at: launch))
    XCTAssertFalse(probe.beginIfDue(at: launch + day))
    XCTAssertNil(probe.finish(owner: nil))
    XCTAssertFalse(probe.beginIfDue(at: launch + day - .seconds(1)))
    XCTAssertTrue(probe.beginIfDue(at: launch + day))
    XCTAssertNil(probe.finish(owner: nil))

    let wake = launch + day * 3 + .seconds(1)
    XCTAssertTrue(probe.beginIfDue(at: wake))
    XCTAssertNil(probe.finish(owner: nil))
    XCTAssertFalse(probe.beginIfDue(at: wake))
    XCTAssertEqual(probe.nextCheck, wake + day)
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
