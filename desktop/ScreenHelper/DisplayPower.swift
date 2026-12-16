import CoreGraphics
import Foundation
import IOKit.pwr_mgt

// Each capture helper owns its assertions. macOS also drops them if the Node
// terminates the helper before normal stream teardown.
@MainActor
struct DisplayPower {
  var asleep = { CGDisplayIsAsleep(CGMainDisplayID()) != 0 }
  var wake: () -> IOPMAssertionID? = {
    var id: IOPMAssertionID = 0
    let result = IOPMAssertionDeclareUserActivity(
      "Okou Remote Desktop" as CFString, kIOPMUserActiveRemote, &id)
    return result == kIOReturnSuccess ? id : nil
  }
  var preventSleep: () -> IOPMAssertionID? = {
    var id: IOPMAssertionID = 0
    let result = IOPMAssertionCreateWithName(
      kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString,
      IOPMAssertionLevel(kIOPMAssertionLevelOn), "Okou Remote Desktop" as CFString, &id)
    return result == kIOReturnSuccess ? id : nil
  }
  var release: (IOPMAssertionID) -> Void = { IOPMAssertionRelease($0) }

  func withAwakeDisplay<Display>(
    find: @MainActor () async throws -> Display?,
    capture: @MainActor (Display) async throws -> Void
  ) async throws {
    let activity = asleep() ? wake() : nil
    let hold = preventSleep()
    defer {
      if let hold { release(hold) }
      if let activity { release(activity) }
    }

    // ScreenCaptureKit can omit the main display while it powers up.
    let deadline = ContinuousClock.now + .seconds(5)
    while true {
      if let display = try await find() {
        try await capture(display)
        return
      }
      guard activity != nil, ContinuousClock.now < deadline else { return }
      try await Task.sleep(for: .milliseconds(100))
    }
  }
}
