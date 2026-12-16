import AppKit
import ClerkKit
import OkouCore

extension ClerkSessionSource {
  static func reverifyAccess(for identity: DesktopSessionIdentity?) async throws {
    guard let identity, let session = Clerk.shared.session else { throw CancellationError() }
    func checkSession() throws {
      try Task.checkCancellation()
      guard let active = Clerk.shared.session, active.status == .active,
        active.id == identity.sessionId, active.lastActiveOrganizationId == identity.organizationId
      else { throw CancellationError() }
    }
    try checkSession()
    var verification = try await session.startVerification(
      level: session.user?.twoFactorEnabled == true ? .secondFactor : .firstFactor)
    let unavailable = DesktopFailure(
      "verification_unavailable", "Use Okou on the web to verify your identity and change Agent access.")

    func input(_ message: String, password: Bool = false) async throws -> String {
      try checkSession()
      let value = await promptForAccess(message, password: password)
      try checkSession()
      guard let value, !value.isEmpty else { throw CancellationError() }
      return value
    }

    try checkSession()
    if verification.status == .needsFirstFactor {
      let factors = verification.supportedFirstFactors ?? []
      if factors.contains(where: { $0.strategy == .password }) {
        let password = try await input("Enter your Okou password.", password: true)
        verification = try await session.verifyWithPassword(password)
      } else if let email = factors.first(where: { $0.strategy == .emailCode })?.emailAddressId {
        try await session.sendEmailCode(emailAddressId: email)
        let code = try await input("Enter the code sent to your email.")
        verification = try await session.verifyWithEmailCode(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendPhoneCode(phoneNumberId: phone)
        let code = try await input("Enter the code sent to your phone.")
        verification = try await session.verifyWithPhoneCode(code: code)
      } else {
        throw unavailable
      }
    }
    try checkSession()
    if verification.status == .needsSecondFactor {
      let factors = verification.supportedSecondFactors ?? []
      if factors.contains(where: { $0.strategy == .totp }) {
        let code = try await input("Enter the code from your authenticator app.")
        verification = try await session.verifyWithTOTP(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendMfaPhoneCode(phoneNumberId: phone)
        let code = try await input("Enter the code sent to your phone.")
        verification = try await session.verifyWithMfaPhoneCode(code: code)
      } else {
        throw unavailable
      }
    }
    try checkSession()
    guard verification.status == .complete else { throw unavailable }
  }

  private static func promptForAccess(_ message: String, password: Bool) async -> String? {
    // The menu bar can initiate a grant without an open window. Let the main queue
    // keep processing host and session events while the app-modal alert is open.
    await withCheckedContinuation { continuation in
      RunLoop.main.perform {
        MainActor.assumeIsolated {
          let alert = NSAlert()
          alert.messageText = "Verify your identity to change Agent access"
          alert.informativeText = message
          let field = NSSecureTextField(frame: NSRect(x: 0, y: 0, width: 300, height: 24))
          field.placeholderString = password ? "Password" : "Verification code"
          field.contentType = password ? .password : .oneTimeCode
          alert.accessoryView = field
          alert.window.initialFirstResponder = field
          alert.addButton(withTitle: "Verify")
          alert.addButton(withTitle: "Cancel").keyEquivalent = "\u{1b}"
          NSApp.activate()
          let accepted = alert.runModal() == .alertFirstButtonReturn
          continuation.resume(returning: accepted ? field.stringValue : nil)
        }
      }
    }
  }
}
