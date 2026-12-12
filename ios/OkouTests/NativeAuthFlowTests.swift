import ChatDataTestSupport
import ClerkKit
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class NativeAuthFlowTests: XCTestCase {
  func testEmailCodeFailureCanRetryWithoutCompletingAnUnverifiedIdentity() async throws {
    let fixture = try AuthenticationHTTPFixture()
    addTeardownBlock { await fixture.close() }
    let authentication = try await fixture.authentication()
    let clerk = try XCTUnwrap(authentication.clerk)
    try await clerk.auth.signOut()
    let server = NativeAuthIdentityFixture(provider: fixture)
    fixture.identityOverride.withLock { $0 = { try server.response($0) } }
    var completions = 0
    let flow = NativeAuthFlow(clerk: clerk) { completions += 1 }
    addTeardownBlock { @MainActor in flow.cancel() }
    flow.email = "member@example.invalid"
    await flow.startEmail()?.value
    XCTAssertNil(flow.error)
    XCTAssertFalse(flow.canUsePassword)
    XCTAssertNil(clerk.session)
    XCTAssertEqual(completions, 0)

    flow.code = "000000"
    await flow.verify()?.value
    XCTAssertNotNil(flow.error)
    XCTAssertNil(clerk.session)
    XCTAssertEqual(completions, 0)

    flow.code = "123456"
    await flow.verify()?.value
    XCTAssertNil(flow.error)
    XCTAssertEqual(clerk.session?.user?.id, "user_native_auth")
    XCTAssertEqual(completions, 1)
    XCTAssertEqual(server.requests.withLock { $0.first?["identifier"] }, "member@example.invalid")
  }

  func testExistingAccountCanSwitchFromAnEmailCodeAndSignInWithItsPassword() async throws {
    let fixture = try AuthenticationHTTPFixture()
    addTeardownBlock { await fixture.close() }
    let authentication = try await fixture.authentication()
    let clerk = try XCTUnwrap(authentication.clerk)
    try await clerk.auth.signOut()
    let server = NativeAuthIdentityFixture(provider: fixture, supportsPassword: true)
    fixture.identityOverride.withLock { $0 = { try server.response($0) } }
    let flow = NativeAuthFlow(clerk: clerk) {}
    addTeardownBlock { @MainActor in flow.cancel() }
    flow.email = "member@example.invalid"
    await flow.startEmail()?.value
    XCTAssertTrue(flow.canUsePassword)

    flow.code = "000000"
    await flow.verify()?.value
    XCTAssertNotNil(flow.error)
    flow.usePassword()
    XCTAssertEqual(flow.step, .password)
    XCTAssertTrue(flow.code.isEmpty)
    XCTAssertNil(flow.error)

    flow.password = "synthetic-test-password"
    await flow.submitPassword()?.value
    XCTAssertNil(flow.error)
    XCTAssertEqual(clerk.session?.user?.id, "user_native_auth")
  }

  func testSecondFactorRequirementNeverActivatesOrCompletesTheAccount() async throws {
    let fixture = try AuthenticationHTTPFixture()
    addTeardownBlock { await fixture.close() }
    let authentication = try await fixture.authentication()
    let clerk = try XCTUnwrap(authentication.clerk)
    try await clerk.auth.signOut()
    let server = NativeAuthIdentityFixture(provider: fixture, requiresMFA: true)
    fixture.identityOverride.withLock { $0 = { try server.response($0) } }
    var completed = false
    let flow = NativeAuthFlow(clerk: clerk) { completed = true }
    addTeardownBlock { @MainActor in flow.cancel() }
    flow.email = "member@example.invalid"
    await flow.startEmail()?.value
    flow.code = "123456"
    await flow.verify()?.value
    XCTAssertNil(flow.error)
    XCTAssertFalse(completed)
    XCTAssertNil(clerk.session)
    XCTAssertFalse(clerk.isAuthFlowComplete)
    XCTAssertEqual(clerk.client?.signIn?.status, .needsSecondFactor)
  }

  func testNewEmailCreatesTheAccountFromTheSameContinueWithConsentBeforeVerification()
    async throws
  {
    let fixture = try AuthenticationHTTPFixture()
    addTeardownBlock { await fixture.close() }
    let authentication = try await fixture.authentication()
    let clerk = try XCTUnwrap(authentication.clerk)
    try await clerk.auth.signOut()
    let server = NativeAuthIdentityFixture(provider: fixture)
    fixture.identityOverride.withLock { $0 = { try server.response($0) } }
    var completed = false
    let flow = NativeAuthFlow(clerk: clerk) { completed = true }
    addTeardownBlock { @MainActor in flow.cancel() }
    flow.email = "new-member@example.invalid"
    await flow.startEmail()?.value
    XCTAssertNil(flow.error)
    // Clerk had no account for the email, so the same Continue started a sign-up.
    XCTAssertEqual(
      server.requests.withLock { $0.first?["identifier"] }, "new-member@example.invalid")
    XCTAssertEqual(flow.step, .profile)
    XCTAssertFalse(flow.canSubmitProfile)
    flow.firstName = "Native member"
    flow.password = "synthetic-test-password"
    XCTAssertFalse(flow.canSubmitProfile)
    XCTAssertNil(flow.submitProfile())
    flow.legalAccepted = true
    await flow.submitProfile()?.value
    XCTAssertNil(flow.error)
    XCTAssertEqual(
      server.requests.withLock { $0 }.first(where: { $0["first_name"] != nil })?["first_name"],
      "Native member")
    XCTAssertEqual(
      server.requests.withLock { $0 }.first(where: { $0["legal_accepted"] != nil })?[
        "legal_accepted"], "1")
    XCTAssertFalse(completed)
    XCTAssertNil(clerk.session)
    XCTAssertTrue(flow.password.isEmpty)
    XCTAssertFalse(flow.canUsePassword)
    XCTAssertEqual(clerk.client?.signUp?.unverifiedFields, [.emailAddress])
  }
}

/// External identity responses only; product operations and the pinned SDK remain real.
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
