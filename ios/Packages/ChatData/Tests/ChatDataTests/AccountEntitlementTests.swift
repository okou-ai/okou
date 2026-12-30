import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class AccountEntitlementTests: XCTestCase {
  func testModelGroupLabelsUseTheSandboxCLIForEachProvider() async throws {
    let api = ChatHTTPFixture.api { try ModelHTTPFixtures.response($0) }
    let config = try await ChatModelService(client: api.client).load()
    XCTAssertEqual(config.providerLabels["codex"], "Codex 1.4.0")
    XCTAssertEqual(config.providerLabels["claude"], "Claude Code 2.1.6")
    XCTAssertEqual(config.providerLabels["antigravity"], "Antigravity 1.6.2")
  }

  func testARetiredEffortFallsBackToTheProvidersDefaultWithoutResubmittingIt() async throws {
    let api = ChatHTTPFixture.api { try ModelHTTPFixtures.response($0) }
    let config = try await ChatModelService(client: api.client).load()
    let chosen = config.defaultSelection
    XCTAssertEqual(chosen.model, "codex-model")
    XCTAssertEqual(config.effectiveEffort(for: chosen), "medium")
    XCTAssertNil(config.requestedEffort(for: chosen))
    XCTAssertEqual(config.fastMultiplier(chosen.model), 3.75)
  }

  func testChangingProviderDropsFastBillingButKeepsThatProvidersSavedEffort() async throws {
    let api = ChatHTTPFixture.api { try ModelHTTPFixtures.response($0) }
    let config = try await ChatModelService(client: api.client).load()
    let changed = config.resolved(
      .init(
        model: "claude-model", serviceTier: "priority",
        modelSettings: config.defaultSelection.modelSettings))
    XCTAssertNil(changed.serviceTier)
    XCTAssertEqual(config.requestedEffort(for: changed), "extra")
    XCTAssertFalse(config.canUseFast(changed))
  }

  func testThreadSelectionAndConnectorAccessWithOnlyChatMetadata() async throws {
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/chat-threads/\(fixtureThread)/metadata")
      return .init(
        body: """
          {"id":"\(fixtureThread)","title":"Trip","selectedModel":"codex-model",
          "modelSettings":{"codex-model":{"effort":"high"}},"serviceTier":"priority",
          "pinnedAt":null,"archived":false,"hidden":false,"muted":false,"workspace":null}
          """)
    }
    let models = ChatModelService(client: api.client)
    let selection = try await models.selection(threadID: fixtureThread)
    XCTAssertEqual(selection.model, "codex-model")
    XCTAssertEqual(selection.serviceTier, "priority")
    XCTAssertEqual(selection.modelSettings["codex-model"]?.effort, "high")
    try await ChatComposerAccess(client: api.client).validate(threadID: fixtureThread)
  }

  func testUnavailableThreadCannotAuthorizeConnectorChanges() async throws {
    for status in [403, 404] {
      let api = ChatHTTPFixture.api { request in
        try request.require("GET", "/api/chat-threads/\(fixtureThread)/metadata")
        return try .accessFailure(status, message: "Chat unavailable")
      }
      do {
        try await ChatComposerAccess(client: api.client).validate(threadID: fixtureThread)
        XCTFail("An unavailable chat passed validation")
      } catch let error as APIClientError {
        XCTAssertEqual(error.statusCode, status)
      }
    }
  }

  func testUpdatingOneChatDoesNotChangeTheNextChatsDefaults() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat-threads/\(fixtureThread)/model-selection")
      return .init(status: 204, body: "")
    }
    try await ChatModelService(client: api.client).save(
      .init(model: "codex-model", serviceTier: "priority"), effort: "high", threadID: fixtureThread)
    let saved = try trace.single().fields()
    XCTAssertEqual(saved["codexServiceTier"]?.string, "fast")
    XCTAssertEqual(saved["model"]?.string, "codex-model")
    XCTAssertEqual(saved["reasoningEffort"]?.string, "high")
  }

  func testAutomaticRoutingExplicitlyClearsThePaidDefaultWithoutErasingSavedEfforts() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("PUT", "/api/user-model-preference")
      return .init(body: #"{"selectedModel":null,"serviceTier":null}"#)
    }
    let result = try await ChatModelService(client: api.client).saveDefault(.init(), effort: nil)
    XCTAssertNil(result.selectedModel)
    let changed = try trace.single().fields()
    XCTAssertEqual(changed["serviceTier"], .null)
    XCTAssertEqual(changed["selectedModel"], .null)
    XCTAssertNil(changed["modelSettingsPatch"])
  }

  func testSubscriptionShowsTheTightestLimitAndTheExpiryOfAvailableResets() async throws {
    let api = ChatHTTPFixture.api { try ModelHTTPFixtures.response($0) }
    let accounts = try await PersonalSubscriptionService(client: api.client).list()
    let plan = try XCTUnwrap(accounts.first)
    XCTAssertEqual(plan.limitingWindow?.remaining, 30)
    XCTAssertEqual(plan.limitingWindow?.windowSeconds, 604800)
    XCTAssertEqual(plan.subscriptionResetCredits, 2)
    XCTAssertEqual(
      plan.subscriptionResetCreditsNextExpiresAt,
      try Date("2030-12-01T00:00:00Z", strategy: .iso8601))
  }

  func testAResetRequestIsBoundToTheAccountAndIdempotencyKeyInTheCard() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/me/model-provider-accounts/\(fixtureThread)/subscription-reset")
      return try .init(json: ["outcome": "reset"])
    }
    let url = "/subscriptions/\(fixtureThread)/reset?idempotencyKey=\(fixtureRun)"
    let card = try XCTUnwrap(ChatSubscriptionResetAction.parse(url, webURL: api.baseURL))
    let outcome = try await PersonalSubscriptionService(client: api.client).reset(
      id: card.accountID, idempotencyKey: card.idempotencyKey)
    XCTAssertEqual(outcome, "reset")
    XCTAssertEqual(try trace.single().fields()["idempotencyKey"]?.string, fixtureRun)
  }

  func testAnAmbiguousResetLinkCannotSpendAnAccountCredit() throws {
    let link = "/subscriptions/\(fixtureThread)/reset?idempotencyKey=\(fixtureRun)"
    let web = try XCTUnwrap(URL(string: "https://web.example.invalid"))
    XCTAssertNil(
      ChatSubscriptionResetAction.parse(link + "&idempotencyKey=" + deletedThread, webURL: web))
    XCTAssertNil(ChatSubscriptionResetAction.parse("https://other.invalid" + link, webURL: web))
  }

  func testCodexSignInExplainsAnUnsupportedRegion() async throws {
    let api = ChatHTTPFixture.api { request in
      try request.require("POST", "/api/model-providers/codex/device-auth/sessions")
      return .init(
        status: 400,
        body: #"{"error":{"code":"CODEX_UNSUPPORTED_REGION","message":"Region unsupported"}}"#)
    }
    do {
      _ = try await PersonalSubscriptionService(client: api.client).start(
        type: .codex, accountID: nil)
      XCTFail("Expected a region restriction")
    } catch let error as APIClientError {
      XCTAssertEqual(
        error.localizedDescription, "This subscription is unavailable in your current region.")
    }
  }

  func testReconnectingCodexTargetsTheExistingPersonalAccount() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/model-providers/codex/device-auth/sessions")
      return .init(
        body:
          #"{"sessionToken":"fixture","browserUrl":"https://auth.invalid/verify","expiresIn":300}"#)
    }
    let flow = try await PersonalSubscriptionService(client: api.client).start(
      type: .codex, accountID: fixtureRun)
    XCTAssertEqual(flow.browserUrl.host, "auth.invalid")
    let request = try trace.single().fields()
    XCTAssertEqual(request["mode"]?.string, "reconnect")
    XCTAssertEqual(request["scope"]?.string, "personal")
    XCTAssertEqual(request["modelProviderId"]?.string, fixtureRun)
  }

  func testAnUnsupportedProviderNeverReceivesADifferentProvidersAuthCode() async throws {
    let trace = RequestEvidence()
    let api = trace.server { _ in throw URLError(.unsupportedURL) }
    do {
      _ = try await PersonalSubscriptionService(client: api.client).complete(
        type: .antigravity, token: "unused", code: "fixture")
      XCTFail("Unsupported provider completed")
    } catch APIClientError.invalidResponse { XCTAssertTrue(trace.all.isEmpty) }
  }

  func testRepeatedMessagesFromTheSameRunDisplayOneSettledCharge() async throws {
    let api = ChatHTTPFixture.api { req in
      try requireRunUsageRequest(req, threadID: fixtureThread, runIDs: [fixtureRun])
      return .init(
        body: """
          {"runs":[{"runId":"\(fixtureRun)","usage":{"version":1,"totalCredits":17,"settledAt":"\(fixtureDate)","breakdown":[{"kind":"model","credits":17,"providers":[{"provider":"model","credits":17}]}]}}]}
          """)
    }
    let charges = try await ChatSync(client: api.client).runUsage(
      threadID: fixtureThread, runIDs: [fixtureRun, fixtureRun])
    XCTAssertEqual(charges.count, 1)
    XCTAssertEqual(charges[fixtureRun]?.totalCredits, 17)
    XCTAssertEqual(charges[fixtureRun]?.breakdown.first?.providers.first?.credits, 17)
  }

  func testBillingCannotAttributeAnUnrelatedRunToTheOpenThread() async throws {
    let api = ChatHTTPFixture.api { req in
      try requireRunUsageRequest(req, threadID: fixtureThread, runIDs: [fixtureRun])
      return .init(
        body: """
          {"runs":[{"runId":"\(newThread)","usage":{"version":1,"totalCredits":54,"settledAt":"\(fixtureDate)","breakdown":[]}}]}
          """)
    }
    do {
      _ = try await ChatSync(client: api.client).runUsage(
        threadID: fixtureThread, runIDs: [fixtureRun])
      XCTFail("Unexpected charge surfaced")
    } catch let error as APIClientError {
      guard case .incompatibleData = error else { throw error }
      XCTAssertNil(error.statusCode)
    }
  }
}
