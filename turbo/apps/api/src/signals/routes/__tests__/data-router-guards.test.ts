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
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { chatEventsRoutes } from "../chat-events";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesRoutes } from "../remote-devices";
import { threadNodeContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { nodeTunnelRoutes } from "../node-tunnel";
import { cronProactiveRoutes } from "../cron-proactive";
import { dataRouterHistoryRoutes } from "../data-router-history";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { webhooksAgentDataRequestRoutes } from "../webhooks-agent-data-request";
import { createBddApi } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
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
import { postCreditPurchaseInvoicePaid } from "./helpers/stripe-billing-webhook";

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
  "proactive runs omit Data Router access and keep computers private across delegation",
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
    const computers = createComputerUseBddApi(context);
    const [group, { hostId, connection }] = await Promise.all([
      runs.configureRunnerGroup(),
      computers.startComputerUseHost(actor),
    ]);
    // A known host ID must not reveal a computer to the brief or its child.
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    async function directory(runToken: string) {
      const response = await accept(
        devices.listForRun({
          headers: bearer(runToken),
          query: { inspect: hostId },
        }),
        [200],
      );
      return response.body;
    }

    const [listed] = await Promise.all([
      accept(devices.list({ headers: clerkHeaders }), [200]),
      accept(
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
      ),
    ]);
    expect(listed.body.devices).toMatchObject([{ id: hostId }]);
    const ordinaryExecution = await runs.nextReceivedExecution(group);
    expect(ordinaryExecution.platformEnvironment.OKOU_DATA_ROUTER_URL).toBe(
      endpoint,
    );
    const ordinaryToken = ordinaryExecution.platformEnvironment.OKOU_TOKEN;
    if (!ordinaryToken) {
      throw new Error("Expected OKOU_TOKEN on ordinary execution");
    }
    const [ordinary] = await Promise.all([
      directory(ordinaryToken),
      accept(history.list({ headers: bearer(ordinaryToken) }), [200]),
    ]);
    expect(ordinary).toMatchObject({
      chatThreadId: ordinaryExecution.platformEnvironment.OKOU_CHAT_THREAD_ID,
      devices: [{ id: hostId }],
    });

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
        completion: {},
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
    // Suggestions default to off, so the brief omits the curation phase.
    expect(proactiveExecution.prompt).toContain("# Morning Brief");
    expect(proactiveExecution.prompt).not.toContain("## Maintain suggestions");

    const okouToken = proactiveExecution.platformEnvironment.OKOU_TOKEN;
    expect(okouToken).toBeTruthy();
    if (!okouToken) {
      throw new Error("Expected OKOU_TOKEN on proactive execution");
    }
    expect(
      proactiveExecution.platformEnvironment.OKOU_SANDBOX_NODE,
    ).toBeUndefined();
    expect(proactiveExecution.platformEnvironment.OKOU_LIVE_AGENT_CONTEXT).toBe(
      "1",
    );
    const ordinaryThread =
      ordinaryExecution.platformEnvironment.OKOU_CHAT_THREAD_ID;
    const proactiveThread =
      proactiveExecution.platformEnvironment.OKOU_CHAT_THREAD_ID;
    if (!ordinaryThread || !proactiveThread) {
      throw new Error("Expected both Thread IDs");
    }
    const nodes = setupApp({ context, routes: nodeTunnelRoutes })(
      threadNodeContract,
    );
    const [brief] = await Promise.all([
      directory(okouToken),
      accept(
        nodes.register({
          headers: bearer(okouToken),
          body: {
            irohTransport: {
              endpointId: "a".repeat(64),
              proofTimestamp: 1,
              endpointProof: "a".repeat(86),
              directAddrs: ["127.0.0.1:8000"],
              relayUrls: [],
            },
          },
        }),
        [403],
      ),
      accept(
        nodes.connectV3({
          headers: bearer(okouToken),
          query: { service: "sandbox" },
          body: { threadId: ordinaryThread, target: "tcp://127.0.0.1:38657" },
        }),
        [403],
      ),
      accept(
        nodes.connectV3({
          headers: clerkHeaders,
          query: { service: "sandbox" },
          body: { threadId: proactiveThread, target: "svc:agent:context" },
        }),
        [404],
      ),
    ]);
    expect(brief).toStrictEqual({
      chatThreadId: proactiveExecution.platformEnvironment.OKOU_CHAT_THREAD_ID,
      devices: [],
    });
    const send = setupApp({ context, routes: chatEventsRoutes })(
      chatEventsContract,
    );
    const prompt = "Delegate from the morning brief";
    await accept(
      send.send({
        headers: bearer(okouToken),
        body: {
          prompt,
          clientEventId: randomUUID(),
          model: null,
          hasTextContent: true,
          userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
        },
      }),
      [201],
    );
    const child = await runs.nextReceivedExecution(group);
    expect(child.platformEnvironment.OKOU_SANDBOX_NODE).toBeUndefined();
    const childToken = child.platformEnvironment.OKOU_TOKEN;
    if (!childToken) {
      throw new Error("Expected child Run token");
    }
    const [delegated] = await Promise.all([
      directory(childToken),
      accept(
        nodes.register({
          headers: bearer(childToken),
          body: {
            irohTransport: {
              endpointId: "a".repeat(64),
              proofTimestamp: 1,
              endpointProof: "a".repeat(86),
              directAddrs: ["127.0.0.1:8000"],
              relayUrls: [],
            },
          },
        }),
        [403],
      ),
      accept(history.list({ headers: bearer(okouToken) }), [403]),
    ]);
    expect(delegated).toStrictEqual({
      chatThreadId: child.platformEnvironment.OKOU_CHAT_THREAD_ID,
      devices: [],
    });
    await computers.stopComputerUseHost(connection);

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
  "limited-free-1 caps Data Router spend at min(1000, run budget) with a 5s lease and fails closed on billing errors",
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
    const req3 = randomUUID();
    const req4 = randomUUID();
    const creditsByRequest = new Map<string, number>([
      [req1, 499],
      [req2, 1],
      [req3, 499],
      [req4, 1],
    ]);
    const billing = createRouterBillingMock(endpoint, creditsByRequest);

    const { actor, execution } = await launchLimitedFreeRun(
      "Analyze social profiles on free plan",
    );
    if (!actor.orgId) {
      throw new Error("Expected organization member");
    }
    const headers = bearer(execution.firewallToken);

    // First call before any registered request does not hit billing_get and gets a 5s lease.
    const initial = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billing.calls).toBe(0);
    expect(initial.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    // With 1,000 onboarding credits, min(1000, min(1000, max(500, 100))) = 500.
    // At 499 credits (< 500), firewall auth still succeeds with a 5s lease.
    await registerDataRequest(execution.sandboxToken, execution.runId, req1);
    const underLimit = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billing.calls).toBe(1);
    expect(underLimit.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    // If billing_get fails, fail closed with 502.
    billing.setFail(true);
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
    billing.setFail(false);

    // At 500 credits (>= 500), Data Router firewall auth is blocked with 402.
    await registerDataRequest(execution.sandboxToken, execution.runId, req2);
    const blockedAt500 = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blockedAt500.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining("500 Data Router credits"),
      },
    });

    // Adding 15,000 credits raises 1/10 share to 1,600, which limited-free-1 still caps at 1,000.
    await postCreditPurchaseInvoicePaid(context.signal, {
      orgId: actor.orgId,
      credits: 15_000,
    });
    await registerDataRequest(execution.sandboxToken, execution.runId, req3);
    const underFreeCap = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(underFreeCap.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    await registerDataRequest(execution.sandboxToken, execution.runId, req4);
    const blockedAtFreeCap = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blockedAtFreeCap.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining("1000 Data Router credits"),
      },
    });
  },
);

function createRouterBillingMock(
  endpoint: string,
  creditsByRequest: ReadonlyMap<string, number>,
) {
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
  return {
    get calls() {
      return billingCalls;
    },
    setFail(value: boolean) {
      failBilling = value;
    },
  };
}

async function completeTestRun(execution: {
  readonly runId: string;
  readonly sandboxToken: string;
  readonly cliAgentType: string;
  readonly piSessionId?: string | null;
}) {
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      completion: {},
    },
    bearer(execution.sandboxToken),
    [200],
  );
  await flushWaitUntilForTest();
}

test(
  "paid plans cap Data Router spend at 1/10 of spendable credits with a 5s lease and fail closed on billing errors",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-pro-share.example.test/mcp";
    const token = "synthetic-pro-router-token";
    const fixedNowMs = Date.parse("2026-12-10T10:00:00Z");
    mockNow(fixedNowMs);
    const owner = await publicChatActor(context, {
      tier: "pro",
      stripeTransport: "http",
      clockTime: fixedNowMs,
      optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
    });
    mockNow(fixedNowMs);
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    const creditsByRequest = new Map<string, number>();
    const billing = createRouterBillingMock(endpoint, creditsByRequest);

    const openingCredits = (await runs.readBillingStatus(owner.actor)).credits;
    expect(openingCredits).toBeGreaterThan(5000);
    const shareBudget = Math.floor(openingCredits / 10);

    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Heavy research on Pro plan",
    });
    const execution = await owner.executionInput(launched.runId);
    const headers = bearer(execution.firewallToken);

    // First call before any registered request skips billing_get and uses a 5s lease.
    const initial = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billing.calls).toBe(0);
    expect(initial.body).toMatchObject({
      headers: { Authorization: `Bearer ${token}` },
      resolvedSecrets: ["OKOU_DATA_TOKEN"],
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    const req1 = randomUUID();
    const req2 = randomUUID();
    creditsByRequest.set(req1, shareBudget - 1);
    creditsByRequest.set(req2, 1);

    await registerDataRequest(execution.sandboxToken, execution.runId, req1);
    const underShare = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    expect(billing.calls).toBe(1);
    expect(underShare.body).toMatchObject({
      expiresAt: Math.floor(fixedNowMs / 1000) + 5,
    });

    // Paid runs also fail closed when billing_get fails.
    billing.setFail(true);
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
    billing.setFail(false);

    await registerDataRequest(execution.sandboxToken, execution.runId, req2);
    const blocked = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blocked.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining(`${shareBudget} Data Router credits`),
      },
    });
  },
);

test(
  "paid plans enforce the 500-credit minimum per-run Data Router budget when 1/10 of balance is below 500",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-pro-floor.example.test/mcp";
    const token = "synthetic-pro-floor-token";
    const fixedNowMs = Date.parse("2026-12-10T10:00:00Z");
    mockNow(fixedNowMs);
    const owner = await publicChatActor(context, {
      tier: "pro",
      stripeTransport: "http",
      clockTime: fixedNowMs,
      optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
    });
    mockNow(fixedNowMs);
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    const creditsByRequest = new Map<string, number>();
    createRouterBillingMock(endpoint, creditsByRequest);

    const openingCredits = (await runs.readBillingStatus(owner.actor)).credits;
    expect(openingCredits).toBeGreaterThan(2000);

    // Drain balance to exactly 2,000 credits (floor(2000 / 10) = 200 -> min 500).
    const drainRun = await owner.sendChatRun(owner.actor, {
      prompt: "Drain credits to 2000",
    });
    const drainExec = await owner.executionInput(drainRun.runId);
    const drainReq = randomUUID();
    creditsByRequest.set(drainReq, openingCredits - 2000);
    await registerDataRequest(
      drainExec.sandboxToken,
      drainExec.runId,
      drainReq,
    );
    await completeTestRun(drainExec);
    await expect(runs.readBillingStatus(owner.actor)).resolves.toMatchObject({
      credits: 2000,
    });

    const floorRun = await owner.sendChatRun(owner.actor, {
      prompt: "Research with 2000 credits remaining",
    });
    const floorExec = await owner.executionInput(floorRun.runId);
    const headers = bearer(floorExec.firewallToken);
    const req1 = randomUUID();
    const req2 = randomUUID();
    creditsByRequest.set(req1, 499);
    creditsByRequest.set(req2, 1);

    await registerDataRequest(floorExec.sandboxToken, floorExec.runId, req1);
    await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    await registerDataRequest(floorExec.sandboxToken, floorExec.runId, req2);
    const blocked = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blocked.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining("500 Data Router credits"),
      },
    });
  },
);

test(
  "per-run Data Router budget is capped at remaining spendable credits when balance is below 500",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-low-balance.example.test/mcp";
    const token = "synthetic-low-balance-token";
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    const fixedNowMs = Date.parse("2026-12-10T10:00:00Z");
    mockNow(fixedNowMs);
    const creditsByRequest = new Map<string, number>();
    createRouterBillingMock(endpoint, creditsByRequest);

    // Start with 1,000 onboarding credits and settle 800 to leave exactly 200.
    const {
      actor,
      group,
      execution: drainExec,
    } = await launchLimitedFreeRun("Drain balance to 200 credits");
    const drainReq = randomUUID();
    creditsByRequest.set(drainReq, 800);
    await registerDataRequest(
      drainExec.sandboxToken,
      drainExec.runId,
      drainReq,
    );
    await completeTestRun(drainExec);

    await accept(
      chats.requestSendEvent(
        actor,
        {
          prompt: "Research with 200 credits remaining",
          clientEventId: randomUUID(),
          model: null,
        },
        [201],
      ),
      [201],
    );
    const lowExec = await runs.nextReceivedExecution(group);
    const headers = bearer(lowExec.firewallToken);
    const req1 = randomUUID();
    const req2 = randomUUID();
    creditsByRequest.set(req1, 199);
    creditsByRequest.set(req2, 1);

    await registerDataRequest(lowExec.sandboxToken, lowExec.runId, req1);
    await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [200],
    );
    await registerDataRequest(lowExec.sandboxToken, lowExec.runId, req2);
    const blocked = await firewall.requestFirewallAuth(
      headers,
      { authHeaders: dataRouterAuthHeaders(), firewallBillable: true },
      [402],
    );
    expect(blocked.body).toMatchObject({
      error: {
        code: "INSUFFICIENT_CREDITS",
        message: expect.stringContaining("200 Data Router credits"),
      },
    });
    expect(now()).toBeGreaterThan(0);
  },
);
