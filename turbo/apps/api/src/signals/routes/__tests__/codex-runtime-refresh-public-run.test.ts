import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  makeCodexAuthJson,
  makeCodexJwt,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsApplicationEnvHttp } from "./helpers/secret-kms-http";

const context = testContext();
const mocks = createRouteMocks(context);

const MINUTE_MS = 60 * 1000;
const HOUR_MS = 60 * MINUTE_MS;
const DAY_MS = 24 * HOUR_MS;
const BASE_TIME = Date.parse("2030-07-01T12:00:00Z");

const settingsRoutes = Object.freeze([
  ...meModelProvidersListRoutes,
  ...meModelProviderAccountRoutes,
  ...webhooksSubscriptionUsageRoutes,
]);

function makeChatgptUsageJson(baseMs: number, fiveHourUsed = 45): string {
  return JSON.stringify({
    plan_type: "pro",
    rate_limit: {
      primary_window: {
        used_percent: fiveHourUsed,
        limit_window_seconds: 5 * 3600,
        reset_at: Math.floor((baseMs + HOUR_MS) / 1000),
        reset_after_seconds: 3600,
      },
      secondary_window: {
        used_percent: 25,
        limit_window_seconds: 7 * 24 * 3600,
        reset_at: Math.floor((baseMs + 3 * DAY_MS) / 1000),
        reset_after_seconds: 3 * 24 * 3600,
      },
    },
    credits: {
      unlimited: false,
      balance: "18.5",
    },
    rate_limit_reset_credits: {
      available_count: 2,
      next_expires_at: new Date(baseMs + 10 * DAY_MS).toISOString(),
    },
  });
}

function codexFirewallAuthBody(forceRefresh: boolean) {
  return {
    authHeaders: {
      Authorization: `Bearer ${secretTemplate("CHATGPT_ACCESS_TOKEN")}`,
      "ChatGPT-Account-ID": secretTemplate("CHATGPT_ACCOUNT_ID"),
    },
    forceRefresh,
  };
}

function listPersonalCodex(actor: ApiTestUser) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole ?? "org:member");
  return accept(
    setupApp({ context, routes: settingsRoutes })(
      personalModelProvidersMainContract,
    ).list({
      headers: { authorization: "Bearer clerk-session" },
    }),
    [200],
  ).then((response) => {
    return response.body.modelProviders.filter((provider) => {
      return provider.type === "codex-oauth-token";
    });
  });
}

function getPersonalSubscription(actor: ApiTestUser, accountId: string) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole ?? "org:member");
  return accept(
    setupApp({ context, routes: settingsRoutes })(
      personalSubscriptionsContract,
    ).get({
      headers: { authorization: "Bearer clerk-session" },
      params: { id: accountId },
    }),
    [200],
  ).then((response) => {
    return response.body;
  });
}

function activatePersonalAccount(actor: ApiTestUser, accountId: string) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole ?? "org:member");
  return accept(
    setupApp({ context, routes: settingsRoutes })(
      personalModelProviderAccountsByIdContract,
    ).activate({
      headers: { authorization: "Bearer clerk-session" },
      params: { id: accountId },
      body: {},
    }),
    [200],
  );
}

function createCodexChatActor() {
  return publicChatActor(context, {
    stripeTransport: "http",
    skipPersonalModel: true,
    clockTime: () => {
      return now();
    },
  });
}

describe("Codex runtime OAuth refresh", () => {
  it("self-heals on firewall forceRefresh, rotates shared-refresh siblings, and enforces the 2-minute cooldown", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const sharedAccountId = `acct_heal_${randomUUID()}`;
    const sharedEmail = `heal-${randomUUID()}@example.test`;
    const sharedRefreshToken = `rt_heal_1_${randomUUID()}`;
    const rotatedRefreshToken = `rt_heal_2_${randomUUID()}`;
    const secondRotatedRefreshToken = `rt_heal_3_${randomUUID()}`;
    const initialExpSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const rotatedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const secondRotatedExpSeconds = Math.floor(
      (BASE_TIME + 15 * DAY_MS) / 1000,
    );
    const staleAccessToken = makeCodexJwt({
      exp: initialExpSeconds,
      jti: `at_stale_${randomUUID()}`,
    });
    const rotatedAccessToken = makeCodexJwt({
      exp: rotatedExpSeconds,
      jti: `at_rotated_1_${randomUUID()}`,
    });
    const secondRotatedAccessToken = makeCodexJwt({
      exp: secondRotatedExpSeconds,
      jti: `at_rotated_2_${randomUUID()}`,
    });

    const memberA = await createCodexChatActor();
    const memberB = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);

    const authJson = makeCodexAuthJson({
      accountId: sharedAccountId,
      rawAccountId: sharedAccountId,
      email: sharedEmail,
      accessToken: staleAccessToken,
      refreshToken: sharedRefreshToken,
      accessTokenExpiresAt: initialExpSeconds,
      idTokenExpiresAt: initialExpSeconds,
    });
    await runs.createPersonalModelProvider(memberA.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: authJson },
    });
    await runs.createPersonalModelProvider(memberB.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: authJson },
    });

    const runA = await memberA.sendChatRun(memberA.actor, {
      model: "gpt-6-sol",
      prompt: "Trigger runtime forceRefresh on member A",
    });
    const execA = await memberA.executionInput(runA.runId);
    const runB = await memberB.sendChatRun(memberB.actor, {
      model: "gpt-6-sol",
      prompt: "Verify rotated token on sibling member B",
    });
    const execB = await memberB.executionInput(runB.runId);

    const refreshCalls: string[] = [];
    server.use(
      codexRefreshHandler(
        [sharedRefreshToken, rotatedRefreshToken, secondRotatedRefreshToken],
        (refreshToken) => {
          refreshCalls.push(refreshToken);
          if (refreshToken === sharedRefreshToken) {
            return HttpResponse.json({
              access_token: rotatedAccessToken,
              refresh_token: rotatedRefreshToken,
            });
          }
          return HttpResponse.json({
            access_token: secondRotatedAccessToken,
            refresh_token: secondRotatedRefreshToken,
          });
        },
      ),
    );

    // Normal request (forceRefresh: false) returns the stored token with no OpenAI call.
    const normalA = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execA.firewallToken}` },
      codexFirewallAuthBody(false),
      [200],
    );
    expect(normalA.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${staleAccessToken}`,
        "ChatGPT-Account-ID": sharedAccountId,
      },
      refreshedConnectors: [],
      refreshedSecrets: [],
    });
    expect(refreshCalls).toStrictEqual([]);

    // forceRefresh: true exchanges the refresh token once and rotates both siblings.
    const forcedA = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execA.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    expect(forcedA.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${rotatedAccessToken}`,
        "ChatGPT-Account-ID": sharedAccountId,
      },
      expiresAt: rotatedExpSeconds,
      refreshedConnectors: ["codex-oauth-token"],
      refreshedSecrets: ["CHATGPT_ACCESS_TOKEN"],
    });
    expect(refreshCalls).toStrictEqual([sharedRefreshToken]);

    // Sibling B immediately observes the rotated token and hits the 2-minute
    // cooldown on forceRefresh: true without making another OpenAI request.
    const normalB = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execB.firewallToken}` },
      codexFirewallAuthBody(false),
      [200],
    );
    expect(normalB.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${rotatedAccessToken}`,
        "ChatGPT-Account-ID": sharedAccountId,
      },
    });

    mockNow(BASE_TIME + 90 * 1000);
    const cooledDownB = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execB.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    expect(cooledDownB.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${rotatedAccessToken}`,
        "ChatGPT-Account-ID": sharedAccountId,
      },
      refreshedConnectors: [],
      refreshedSecrets: [],
    });
    expect(refreshCalls).toStrictEqual([sharedRefreshToken]);

    // After the 2-minute cooldown elapses, forceRefresh: true rotates again.
    mockNow(BASE_TIME + 2 * MINUTE_MS);
    const afterCooldownA = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execA.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    expect(afterCooldownA.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${secondRotatedAccessToken}`,
        "ChatGPT-Account-ID": sharedAccountId,
      },
      expiresAt: secondRotatedExpSeconds,
      refreshedConnectors: ["codex-oauth-token"],
      refreshedSecrets: ["CHATGPT_ACCESS_TOKEN"],
    });
    expect(refreshCalls).toStrictEqual([
      sharedRefreshToken,
      rotatedRefreshToken,
    ]);
  });

  it("does not trigger refresh cooldown after activating a stale binding or pasting stale auth_json", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const owner = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const authDevice = createAuthDeviceApiActions(context);

    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const refreshedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const rtOne = `rt_activate_1_${randomUUID()}`;
    const rtTwo = `rt_activate_2_${randomUUID()}`;
    const rtPaste = `rt_paste_3_${randomUUID()}`;
    const acctOne = `acct_activate_1_${randomUUID()}`;
    const acctTwo = `acct_activate_2_${randomUUID()}`;
    const acctTwoEmail = `two-${randomUUID()}@example.test`;
    const refreshedAtTwo = makeCodexJwt({
      exp: refreshedExpSeconds,
      jti: `at_act_ref_${randomUUID()}`,
    });
    const refreshedAtPaste = makeCodexJwt({
      exp: refreshedExpSeconds,
      jti: `at_paste_ref_${randomUUID()}`,
    });

    await runs.createPersonalModelProvider(owner.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({
          accountId: acctOne,
          rawAccountId: acctOne,
          email: `one-${randomUUID()}@example.test`,
          refreshToken: rtOne,
          accessTokenExpiresAt: expFutureSeconds,
          idTokenExpiresAt: expFutureSeconds,
        }),
      },
    });
    mockCodexDeviceAuthProvider({
      accountId: acctTwo,
      email: acctTwoEmail,
      refreshToken: rtTwo,
      accessTokenExpiresAt: expFutureSeconds,
    });
    const started = await authDevice.requestCodexStart(
      owner.actor,
      "personal",
      [200],
      { mode: "add" },
    );
    if (started.status !== 200) {
      throw new Error("Expected second Codex account connection to start");
    }
    const completed = await authDevice.requestCodexComplete(
      owner.actor,
      started.body.sessionToken,
      [200],
    );
    if (!("status" in completed.body) || completed.body.status !== "complete") {
      throw new Error("Expected second Codex account connection to complete");
    }
    const secondId = completed.body.provider.id;

    const refreshCalls: string[] = [];
    server.use(
      codexRefreshHandler([rtTwo, rtPaste], (refreshToken) => {
        refreshCalls.push(refreshToken);
        return HttpResponse.json({
          access_token:
            refreshToken === rtTwo ? refreshedAtTwo : refreshedAtPaste,
          refresh_token: `rt_new_${randomUUID()}`,
        });
      }),
    );

    // Activating the inactive second binding updates model_provider_accounts.updated_at
    // immediately before the run, yet forceRefresh must still call OpenAI.
    await activatePersonalAccount(owner.actor, secondId);
    const run1 = await owner.sendChatRun(owner.actor, {
      model: "gpt-6-sol",
      prompt: "Force refresh right after activation",
    });
    const exec1 = await owner.executionInput(run1.runId);
    const res1 = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${exec1.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    expect(res1.body).toMatchObject({
      headers: { Authorization: `Bearer ${refreshedAtTwo}` },
      refreshedConnectors: ["codex-oauth-token"],
    });

    // Re-pasting a stale auth_json over the active binding (even within 2 minutes
    // of the previous refresh) resets subscriptionUsageCache so forceRefresh still
    // calls OpenAI instead of hitting the refresh cooldown.
    await runs.createPersonalModelProvider(owner.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({
          accountId: acctTwo,
          rawAccountId: acctTwo,
          email: acctTwoEmail,
          refreshToken: rtPaste,
          accessTokenExpiresAt: expFutureSeconds,
          idTokenExpiresAt: expFutureSeconds,
        }),
      },
    });
    const run2 = await owner.sendChatRun(owner.actor, {
      model: "gpt-6-sol",
      prompt: "Force refresh right after pasting stale auth_json",
    });
    const exec2 = await owner.executionInput(run2.runId);
    const res2 = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${exec2.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    expect(res2.body).toMatchObject({
      headers: { Authorization: `Bearer ${refreshedAtPaste}` },
      refreshedConnectors: ["codex-oauth-token"],
    });
    expect(refreshCalls).toStrictEqual([rtTwo, rtPaste]);
  });

  it("marks all siblings needsReconnect on terminal forceRefresh rejection and hides shared usage in Settings", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const sharedAccountId = `acct_term_${randomUUID()}`;
    const sharedEmail = `term-${randomUUID()}@example.test`;
    const workingRefreshToken = `rt_term_work_${randomUUID()}`;
    const revokedRefreshToken = `rt_term_dead_${randomUUID()}`;
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);

    const workingMember = await createCodexChatActor();
    const staleMemberA = await createCodexChatActor();
    const staleMemberB = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);

    const { providerId: workingId } = await runs.createPersonalModelProvider(
      workingMember.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: sharedAccountId,
            rawAccountId: sharedAccountId,
            email: sharedEmail,
            refreshToken: workingRefreshToken,
            accessTokenExpiresAt: expFutureSeconds,
            idTokenExpiresAt: expFutureSeconds,
          }),
        },
      },
    );
    const staleAuthJson = makeCodexAuthJson({
      accountId: sharedAccountId,
      rawAccountId: sharedAccountId,
      email: sharedEmail,
      refreshToken: revokedRefreshToken,
      accessTokenExpiresAt: expFutureSeconds,
      idTokenExpiresAt: expFutureSeconds,
    });
    const { providerId: staleIdA } = await runs.createPersonalModelProvider(
      staleMemberA.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: staleAuthJson },
      },
    );
    const { providerId: staleIdB } = await runs.createPersonalModelProvider(
      staleMemberB.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: staleAuthJson },
      },
    );

    // Confirm both stale bindings while they were previously healthy, then let
    // the working member publish fresher shared usage (reproducing #59726).
    const usageApp = setupApp({ context, routes: settingsRoutes })(
      webhookSubscriptionUsageContract,
    );
    mockNow(BASE_TIME + 1000);
    const staleRunA = await staleMemberA.sendChatRun(staleMemberA.actor, {
      model: "gpt-6-sol",
      prompt: "Confirm stale binding A before revocation",
    });
    const staleExecA = await staleMemberA.executionInput(staleRunA.runId);
    const confirmedA = await accept(
      usageApp.publish({
        headers: { authorization: `Bearer ${staleExecA.firewallToken}` },
        body: {
          accountId: staleIdA,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson(now(), 20),
        },
      }),
      [200],
    );
    expect(confirmedA.body).toStrictEqual({ status: "published" });
    mockNow(BASE_TIME + 1500);
    const staleRunB = await staleMemberB.sendChatRun(staleMemberB.actor, {
      model: "gpt-6-sol",
      prompt: "Confirm stale binding B before revocation",
    });
    const staleExecB = await staleMemberB.executionInput(staleRunB.runId);
    const confirmedB = await accept(
      usageApp.publish({
        headers: { authorization: `Bearer ${staleExecB.firewallToken}` },
        body: {
          accountId: staleIdB,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson(now(), 20),
        },
      }),
      [200],
    );
    expect(confirmedB.body).toStrictEqual({ status: "published" });

    // Working member reports fresher shared usage for the same ChatGPT identity.
    mockNow(BASE_TIME + 2000);
    const workingRun = await workingMember.sendChatRun(workingMember.actor, {
      model: "gpt-6-sol",
      prompt: "Publish fresh shared usage",
    });
    const workingExec = await workingMember.executionInput(workingRun.runId);
    const publishedWorking = await accept(
      usageApp.publish({
        headers: { authorization: `Bearer ${workingExec.firewallToken}` },
        body: {
          accountId: workingId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson(now(), 62),
        },
      }),
      [200],
    );
    expect(publishedWorking.body).toStrictEqual({ status: "published" });

    // Before the stale binding hits 401, both stale bindings show healthy state
    // with the working member's fresh shared usage.
    await expect(
      getPersonalSubscription(staleMemberA.actor, staleIdA),
    ).resolves.toMatchObject({
      id: staleIdA,
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 62 } },
    });
    await expect(
      getPersonalSubscription(staleMemberB.actor, staleIdB),
    ).resolves.toMatchObject({
      id: staleIdB,
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 62 } },
    });

    server.use(
      codexRefreshHandler([revokedRefreshToken], () => {
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_invalidated",
              message: "Refresh token invalidated",
            },
          },
          { status: 401 },
        );
      }),
    );

    const rejected = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${staleExecA.firewallToken}` },
      codexFirewallAuthBody(true),
      [502],
    );
    expect(rejected.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "reconnect_required",
        connectors: ["codex-oauth-token"],
      },
    });

    // Both stale siblings are marked for reconnect and stop showing shared usage.
    for (const [member, accountId] of [
      [staleMemberA, staleIdA],
      [staleMemberB, staleIdB],
    ] as const) {
      const [listed] = await listPersonalCodex(member.actor);
      expect(listed).toMatchObject({
        id: accountId,
        needsReconnect: true,
        lastRefreshErrorCode: "refresh_token_invalidated",
        subscriptionUsageCachedAt: null,
      });
      expect(listed?.subscriptionUsage).toBeUndefined();
      const detail = await getPersonalSubscription(member.actor, accountId);
      expect(detail).toMatchObject({
        id: accountId,
        needsReconnect: true,
        lastRefreshErrorCode: "refresh_token_invalidated",
        subscriptionUsageCachedAt: null,
      });
      expect(detail.subscriptionUsage).toBeUndefined();
    }

    // The independent working member stays healthy and keeps its shared usage.
    await expect(
      getPersonalSubscription(workingMember.actor, workingId),
    ).resolves.toMatchObject({
      id: workingId,
      needsReconnect: false,
      subscriptionUsage: { fiveHour: { usedPercent: 62 } },
    });
  });

  it("returns upstream_provider 502 without setting needsReconnect on transient 503", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const owner = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const refreshToken = `rt_transient_fw_${randomUUID()}`;
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const { providerId } = await runs.createPersonalModelProvider(owner.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({
          accountId: `acct_transient_fw_${randomUUID()}`,
          email: `transient-fw-${randomUUID()}@example.test`,
          refreshToken,
          accessTokenExpiresAt: expFutureSeconds,
          idTokenExpiresAt: expFutureSeconds,
        }),
      },
    });

    server.use(
      codexRefreshHandler([refreshToken], () => {
        return HttpResponse.json(
          { error: "temporarily_unavailable" },
          { status: 503 },
        );
      }),
    );

    const run = await owner.sendChatRun(owner.actor, {
      model: "gpt-6-sol",
      prompt: "Transient upstream failure on forceRefresh",
    });
    const exec = await owner.executionInput(run.runId);
    const failed = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${exec.firewallToken}` },
      codexFirewallAuthBody(true),
      [502],
    );
    expect(failed.body).toMatchObject({
      error: {
        code: "TOKEN_REFRESH_FAILED",
        failureReason: "upstream_provider",
        connectors: ["codex-oauth-token"],
      },
    });

    const [listed] = await listPersonalCodex(owner.actor);
    expect(listed).toMatchObject({
      id: providerId,
      needsReconnect: false,
      lastRefreshErrorCode: null,
    });
  });

  it("reloads the winner token when a concurrent forceRefresh loser sees refresh_token_reused after winner commits", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const sharedAccountId = `acct_race_a_${randomUUID()}`;
    const sharedEmail = `race-a-${randomUUID()}@example.test`;
    const sharedRefreshToken = `rt_race_a_1_${randomUUID()}`;
    const winnerRefreshToken = `rt_race_a_2_${randomUUID()}`;
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const winnerExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const winnerAccessToken = makeCodexJwt({
      exp: winnerExpSeconds,
      jti: `at_race_a_win_${randomUUID()}`,
    });

    const memberA = await createCodexChatActor();
    const memberB = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const authJson = makeCodexAuthJson({
      accountId: sharedAccountId,
      rawAccountId: sharedAccountId,
      email: sharedEmail,
      refreshToken: sharedRefreshToken,
      accessTokenExpiresAt: expFutureSeconds,
      idTokenExpiresAt: expFutureSeconds,
    });
    await runs.createPersonalModelProvider(memberA.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: authJson },
    });
    await runs.createPersonalModelProvider(memberB.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: authJson },
    });

    const runA = await memberA.sendChatRun(memberA.actor, {
      model: "gpt-6-sol",
      prompt: "Concurrent race A loser",
    });
    const execA = await memberA.executionInput(runA.runId);
    const runB = await memberB.sendChatRun(memberB.actor, {
      model: "gpt-6-sol",
      prompt: "Concurrent race A winner",
    });
    const execB = await memberB.executionInput(runB.runId);

    const loserStarted = createDeferredPromise<void>(context.signal);
    const releaseLoser = createDeferredPromise<void>(context.signal);
    let callCount = 0;
    server.use(
      codexRefreshHandler([sharedRefreshToken], async () => {
        callCount += 1;
        if (callCount === 1) {
          loserStarted.resolve(undefined);
          await releaseLoser.promise;
          return HttpResponse.json(
            {
              error: {
                code: "refresh_token_reused",
                message: "Refresh token already used",
              },
            },
            { status: 401 },
          );
        }
        return HttpResponse.json({
          access_token: winnerAccessToken,
          refresh_token: winnerRefreshToken,
        });
      }),
    );

    const pendingLoser = firewall.requestFirewallAuth(
      { authorization: `Bearer ${execA.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    const outcome = await settleIncludingAbort(async () => {
      await Promise.race([
        loserStarted.promise,
        pendingLoser.then(() => {
          throw new Error("First forceRefresh did not reach OpenAI");
        }),
      ]);

      // Winner runs and commits while loser is suspended at OpenAI.
      const winnerRes = await firewall.requestFirewallAuth(
        { authorization: `Bearer ${execB.firewallToken}` },
        codexFirewallAuthBody(true),
        [200],
      );
      expect(winnerRes.body).toMatchObject({
        headers: {
          Authorization: `Bearer ${winnerAccessToken}`,
          "ChatGPT-Account-ID": sharedAccountId,
        },
        expiresAt: winnerExpSeconds,
        refreshedConnectors: ["codex-oauth-token"],
      });

      // Release loser with refresh_token_reused; CAS fails and reloads winner's token.
      releaseLoser.resolve(undefined);
      const loserRes = await pendingLoser;
      expect(loserRes.body).toMatchObject({
        headers: {
          Authorization: `Bearer ${winnerAccessToken}`,
          "ChatGPT-Account-ID": sharedAccountId,
        },
        expiresAt: winnerExpSeconds,
        refreshedConnectors: [],
        refreshedSecrets: [],
      });
    });
    if (!releaseLoser.settled()) {
      releaseLoser.resolve(undefined);
    }
    await Promise.allSettled([pendingLoser]);
    if (!outcome.ok) {
      throw outcome.error;
    }

    const [listedA] = await listPersonalCodex(memberA.actor);
    const [listedB] = await listPersonalCodex(memberB.actor);
    expect(listedA).toMatchObject({ needsReconnect: false });
    expect(listedB).toMatchObject({ needsReconnect: false });
  });

  it("heals siblings back to needsReconnect=false when a concurrent loser marks reconnect before the winner persists", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const sharedAccountId = `acct_race_b_${randomUUID()}`;
    const sharedEmail = `race-b-${randomUUID()}@example.test`;
    const sharedRefreshToken = `rt_race_b_1_${randomUUID()}`;
    const healedRefreshToken = `rt_race_b_2_${randomUUID()}`;
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const healedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);
    const healedAccessToken = makeCodexJwt({
      exp: healedExpSeconds,
      jti: `at_race_b_healed_${randomUUID()}`,
    });

    const memberA = await createCodexChatActor();
    const memberB = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const authJson = makeCodexAuthJson({
      accountId: sharedAccountId,
      rawAccountId: sharedAccountId,
      email: sharedEmail,
      refreshToken: sharedRefreshToken,
      accessTokenExpiresAt: expFutureSeconds,
      idTokenExpiresAt: expFutureSeconds,
    });
    const { providerId: idA } = await runs.createPersonalModelProvider(
      memberA.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: authJson },
      },
    );
    const { providerId: idB } = await runs.createPersonalModelProvider(
      memberB.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: authJson },
      },
    );

    const runA = await memberA.sendChatRun(memberA.actor, {
      model: "gpt-6-sol",
      prompt: "Concurrent race B winner",
    });
    const execA = await memberA.executionInput(runA.runId);
    const runB = await memberB.sendChatRun(memberB.actor, {
      model: "gpt-6-sol",
      prompt: "Concurrent race B loser",
    });
    const execB = await memberB.executionInput(runB.runId);

    // Confirm both bindings so shared usage is visible in Settings > Models
    // before Race B begins.
    const usageApp = setupApp({ context, routes: settingsRoutes })(
      webhookSubscriptionUsageContract,
    );
    mockNow(BASE_TIME + 1000);
    await expect(
      accept(
        usageApp.publish({
          headers: { authorization: `Bearer ${execA.firewallToken}` },
          body: {
            accountId: idA,
            endpoint: "codex_usage",
            observedAtMs: now(),
            httpStatus: 200,
            responseBody: makeChatgptUsageJson(now(), 45),
          },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { status: "published" } });
    mockNow(BASE_TIME + 1500);
    await expect(
      accept(
        usageApp.publish({
          headers: { authorization: `Bearer ${execB.firewallToken}` },
          body: {
            accountId: idB,
            endpoint: "codex_usage",
            observedAtMs: now(),
            httpStatus: 200,
            responseBody: makeChatgptUsageJson(now(), 45),
          },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { status: "published" } });
    mockNow(BASE_TIME + 2000);

    const winnerStarted = createDeferredPromise<void>(context.signal);
    const releaseWinner = createDeferredPromise<void>(context.signal);
    let callCount = 0;
    server.use(
      codexRefreshHandler([sharedRefreshToken], async () => {
        callCount += 1;
        if (callCount === 1) {
          winnerStarted.resolve(undefined);
          await releaseWinner.promise;
          return HttpResponse.json({
            access_token: healedAccessToken,
            refresh_token: healedRefreshToken,
          });
        }
        return HttpResponse.json(
          {
            error: {
              code: "refresh_token_reused",
              message: "Refresh token already used",
            },
          },
          { status: 401 },
        );
      }),
    );

    const pendingWinner = firewall.requestFirewallAuth(
      { authorization: `Bearer ${execA.firewallToken}` },
      codexFirewallAuthBody(true),
      [200],
    );
    const outcome = await settleIncludingAbort(async () => {
      await Promise.race([
        winnerStarted.promise,
        pendingWinner.then(() => {
          throw new Error("Winner forceRefresh did not reach OpenAI");
        }),
      ]);

      // Loser fails and marks BOTH siblings needsReconnect = true first.
      const loserRes = await firewall.requestFirewallAuth(
        { authorization: `Bearer ${execB.firewallToken}` },
        codexFirewallAuthBody(true),
        [502],
      );
      expect(loserRes.body).toMatchObject({
        error: {
          code: "TOKEN_REFRESH_FAILED",
          failureReason: "reconnect_required",
        },
      });
      const markedB = await getPersonalSubscription(memberB.actor, idB);
      expect(markedB).toMatchObject({
        needsReconnect: true,
        lastRefreshErrorCode: "refresh_token_reused",
      });
      expect(markedB.subscriptionUsage).toBeUndefined();

      // Winner returns from OpenAI and heals all siblings with clearReconnectState: true.
      releaseWinner.resolve(undefined);
      const winnerRes = await pendingWinner;
      expect(winnerRes.body).toMatchObject({
        headers: { Authorization: `Bearer ${healedAccessToken}` },
        refreshedConnectors: ["codex-oauth-token"],
      });
    });
    if (!releaseWinner.settled()) {
      releaseWinner.resolve(undefined);
    }
    await Promise.allSettled([pendingWinner]);
    if (!outcome.ok) {
      throw outcome.error;
    }

    const healedA = await getPersonalSubscription(memberA.actor, idA);
    const healedB = await getPersonalSubscription(memberB.actor, idB);
    expect(healedA).toMatchObject({
      needsReconnect: false,
      lastRefreshErrorCode: null,
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
    expect(healedB).toMatchObject({
      needsReconnect: false,
      lastRefreshErrorCode: null,
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });

    const followUpB = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execB.firewallToken}` },
      codexFirewallAuthBody(false),
      [200],
    );
    expect(followUpB.body).toMatchObject({
      headers: { Authorization: `Bearer ${healedAccessToken}` },
    });
  });

  it("self-heals member Codex bindings on webhook:complete invalid_credentials and skips during cooldown", async () => {
    mockSecretKmsApplicationEnvHttp();
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const webhooks = createWebhookCallbackApi(context);
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    const healedExpSeconds = Math.floor((BASE_TIME + 10 * DAY_MS) / 1000);

    const healAccountId = `acct_comp_heal_${randomUUID()}`;
    const healEmail = `comp-heal-${randomUUID()}@example.test`;
    const healRefreshToken = `rt_comp_heal_1_${randomUUID()}`;
    const healRotatedToken = `rt_comp_heal_2_${randomUUID()}`;
    const healAccessToken = makeCodexJwt({
      exp: healedExpSeconds,
      jti: `at_comp_healed_${randomUUID()}`,
    });

    const memberA = await createCodexChatActor();
    const memberB = await createCodexChatActor();
    const healAuthJson = makeCodexAuthJson({
      accountId: healAccountId,
      rawAccountId: healAccountId,
      email: healEmail,
      refreshToken: healRefreshToken,
      accessTokenExpiresAt: expFutureSeconds,
      idTokenExpiresAt: expFutureSeconds,
    });
    await runs.createPersonalModelProvider(memberA.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: healAuthJson },
    });
    await runs.createPersonalModelProvider(memberB.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: { CODEX_AUTH_JSON: healAuthJson },
    });

    const refreshCalls: string[] = [];
    let decrypts = 0;
    server.use(
      http.post("https://kms.us-west-2.amazonaws.com/", ({ request }) => {
        if (request.headers.get("x-amz-target") === "TrentService.Decrypt") {
          decrypts += 1;
        }
        return undefined;
      }),
      codexRefreshHandler(
        [healRefreshToken, healRotatedToken],
        (refreshToken) => {
          refreshCalls.push(refreshToken);
          return HttpResponse.json({
            access_token: healAccessToken,
            refresh_token: healRotatedToken,
          });
        },
      ),
    );

    const runA = await memberA.sendChatRun(memberA.actor, {
      model: "gpt-6-sol",
      prompt: "Exit with invalid_credentials for self-heal",
    });
    const execA = await memberA.executionInput(runA.runId);
    const runB = await memberB.sendChatRun(memberB.actor, {
      model: "gpt-6-sol",
      prompt: "Sibling run observing healed token and cooldown",
    });
    const execB = await memberB.executionInput(runB.runId);

    await webhooks.requestAgentComplete(
      {
        runId: runA.runId,
        exitCode: 1,
        failureReason: "invalid_credentials",
      },
      { authorization: `Bearer ${execA.sandboxToken}` },
      [200],
    );
    expect(refreshCalls).toStrictEqual([healRefreshToken]);

    // Sibling B now has the healed token in DB.
    const checkB = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execB.firewallToken}` },
      codexFirewallAuthBody(false),
      [200],
    );
    expect(checkB.body).toMatchObject({
      headers: {
        Authorization: `Bearer ${healAccessToken}`,
        "ChatGPT-Account-ID": healAccountId,
      },
    });

    // Completing during cooldown needs neither an exchange nor plaintext credentials.
    expect(decrypts).toBeGreaterThan(0);
    const beforeCompletion = decrypts;
    await webhooks.requestAgentComplete(
      {
        runId: runB.runId,
        exitCode: 1,
        failureReason: "invalid_credentials",
      },
      { authorization: `Bearer ${execB.sandboxToken}` },
      [200],
    );
    expect(refreshCalls).toStrictEqual([healRefreshToken]);
    expect(decrypts).toBe(beforeCompletion);
  });

  it("marks member Codex siblings needsReconnect on webhook:complete invalid_credentials and skips when already marked", async () => {
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const webhooks = createWebhookCallbackApi(context);
    const runs = createRunsApi(context);
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);

    const deadAccountId = `acct_comp_dead_${randomUUID()}`;
    const deadEmail = `comp-dead-${randomUUID()}@example.test`;
    const deadRefreshToken = `rt_comp_dead_${randomUUID()}`;
    const memberC = await createCodexChatActor();
    const memberD = await createCodexChatActor();
    const deadAuthJson = makeCodexAuthJson({
      accountId: deadAccountId,
      rawAccountId: deadAccountId,
      email: deadEmail,
      refreshToken: deadRefreshToken,
      accessTokenExpiresAt: expFutureSeconds,
      idTokenExpiresAt: expFutureSeconds,
    });
    const { providerId: deadIdC } = await runs.createPersonalModelProvider(
      memberC.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: deadAuthJson },
      },
    );
    const { providerId: deadIdD } = await runs.createPersonalModelProvider(
      memberD.actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: { CODEX_AUTH_JSON: deadAuthJson },
      },
    );

    const refreshCalls: string[] = [];
    server.use(
      codexRefreshHandler([deadRefreshToken], (refreshToken) => {
        refreshCalls.push(refreshToken);
        return HttpResponse.json(
          {
            error: {
              code: "token_expired",
              message:
                "Could not validate your token. Please try signing in again.",
            },
          },
          { status: 401 },
        );
      }),
    );

    const runC = await memberC.sendChatRun(memberC.actor, {
      model: "gpt-6-sol",
      prompt: "Exit with invalid_credentials for terminal mark",
    });
    const execC = await memberC.executionInput(runC.runId);
    const runD = await memberD.sendChatRun(memberD.actor, {
      model: "gpt-6-sol",
      prompt: "Second sibling exiting after already marked",
    });
    const execD = await memberD.executionInput(runD.runId);

    await webhooks.requestAgentComplete(
      {
        runId: runC.runId,
        exitCode: 1,
        failureReason: "invalid_credentials",
      },
      { authorization: `Bearer ${execC.sandboxToken}` },
      [200],
    );
    expect(refreshCalls).toStrictEqual([deadRefreshToken]);

    const [listedC] = await listPersonalCodex(memberC.actor);
    const [listedD] = await listPersonalCodex(memberD.actor);
    expect(listedC).toMatchObject({
      id: deadIdC,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_expired",
    });
    expect(listedD).toMatchObject({
      id: deadIdD,
      needsReconnect: true,
      lastRefreshErrorCode: "refresh_token_expired",
    });

    // Sibling D is already marked needsReconnect; completion must not call OpenAI again.
    await webhooks.requestAgentComplete(
      {
        runId: runD.runId,
        exitCode: 1,
        failureReason: "invalid_credentials",
      },
      { authorization: `Bearer ${execD.sandboxToken}` },
      [200],
    );
    expect(refreshCalls).toStrictEqual([deadRefreshToken]);
  });

  it("classifies KMS decryption failures as TOKEN_ACCESS_RESOLUTION_FAILED and OAuth client misconfiguration as 500", async () => {
    mockSecretKmsApplicationEnvHttp();
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-runtime-client-id");
    mockNow(BASE_TIME);

    const owner = await createCodexChatActor();
    const runs = createRunsApi(context);
    const firewall = createFirewallApi(context);
    const refreshToken = `rt_err_boundary_${randomUUID()}`;
    const expFutureSeconds = Math.floor((BASE_TIME + 5 * DAY_MS) / 1000);
    await runs.createPersonalModelProvider(owner.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({
          accountId: `acct_err_boundary_${randomUUID()}`,
          email: `err-boundary-${randomUUID()}@example.test`,
          refreshToken,
          accessTokenExpiresAt: expFutureSeconds,
          idTokenExpiresAt: expFutureSeconds,
        }),
      },
    });
    const run = await owner.sendChatRun(owner.actor, {
      model: "gpt-6-sol",
      prompt: "Verify Codex decryption and client misconfiguration errors",
    });
    const exec = await owner.executionInput(run.runId);

    const refreshCalls: string[] = [];
    let failDecrypt = true;
    server.use(
      codexRefreshHandler([refreshToken], (token) => {
        refreshCalls.push(token);
        return HttpResponse.json({
          access_token: makeCodexJwt({ exp: expFutureSeconds }),
          refresh_token: `rt_unused_${randomUUID()}`,
        });
      }),
      http.post("https://kms.us-west-2.amazonaws.com/", ({ request }) => {
        if (
          failDecrypt &&
          request.headers.get("x-amz-target") === "TrentService.Decrypt"
        ) {
          return HttpResponse.json(
            { __type: "InvalidCiphertextException" },
            {
              status: 400,
              headers: { "content-type": "application/x-amz-json-1.1" },
            },
          );
        }
        return undefined;
      }),
    );

    const headers = { authorization: `Bearer ${exec.firewallToken}` };
    const cachedDecryptFailure = await firewall.requestFirewallAuth(
      headers,
      codexFirewallAuthBody(false),
      [502],
    );
    expect(cachedDecryptFailure.body).toMatchObject({
      error: {
        code: "TOKEN_ACCESS_RESOLUTION_FAILED",
        connectors: ["codex-oauth-token"],
      },
    });

    const refreshDecryptFailure = await firewall.requestFirewallAuth(
      headers,
      codexFirewallAuthBody(true),
      [502],
    );
    expect(refreshDecryptFailure.body).toMatchObject({
      error: {
        code: "TOKEN_ACCESS_RESOLUTION_FAILED",
        connectors: ["codex-oauth-token"],
      },
    });
    expect(refreshCalls).toStrictEqual([]);

    // Missing server OAuth client configuration returns 500, not upstream_provider 502.
    failDecrypt = false;
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", undefined);
    const misconfigured = await firewall.requestFirewallAuth(
      headers,
      codexFirewallAuthBody(true),
      [500],
    );
    expect(misconfigured.body).toStrictEqual({
      error: "Internal server error",
    });
    expect(refreshCalls).toStrictEqual([]);
  });
});
