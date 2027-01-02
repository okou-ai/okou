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

  func testOnlyALiveWeeklyLimitCapsOtherWindowsDuringRefresh() async throws {
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/me/model-providers")
      return .init(
        body: """
          {"modelProviders":[{"id":"\(fixtureRun)","type":"claude-code-oauth-token",
            "isActive":true,"needsReconnect":false,"subscriptionUsage":{
              "fiveHour":{"remainingPercent":80,"resetAt":"2027-01-02T02:00:00Z"},
              "weekly":{"remainingPercent":0,"resetAt":"2027-01-02T01:00:00Z"},
              "modelWindows":[{"key":"opus","label":"Opus","remainingPercent":35,
                "resetAt":"2027-01-03T01:00:00Z"}]}}]}
          """)
    }
    let accounts = try await PersonalSubscriptionService(client: api.client).list()
    let account = try XCTUnwrap(accounts.first)
    let reset = try Date("2027-01-02T01:00:00Z", strategy: .iso8601)
    let limited = account.currentUsageWindows(at: reset.addingTimeInterval(-1))
    XCTAssertEqual(limited.map(\.window.remaining), [0, 0, 0])
    let live = account.currentUsageWindows(at: reset)
    XCTAssertEqual(live.map(\.kind), [.fiveHour, .model("Opus")])
    XCTAssertEqual(live.map(\.window.remaining), [80, 35])
  }

  func testGrokUsageFollowsTheReportedPeriodAndObservationAcrossReset() async throws {
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/me/model-providers")
      return .init(
        body: """
          {"modelProviders":[
            {"id":"\(fixtureRun)","type":"grok","framework":"grok","isActive":true,
             "accountLabel":"work","needsReconnect":false,"planType":"SuperGrok",
             "subscriptionUsageCachedAt":"2027-01-01T12:00:00.000Z",
             "subscriptionUsage":{"fiveHour":null,"weekly":null,
               "monthly":{"usedPercent":100,"remainingPercent":0,"resetAt":"2027-02-01T00:00:00Z","windowSeconds":null}}},
            {"id":"\(fixtureThread)","type":"grok","isActive":false,"needsReconnect":false,
             "subscriptionUsageCachedAt":"2027-01-02T01:00:00Z",
             "subscriptionUsage":{"fiveHour":null,"weekly":{"usedPercent":30,"resetAt":"2027-01-08T00:00:00Z"}}},
            {"id":"\(ModelHTTPFixtures.accountID)","type":"grok","isActive":false,"needsReconnect":false,
             "subscriptionUsage":null,"subscriptionUsageBeforeReset":{"observedAt":"2026-12-31T23:00:00Z",
               "fiveHour":null,"weekly":null,"monthly":{"remainingPercent":0,"resetAt":"2027-01-01T00:00:00Z"}}}
          ]}
          """)
    }
    let accounts = try await PersonalSubscriptionService(client: api.client).list()
    let current = try XCTUnwrap(accounts.first { $0.isActive == true })
    XCTAssertEqual(current.accountLabel, "work")
    XCTAssertEqual(current.planType, "SuperGrok")
    XCTAssertEqual(current.observedAt, try Date("2027-01-01T12:00:00Z", strategy: .iso8601))
    let now = try Date("2027-01-02T02:00:00Z", strategy: .iso8601)
    let monthly = try XCTUnwrap(current.currentUsageWindows(at: now).first)
    XCTAssertEqual(monthly.kind, .monthly)
    XCTAssertEqual(monthly.window.remaining, 0)
    let reset = try XCTUnwrap(monthly.window.resetAt)
    XCTAssertTrue(current.currentUsageWindows(at: reset).isEmpty)
    let weekly = try XCTUnwrap(accounts.first { $0.id == fixtureThread }?.limitingUsage)
    XCTAssertEqual(weekly.kind, .weekly)
    XCTAssertEqual(weekly.window.remaining, 70)
    let expired = try XCTUnwrap(accounts.first { $0.id == ModelHTTPFixtures.accountID })
    XCTAssertTrue(expired.currentUsageWindows(at: now).isEmpty)
    XCTAssertEqual(expired.observedAt, try Date("2026-12-31T23:00:00Z", strategy: .iso8601))
  }

  func testGrokFastUsesTheAdvertisedTierForPreferencesAndChatEdits() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/v2/models"):
        return .init(body: ModelHTTPFixtures.grokModels)
      case ("PUT", "/api/user-model-preference"):
        return .init(body: ModelHTTPFixtures.grokPreference)
      case ("POST", "/api/chat-threads/\(fixtureThread)/model-selection"):
        return .init(status: 204, body: "")
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let service = ChatModelService(client: api.client)
    let catalog = try await service.load()
    let fast = catalog.defaultSelection
    XCTAssertEqual(fast.model, "grok-4.7")
    XCTAssertEqual(fast.serviceTier, "priority")
    XCTAssertNil(catalog.fastMultiplier(fast.model))
    XCTAssertNil(catalog.resolved(.init(model: fast.model, serviceTier: "ultrafast")).serviceTier)

    let effort = catalog.requestedEffort(for: fast)
    _ = try await service.saveDefault(fast, effort: effort)
    let preference = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(preference["selectedModel"]?.string, "grok-4.7")
    XCTAssertEqual(preference["serviceTier"]?.string, "priority")
    XCTAssertEqual(preference["modelSettingsPatch"]?["effort"]?.string, "xhigh")

    try await service.save(fast, effort: effort, threadID: fixtureThread)
    let edit = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(edit["model"]?.string, "grok-4.7")
    XCTAssertEqual(edit["codexServiceTier"]?.string, "fast")
    XCTAssertEqual(edit["reasoningEffort"]?.string, "xhigh")
  }

  func testGrokWithoutAnAdvertisedTierClearsSavedFastAndKeepsEffort() async throws {
    let trace = RequestEvidence()
    let api = trace.server { request in
      switch request.url?.path {
      case "/api/v2/models":
        return .init(
          body: """
            {"preference":{"selectedModel":"grok-4.7","serviceTier":"priority",
             "modelSettings":{"grok-4.7":{"effort":"high"}}},
             "providerClis":{"grok":{"name":"Grok Build","version":"2.0.31"}},
             "models":[{"id":"auto","provider":"built-in","name":"Okou","shortName":"Okou"},
              {"id":"grok-4.7","name":"Grok 4.7","shortName":"4.7","provider":"grok",
               "efforts":["medium","high"],"defaultEffort":"medium"},
              {"id":"other","name":"Other","shortName":"Other","provider":"unsupported"}]}
            """)
      case "/api/chat-threads/\(fixtureThread)/model-selection":
        try request.require("POST", "/api/chat-threads/\(fixtureThread)/model-selection")
        return .init(status: 204, body: "")
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let service = ChatModelService(client: api.client)
    let catalog = try await service.load()
    let selection = catalog.defaultSelection
    XCTAssertEqual(selection.model, "grok-4.7")
    XCTAssertEqual(catalog.row(for: selection)?.subscriptionType, .grok)
    XCTAssertEqual(catalog.providerLabels["grok"], "Grok Build 2.0.31")
    XCTAssertEqual(catalog.models.map(\.id), ["auto", "grok-4.7"])
    XCTAssertNil(selection.serviceTier)
    XCTAssertFalse(catalog.canUseFast(selection))
    try await service.save(
      selection, effort: catalog.requestedEffort(for: selection), threadID: fixtureThread)
    let saved = try XCTUnwrap(trace.all.last).fields()
    XCTAssertEqual(saved["model"]?.string, "grok-4.7")
    XCTAssertEqual(saved["reasoningEffort"]?.string, "high")
    XCTAssertEqual(saved["codexServiceTier"], .null)
  }

  func testNewThreadWithoutAPickerValidatesThePreferredModelAndEffort() async throws {
    for availability in ["available", "reconnect_required", "plan_restricted"] {
      let trace = RequestEvidence()
      let api = trace.server { request in
        if request.url?.path == "/api/v2/models" {
          return userModelsResponse(
            preference: """
              {"selectedModel":"grok-4.7","serviceTier":"priority",
               "modelSettings":{"grok-4.7":{"effort":"retired"}}}
              """,
            subscriptions: [
              .init(
                model: "grok-4.7", providerType: "grok", serviceTier: "priority",
                availability: availability)
            ])
        }
        try request.require("POST", "/api/chat-threads")
        return try .createdThread(id: fixtureThread, createdAt: fixtureDate)
      }
      if availability == "available" {
        _ = try await api.commands.createThread()
        let fields = try XCTUnwrap(trace.all.last).fields()
        XCTAssertEqual(fields["model"]?.string, "grok-4.7")
        XCTAssertNil(fields["reasoningEffort"]?.string)
        XCTAssertEqual(fields["serviceTier"]?.string, "priority")
      } else {
        do {
          _ = try await api.commands.createThread()
          XCTFail("A blocked default created a thread")
        } catch {
          XCTAssertEqual(try trace.single().url?.path, "/api/v2/models")
        }
      }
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
