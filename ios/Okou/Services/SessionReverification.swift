import ClerkKit
import UIKit

/// One challenge per workspace client, including concurrent batch approvals.
@MainActor
final class SessionReverification {
  private var active: Task<Void, Error>?

  func verify(_ authentication: AuthenticationService, scope: String) async throws {
    try Task.checkCancellation()
    guard authentication.scopeID == scope, let session = authentication.clerk?.session else {
      throw AuthenticationError.workspaceChanged
    }
    if let active {
      try await active.value
    } else if !session.checkAuthorization(reverification: .strict) {
      let task = Task {
        try await self.challenge(session)
        guard authentication.scopeID == scope else { throw AuthenticationError.workspaceChanged }
        guard try await session.getToken(.init(skipCache: true)) != nil else {
          throw AuthenticationError.signedOut
        }
      }
      active = task
      defer { active = nil }
      try await withTaskCancellationHandler {
        try await task.value
      } onCancel: {
        task.cancel()
      }
    }
    try Task.checkCancellation()
    guard authentication.scopeID == scope else { throw AuthenticationError.workspaceChanged }
  }

  private func challenge(_ session: Session) async throws {
    let verification = try await session.startVerification(
      level: session.user?.twoFactorEnabled == true ? .secondFactor : .firstFactor)
    let result: SessionVerification
    switch verification.status {
    case .needsFirstFactor:
      let factors = verification.supportedFirstFactors ?? []
      if let email = factors.first(where: { $0.strategy == .emailCode })?.emailAddressId {
        try await session.sendEmailCode(emailAddressId: email)
        let code = try await input(String(localized: "Check your email"))
        result = try await session.verifyWithEmailCode(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendPhoneCode(phoneNumberId: phone)
        let code = try await input(String(localized: "SMS verification code"))
        result = try await session.verifyWithPhoneCode(code: code)
      } else {
        throw AuthenticationError.verificationUnavailable
      }
    case .needsSecondFactor:
      let factors = verification.supportedSecondFactors ?? []
      if factors.contains(where: { $0.strategy == .totp }) {
        let code = try await input(String(localized: "Authenticator app code"))
        result = try await session.verifyWithTOTP(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendMfaPhoneCode(phoneNumberId: phone)
        let code = try await input(String(localized: "SMS verification code"))
        result = try await session.verifyWithMfaPhoneCode(code: code)
      } else {
        throw AuthenticationError.verificationUnavailable
      }
    case .complete: return
    default: throw AuthenticationError.verificationUnavailable
    }
    guard result.status == .complete else { throw AuthenticationError.verificationUnavailable }
  }

  private func input(_ title: String) async throws -> String {
    try Task.checkCancellation()
    guard
      var presenter = UIApplication.shared.connectedScenes
        .compactMap({ $0 as? UIWindowScene })
        .first(where: { $0.activationState == .foregroundActive })?.keyWindow?.rootViewController
    else { throw CancellationError() }
    while let next = presenter.presentedViewController { presenter = next }
    guard !presenter.isBeingDismissed, !(presenter is UIAlertController) else {
      throw CancellationError()
    }
    let prompt = UIAlertController(title: title, message: nil, preferredStyle: .alert)
    let (codes, continuation) = AsyncStream<String>.makeStream()
    prompt.addTextField { field in
      field.placeholder = String(localized: "Verification code")
      field.keyboardType = .numberPad
      field.textContentType = .oneTimeCode
    }
    prompt.addAction(
      UIAlertAction(title: String(localized: "Cancel"), style: .cancel) { _ in
        continuation.finish()
      })
    prompt.addAction(
      UIAlertAction(title: String(localized: "Verify and continue"), style: .default) {
        [weak prompt] _ in
        if let code = prompt?.textFields?.first?.text, !code.isEmpty {
          continuation.yield(code)
        }
        continuation.finish()
      })
    presenter.present(prompt, animated: true)
    defer {
      if Task.isCancelled { prompt.dismiss(animated: true) }
    }
    for await code in codes {
      try Task.checkCancellation()
      return code
    }
    throw CancellationError()
  }
}
