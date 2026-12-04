import Foundation

public struct CommandTimeoutFailure: Equatable, Sendable {
    public let code: String
    public let message: String

    public init(code: String, message: String) {
        self.code = code
        self.message = message
    }
}

public struct CommandTimeoutPolicy: Equatable, Sendable {
    public let timeoutSeconds: TimeInterval

    public init(timeoutSeconds: TimeInterval) {
        self.timeoutSeconds = timeoutSeconds
    }

    public static let computerUse = CommandTimeoutPolicy(timeoutSeconds: 10)
    // A permission read only asks macOS for two flags. Answer well before the
    // Desktop's 10s refresh deadline so a stalled system query is reported as
    // such instead of as a helper that never responded.
    public static let permissionState = CommandTimeoutPolicy(timeoutSeconds: 3)

    public static func forCommand(kind: String?) -> CommandTimeoutPolicy {
        kind == permissionStateKind ? .permissionState : .computerUse
    }

    public func failure(kind: String?) -> CommandTimeoutFailure {
        if kind == permissionStateKind {
            return CommandTimeoutFailure(
                code: "permission_check_unresponsive",
                message: "macOS did not answer the Computer Use permission check within \(formatTimeout(timeoutSeconds)); no action was started."
            )
        }
        let commandDescription: String
        if let kind, !kind.isEmpty {
            commandDescription = "Native Computer Use command \(kind)"
        } else {
            commandDescription = "Native Computer Use command"
        }
        return CommandTimeoutFailure(
            code: "target_app_unresponsive",
            message: "\(commandDescription) timed out after \(formatTimeout(timeoutSeconds)); the target app may be unresponsive."
        )
    }
}

private let permissionStateKind = "permissions.state"

private func formatTimeout(_ seconds: TimeInterval) -> String {
    if seconds.rounded() == seconds {
        return "\(Int(seconds))s"
    }
    return "\(seconds)s"
}
