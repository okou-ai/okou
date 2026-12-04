import Testing

@testable import ComputerUseHelperCore

struct CommandTimeoutPolicyTests {
    @Test
    func includesCommandKindInFailureMessage() {
        let failure = CommandTimeoutPolicy(timeoutSeconds: 10).failure(kind: "app.state")

        #expect(failure.code == "target_app_unresponsive")
        #expect(failure.message == "Native Computer Use command app.state timed out after 10s; the target app may be unresponsive.")
    }

    @Test
    func handlesMissingCommandKind() {
        let failure = CommandTimeoutPolicy(timeoutSeconds: 2.5).failure(kind: nil)

        #expect(failure.code == "target_app_unresponsive")
        #expect(failure.message == "Native Computer Use command timed out after 2.5s; the target app may be unresponsive.")
    }

    @Test
    func answersPermissionReadsBeforeTheDesktopRefreshDeadline() {
        let policy = CommandTimeoutPolicy.forCommand(kind: "permissions.state")
        let failure = policy.failure(kind: "permissions.state")

        #expect(policy.timeoutSeconds == 3)
        #expect(failure.code == "permission_check_unresponsive")
        #expect(failure.message == "macOS did not answer the Computer Use permission check within 3s; no action was started.")
    }

    @Test
    func keepsTheCommandWatchdogForOtherKinds() {
        for kind in ["app.state", "permissions.request_accessibility", "unsupported.test", nil] {
            #expect(CommandTimeoutPolicy.forCommand(kind: kind) == .computerUse)
        }
    }
}
