import ChatData
import ChatDataTestSupport
import ChatDomain
import ClerkKit
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class SignInDecisionTests: XCTestCase {
  private var completions = 0
  private func login(password: Bool = false, secondStep: Bool = false) async throws
    -> NativeAuthFlow
  {
    let issuer = try AuthenticationHTTPFixture()
    addTeardownBlock { await issuer.close() }
    issuer.state.withLock { $0.signedOut = true }
    let auth = try await issuer.authentication()
    let accounts = NativeAuthIdentityFixture(
      provider: issuer, requiresMFA: secondStep, supportsPassword: password)
    issuer.identityOverride.withLock { $0 = { try accounts.response($0) } }
    let flow = NativeAuthFlow(clerk: try XCTUnwrap(auth.clerk)) { [weak self] in
      self?.completions += 1
    }
    flow.email = "  returning@example.invalid  "
    return flow
  }

  func testDoubleContinueAndDoubleVerifyActivateOneSession() async throws {
    let flow = try await login()
    let start = try XCTUnwrap(flow.startEmail())
    XCTAssertNil(flow.startEmail())
    await start.value
    XCTAssertEqual(flow.email, "returning@example.invalid")
    XCTAssertEqual(flow.step, .code)
    flow.code = "123456"
    let verify = try XCTUnwrap(flow.verify())
    XCTAssertNil(flow.verify())
    await verify.value
    XCTAssertEqual(flow.clerk.session?.id, "sess_native_auth")
    XCTAssertEqual(completions, 1)
  }

  func testPasswordFallbackClearsTheFailedCodeAndTheSuccessfulPassword() async throws {
    let flow = try await login(password: true)
    await flow.startEmail()?.value
    flow.code = "111111"
    await flow.verify()?.value
    XCTAssertNotNil(flow.error)
    XCTAssertNil(flow.clerk.session)
    flow.usePassword()
    XCTAssertTrue(flow.code.isEmpty)
    XCTAssertNil(flow.error)
    flow.password = "synthetic-test-password"
    await flow.submitPassword()?.value
    XCTAssertTrue(flow.password.isEmpty)
    XCTAssertEqual(flow.clerk.session?.user?.id, "user_native_auth")
    XCTAssertEqual(completions, 1)
  }

  func testAValidFirstFactorCannotOpenChatWhenMoreProofIsRequired() async throws {
    let flow = try await login(secondStep: true)
    await flow.startEmail()?.value
    flow.code = "123456"
    await flow.verify()?.value
    XCTAssertEqual(flow.step, .additionalVerification)
    XCTAssertEqual(completions, 0)
    XCTAssertNil(flow.clerk.session)
  }

  func testReturningToTheEmailFieldForgetsThePasswordAndConsent() async throws {
    let flow = try await login(password: true)
    await flow.startEmail()?.value
    flow.usePassword()
    flow.password = "local-entry"
    flow.legalAccepted = true
    flow.back()
    XCTAssertEqual(flow.step, .options)
    XCTAssertTrue(flow.password.isEmpty)
    XCTAssertFalse(flow.legalAccepted)
    XCTAssertEqual(flow.email, "returning@example.invalid")
  }

  func testNewMembersMustAgreeBeforeRequestingAVerificationCode() async throws {
    let flow = try await login()
    flow.email = "new-member+trial@example.invalid"
    await flow.startEmail()?.value
    XCTAssertEqual(flow.step, .profile)
    flow.firstName = "Kay"
    flow.password = "synthetic-test-password"
    XCTAssertNil(flow.submitProfile())
    flow.legalAccepted = true
    await flow.submitProfile()?.value
    XCTAssertEqual(flow.step, .code)
    XCTAssertGreaterThan(flow.resendAvailableAt, .now)
    XCTAssertEqual(completions, 0)
  }
}
private final class NativeAuthIdentityFixture: Sendable {
  let requests = Mutex<[[String: String]]>([])
  private let requiresMFA: Bool
  private let supportsPassword: Bool

  private let didSignIn: @Sendable (String, String) -> Void

  init(
    provider: AuthenticationHTTPFixture, requiresMFA: Bool = false, supportsPassword: Bool = false
  ) {
    didSignIn = { [weak provider] session, user in
      provider?.state.withLock {
        $0.sessionID = session
        $0.userID = user
        $0.signedOut = false
      }
    }
    self.requiresMFA = requiresMFA
    self.supportsPassword = supportsPassword
  }

  func response(_ request: URLRequest) throws -> ChatHTTPResponse? {
    let path = request.url!.path
    guard path.contains("/sign_ins") || path.contains("/sign_ups") else { return nil }
    let parameters = try AuthenticationFixtureRequest.form(request)
    switch (request.httpMethod, path) {
    case ("POST", "/v1/client/sign_ins"):
      guard parameters["identifier"]?.isEmpty == false else { throw URLError(.unsupportedURL) }
    case ("POST", "/v1/client/sign_ins/sia_native_auth/prepare_first_factor"):
      guard parameters["strategy"] == "email_code" else { throw URLError(.unsupportedURL) }
    case ("POST", "/v1/client/sign_ins/sia_native_auth/attempt_first_factor"):
      let field = parameters["strategy"] == "password" ? "password" : "code"
      guard let strategy = parameters["strategy"], ["password", "email_code"].contains(strategy),
        parameters[field]?.isEmpty == false
      else { throw URLError(.unsupportedURL) }
    case ("POST", "/v1/client/sign_ups"):
      guard parameters["email_address"]?.isEmpty == false else { throw URLError(.unsupportedURL) }
    case ("PATCH", "/v1/client/sign_ups/sua_native_auth"):
      guard parameters["first_name"]?.isEmpty == false, parameters["password"]?.isEmpty == false
      else { throw URLError(.unsupportedURL) }
    case ("POST", "/v1/client/sign_ups/sua_native_auth/prepare_verification"):
      guard parameters["strategy"] == "email_code" else { throw URLError(.unsupportedURL) }
    default: throw URLError(.unsupportedURL)
    }
    requests.withLock { $0.append(parameters) }
    if path == "/v1/client/sign_ins", parameters["identifier"]?.hasPrefix("new-member") == true {
      return ChatHTTPResponse(
        status: 422,
        body:
          "{\"errors\":[{\"code\":\"form_identifier_not_found\",\"message\":\"Couldn't find your account.\",\"long_message\":\"Couldn't find your account.\"}]}"
      )
    }
    var client = Client(id: "client_startup", sessions: [], updatedAt: .now)
    if path.contains("/sign_ups") {
      var signUp = SignUp.mock
      signUp.id = "sua_native_auth"
      signUp.status = .missingRequirements
      signUp.requiredFields = [.emailAddress, .firstName, .password, .legalAccepted]
      signUp.unverifiedFields = [.emailAddress]
      signUp.missingFields =
        path == "/v1/client/sign_ups" ? [.firstName, .password, .legalAccepted] : []
      signUp.createdSessionId = nil
      client.signUp = signUp
      return try json(Envelope(response: signUp, client: client))
    }
    var signIn = SignIn(
      id: "sia_native_auth", status: .needsFirstFactor,
      supportedFirstFactors: [.init(strategy: .emailCode, emailAddressId: "idn_native_email")],
      firstFactorVerification: .init(status: .unverified, strategy: .emailCode))
    if supportsPassword {
      signIn.supportedFirstFactors?.append(.init(strategy: .password))
    }
    if path.hasSuffix("/attempt_first_factor") {
      let validPassword =
        supportsPassword && parameters["strategy"] == "password"
        && parameters["password"] == "synthetic-test-password"
      if parameters["code"] != "123456" && !validPassword {
        return ChatHTTPResponse(
          status: 422,
          body:
            "{\"errors\":[{\"code\":\"form_code_incorrect\",\"message\":\"Incorrect verification code\",\"long_message\":\"The verification code is incorrect. Try again.\"}]}"
        )
      }
      if requiresMFA {
        signIn.status = .needsSecondFactor
        signIn.supportedSecondFactors = [.init(strategy: .totp)]
      } else {
        var session = Session.mock
        session.id = "sess_native_auth"
        session.user?.id = "user_native_auth"
        didSignIn(session.id, "user_native_auth")
        session.status = .active
        session.tasks = []
        client.sessions = [session]
        client.lastActiveSessionId = session.id
        signIn.status = .complete
        signIn.createdSessionId = session.id
      }
    }
    client.signIn = signIn
    return try json(Envelope(response: signIn, client: client))
  }

  private func json(_ value: some Encodable) throws -> ChatHTTPResponse {
    let encoder = JSONEncoder()
    encoder.keyEncodingStrategy = .convertToSnakeCase
    encoder.dateEncodingStrategy = .millisecondsSince1970
    return ChatHTTPResponse(
      body: try encoder.encodeString(value),
      headers: [
        "Content-Type": "application/json", "Authorization": "synthetic-native-auth-device"
      ])
  }

  private struct Envelope<Value: Encodable>: Encodable {
    let response: Value
    let client: Client
  }
}
