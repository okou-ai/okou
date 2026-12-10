import { randomUUID } from "node:crypto";
import { cronProactiveContract } from "@okouai/api-contracts/contracts/cron";
import {
  dataRouterHistoryContract,
  runDataRouterRequestContract,
} from "@okouai/api-contracts/contracts/data-router";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronProactiveRoutes } from "../cron-proactive";
import { dataRouterHistoryRoutes } from "../data-router-history";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { webhooksAgentDataRequestRoutes } from "../webhooks-agent-data-request";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chats = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const firewall = createFirewallApi(context);
const registrations = setupApp({
  context,
  routes: webhooksAgentDataRequestRoutes,
})(runDataRouterRequestContract);
const history = setupApp({
  context,
  routes: dataRouterHistoryRoutes,
})(dataRouterHistoryContract);
const morningBrief = setupApp({
  context,
  routes: morningBriefPreferenceRoutes,
})(morningBriefPreferenceContract);
const onboarding = setupApp({
  context,
  routes: onboardingCompleteRoutes,
})(onboardingCompleteContract);
const cronProactive = setupApp({
  context,
  routes: cronProactiveRoutes,
})(cronProactiveContract);

const clerkHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

function dataRouterAuthHeaders() {
  return {
    Authorization: `Bearer ${secretTemplate("OKOU_DATA_TOKEN")}`,
  };
}

function registerDataRequest(
  sandboxToken: string,
  runId: string,
  requestId: string,
) {
  return accept(
    registrations.register({
      headers: bearer(sandboxToken),
      body: { runId, requestId },
    }),
    [200],
  );
}

async function launchLimitedFreeRun(prompt: string) {
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-free-openrouter-key");
  const actor = bdd.user({ orgRole: "org:admin" });
  if (!actor.orgId) {
    throw new Error("Expected organization member");
  }
  await Promise.all([
    deliverOrganizationCreated(context, actor),
    createStore().set(
      seedOrgMembership$,
      { orgId: actor.orgId, userId: actor.userId, role: "admin" },
      context.signal,
    ),
  ]);
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:admin",
  );
  await accept(
    onboarding.complete({
      headers: clerkHeaders,
      body: { timezone: "UTC" },
    }),
    [200],
  );
  await accept(
    chats.requestSendEvent(
      actor,
      {
        prompt,
        clientEventId: randomUUID(),
        model: null,
      },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(group);
  return { actor, group, execution };
}

test(
  "proactive runs omit Data Router environment, token capability, prompt guidance, and firewall auth",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-proactive-guard.example.test/mcp";
    const token = "synthetic-proactive-router-token";
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    mockNow(Date.parse("2020-01-01T00:00:00Z"));
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-openrouter-key");

    const actor = bdd.user({ orgRole: "org:admin" });
    if (!actor.orgId) {
      throw new Error("Expected organization member");
    }
    await Promise.all([
      deliverOrganizationCreated(context, actor),
      createStore().set(
        seedOrgMembership$,
        { orgId: actor.orgId, userId: actor.userId, role: "admin" },
        context.signal,
      ),
    ]);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      "org:admin",
    );
    await accept(
      onboarding.complete({
        headers: clerkHeaders,
        body: { timezone: "UTC" },
      }),
      [200],
    );
    await accept(
      morningBrief.update({ headers: clerkHeaders, body: { enabled: true } }),
      [200],
    );
    // Establish recent member activity so the proactive schedule dispatches.
    mockNow(Date.parse("2020-01-01T06:59:30Z"));
    const group = await runs.configureRunnerGroup();
    await accept(
      chats.requestSendEvent(
        actor,
        {
          prompt: "Ordinary chat run before morning brief",
          clientEventId: randomUUID(),
          model: null,
        },
        [201],
      ),
      [201],
    );
    const ordinaryExecution = await runs.nextReceivedExecution(group);
    expect(ordinaryExecution.platformEnvironment.OKOU_DATA_ROUTER_URL).toBe(
      endpoint,
    );
    const ordinaryToken = ordinaryExecution.platformEnvironment.OKOU_TOKEN;
    if (!ordinaryToken) {
      throw new Error("Expected OKOU_TOKEN on ordinary execution");
    }
    await accept(history.list({ headers: bearer(ordinaryToken) }), [200]);

    mockNow(Date.parse("2020-01-01T07:00:00Z"));
    const dispatched = await accept(
      cronProactive.dispatch({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(dispatched.body.enqueued).toBeGreaterThanOrEqual(1);
    await callbacks.requestAgentComplete(
      {
        runId: ordinaryExecution.runId,
        exitCode: 0,
        completion: {
          cliAgentType: ordinaryExecution.cliAgentType,
          cliAgentSessionId:
            ordinaryExecution.piSessionId ??
            `ordinary-${ordinaryExecution.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      bearer(ordinaryExecution.sandboxToken),
      [200],
    );
    await flushWaitUntilForTest();

    const proactiveExecution = await runs.nextReceivedExecution(group);
    expect(
      proactiveExecution.platformEnvironment.OKOU_DATA_ROUTER_URL,
    ).toBeUndefined();
    expect(
      (proactiveExecution.firewalls ?? []).some((entry) => {
        return entry.kind === "inline" && entry.firewall.name === "data-router";
      }),
    ).toBeFalsy();
    expect(proactiveExecution.billableFirewalls).not.toContain("data-router");
    expect(proactiveExecution.appendSystemPrompt ?? "").not.toContain(
      "okou data tools",
    );
    expect(proactiveExecution.appendSystemPrompt ?? "").not.toContain(
      "Managed research data",
    );

    const okouToken = proactiveExecution.platformEnvironment.OKOU_TOKEN;
    expect(okouToken).toBeTruthy();
    if (!okouToken) {
      throw new Error("Expected OKOU_TOKEN on proactive execution");
    }
    await accept(history.list({ headers: bearer(okouToken) }), [403]);

    const firewallHeaders = bearer(proactiveExecution.firewallToken);
    const deniedBillable = await firewall.requestFirewallAuth(
      firewallHeaders,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [403],
    );
    expect(deniedBillable.body).toMatchObject({
      error: { code: "FORBIDDEN" },
    });
    const deniedNonBillable = await firewall.requestFirewallAuth(
      firewallHeaders,
      { authHeaders: dataRouterAuthHeaders() },
      [403],
    );
    expect(deniedNonBillable.body).toMatchObject({
      error: { code: "FORBIDDEN" },
    });
  },
);

test(
  "limited-free-1 caps Data Router spend at 1000 credits per run with a 5s lease and fails closed on billing errors",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-free-cap.example.test/mcp";
    const token = "synthetic-free-cap-token";
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    const fixedNowMs = Date.parse("2026-12-10T10:00:00Z");
    mockNow(fixedNowMs);

    const req1 = randomUUID();
    const req2 = randomUUID();
    const creditsByRequest = new Map<string, number>([
      [req1, 999],
      [req2, 1],
    ]);
    let billingCalls = 0;
    let failBilling = false;
    server.use(
      http.post(endpoint, async ({ request }) => {
        billingCalls += 1;
        if (failBilling) {
          return HttpResponse.text("upstream unavailable", { status: 500 });
        }
        const body = (await request.json()) as {
          params?: { arguments?: { requestIds?: string[] } };
        };
        const ids = body.params?.arguments?.requestIds ?? [];
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: 1,
          result: {
            structuredContent: {
              records: ids
                .filter((id) => {
                  return creditsByRequest.has(id);
                })
                .map((id) => {
                  return {
                    requestId: id,
                    credits: creditsByRequest.get(id) ?? 0,
                  };
                }),
            },
          },
        });
      }),
    );

    const { execution } = await launchLimitedFreeRun(
      "Analyze social profiles on free plan",
    );
    const headers = bearer(execution.firewallToken);

    // First call before any registered request does not hit billing_get and gets a 5s lease.
    const initial = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billingCalls).toBe(0);
    expect(initial.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    // At 999 credits (< 1000), firewall auth still succeeds with a 5s lease.
    await registerDataRequest(execution.sandboxToken, execution.runId, req1);
    const underLimit = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billingCalls).toBe(1);
    expect(underLimit.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    // If billing_get fails on a limited-free-1 run, fail closed with 502.
    failBilling = true;
    const unavailable = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [502],
    );
    expect(unavailable.body).toMatchObject({
      error: {
        code: "TOKEN_ACCESS_RESOLUTION_FAILED",
        failureReason: "upstream_provider",
      },
    });
    failBilling = false;

    // At 1000 credits (>= 1000), Data Router firewall auth is blocked with 402.
    await registerDataRequest(execution.sandboxToken, execution.runId, req2);
    const blocked = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blocked.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining("1000 Data Router credits per run"),
      },
    });
  },
);

test(
  "paid plans are not capped at 1000 Data Router credits per run",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-pro-uncapped.example.test/mcp";
    const token = "synthetic-pro-router-token";
    const owner = await publicChatActor(context, {
      tier: "pro",
      stripeTransport: "http",
      optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
    });
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    let billingCalls = 0;
    server.use(
      http.post(endpoint, () => {
        billingCalls += 1;
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: 1,
          result: { structuredContent: { records: [] } },
        });
      }),
    );

    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Heavy research on Pro plan",
    });
    const execution = await owner.executionInput(launched.runId);
    await registerDataRequest(
      execution.sandboxToken,
      execution.runId,
      randomUUID(),
    );

    const allowed = await firewall.requestFirewallAuth(
      bearer(execution.firewallToken),
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(allowed.body).toMatchObject({
      headers: { Authorization: `Bearer ${token}` },
      resolvedSecrets: ["OKOU_DATA_TOKEN"],
    });
    expect(billingCalls).toBe(0);
    expect(now()).toBeGreaterThan(0);
  },
);
