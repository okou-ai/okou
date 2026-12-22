import { randomUUID } from "node:crypto";
import {
  dataRouterHistoryContract,
  runDataRouterRequestContract,
} from "@okouai/api-contracts/contracts/data-router";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { dataRouterHistoryRoutes } from "../data-router-history";
import { webhooksAgentDataRequestRoutes } from "../webhooks-agent-data-request";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import {
  configureDataReceipts,
  dataReceiptClient,
} from "./helpers/data-router-receipts";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const firewall = createFirewallApi(context);
const freeCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});
const registrations = setupApp({
  context,
  routes: webhooksAgentDataRequestRoutes,
})(runDataRouterRequestContract);
const history = setupApp({
  context,
  routes: dataRouterHistoryRoutes,
})(dataRouterHistoryContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}
function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

function register(input: RunnerExecutionInput, requestId: string) {
  return accept(
    registrations.register({
      headers: bearer(input.sandboxToken),
      body: { runId: input.runId, requestId },
    }),
    [200],
  );
}

async function complete(input: RunnerExecutionInput) {
  const terminal = await callbacks.requestAgentComplete(
    {
      runId: input.runId,
      exitCode: 0,
      completion: {},
    },
    bearer(input.sandboxToken),
    [200],
  );
  await flushApiTasksForTest();
  return terminal.body;
}

test(
  "data-router-001 resolves the service token only through the live firewall and settles two requests once",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const endpoint = "https://router-accounting.example.test/mcp";
    const token = "synthetic-router-service-token";
    const first = randomUUID();
    const second = randomUUID();
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
    });
    mockEnv("OKOU_DATA_ROUTER_URL", endpoint);
    mockEnv("OKOU_DATA_TOKEN", token);
    server.use(
      http.post(endpoint, async ({ request }) => {
        expect(request.headers.get("Authorization")).toBe(`Bearer ${token}`);
        expect(request.headers.get("Accept")).toBe("application/json");
        expect(request.headers.get("MCP-Protocol-Version")).toBe("2026-07-28");
        expect(request.headers.get("Mcp-Session-Id")).toBeNull();
        await expect(request.json()).resolves.toMatchObject({
          method: "tools/call",
          params: {
            name: "billing_get",
            arguments: { requestIds: expect.arrayContaining([first, second]) },
          },
        });
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: 1,
          result: {
            structuredContent: {
              records: [
                { requestId: first, credits: 3 },
                { requestId: second, credits: 4 },
              ],
            },
          },
        });
      }),
    );
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Research two public references",
    });
    const input = await owner.executionInput(launched.runId);
    expect(input.platformEnvironment.OKOU_DATA_ROUTER_URL).toBe(endpoint);
    expect(JSON.stringify(input)).not.toContain(token);
    const headers = bearer(input.firewallToken);
    const authHeaders = {
      Authorization: `Bearer ${secretTemplate("OKOU_DATA_TOKEN")}`,
    };
    const credential = await firewall.requestFirewallAuth(
      headers,
      { authHeaders, firewallBillable: true },
      [200],
    );
    expect(credential.body).toMatchObject({
      headers: { Authorization: `Bearer ${token}` },
      resolvedSecrets: ["OKOU_DATA_TOKEN"],
      expiresAt: expect.any(Number),
    });
    const stillLegacy = await firewall.requestFirewallAuth(
      headers,
      {
        authHeaders: { ...authHeaders, "X-Okou-Data-Usage": "v1" },
        firewallBillable: true,
        dataRouterReceipts: true,
      },
      [200],
    );
    expect(stillLegacy.body).toMatchObject({
      headers: { Authorization: `Bearer ${token}` },
    });
    const incompatible = await firewall.requestFirewallAuth(
      headers,
      {
        authHeaders,
        secretConnectorMap: {
          OKOU_DATA_TOKEN: "model-provider:claude-code-oauth-token",
        },
      },
      [424],
    );
    expect(incompatible.body).toMatchObject({
      error: { code: "CONNECTOR_NOT_CONFIGURED" },
    });
    const opening = (await runs.readBillingStatus(owner.actor)).credits;
    await register(input, first);
    await register(input, second);
    const receipt = await complete(input);
    expect(receipt).toStrictEqual({ success: true, status: "completed" });
    await expect(runs.readBillingStatus(owner.actor)).resolves.toMatchObject({
      credits: opening - 7,
    });
    await expect(complete(input)).resolves.toStrictEqual(receipt);
    await expect(runs.readBillingStatus(owner.actor)).resolves.toMatchObject({
      credits: opening - 7,
    });
    await firewall.requestFirewallAuth(
      headers,
      { authHeaders, firewallBillable: true },
      [403],
    );
  },
);

test(
  "data-router-005 (1/2) rejects cross-Run registration and isolates history from a same-organization peer",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const peer = bdd.user({
      orgId: owner.actor.orgId,
      orgRole: "org:member",
    });
    await bdd.completeOnboarding(peer);

    const ownerLaunched = await owner.sendChatRun(owner.actor, {
      prompt: "Owner data lookup",
    });
    const ownerInput = await owner.executionInput(ownerLaunched.runId);
    const peerLaunched = await owner.sendChatRun(peer, {
      prompt: "Peer data lookup",
    });
    const peerInput = await owner.executionInput(peerLaunched.runId);

    const ownerReq = randomUUID();
    const peerReq = randomUUID();
    const forgedReq = randomUUID();

    await register(ownerInput, ownerReq);
    await register(peerInput, peerReq);
    await accept(
      registrations.register({
        headers: bearer(peerInput.sandboxToken),
        body: { runId: ownerInput.runId, requestId: forgedReq },
      }),
      [401],
    );

    const ownerSessionHistory = await accept(
      history.list({ headers: session(owner.actor) }),
      [200],
    );
    expect(ownerSessionHistory.body).toStrictEqual({ requestIds: [ownerReq] });

    const ownerRunHistory = await accept(
      history.list({
        headers: bearer(ownerInput.platformEnvironment.OKOU_TOKEN ?? ""),
      }),
      [200],
    );
    expect(ownerRunHistory.body).toStrictEqual({ requestIds: [ownerReq] });
  },
);

test(
  "data-router-005 (2/2) scopes session and Run request history to the caller's organization across two workspaces",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const ownerInOrgA = bdd.user();
    const ownerInOrgB = bdd.user({ userId: ownerInOrgA.userId });
    const runA = await freeCredentials.forActor(ownerInOrgA);
    const runB = await freeCredentials.forActor(ownerInOrgB);

    const reqA = randomUUID();
    const reqB = randomUUID();

    await accept(
      registrations.register({
        headers: bearer(runA.sandboxToken),
        body: { runId: runA.runId, requestId: reqA },
      }),
      [200],
    );
    await accept(
      registrations.register({
        headers: bearer(runB.sandboxToken),
        body: { runId: runB.runId, requestId: reqB },
      }),
      [200],
    );

    const sessionHistoryA = await accept(
      history.list({ headers: session(ownerInOrgA) }),
      [200],
    );
    expect(sessionHistoryA.body).toStrictEqual({ requestIds: [reqA] });

    const runHistoryA = await accept(
      history.list({ headers: bearer(runA.token) }),
      [200],
    );
    expect(runHistoryA.body).toStrictEqual({ requestIds: [reqA] });

    const sessionHistoryB = await accept(
      history.list({ headers: session(ownerInOrgB) }),
      [200],
    );
    expect(sessionHistoryB.body).toStrictEqual({ requestIds: [reqB] });
  },
);

test(
  "signed supplier and runner deliveries charge 3 + 4 once across concurrent replays",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    configureDataReceipts();
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Research references",
    });
    const input = await owner.executionInput(launched.runId);
    const opening = (await runs.readBillingStatus(owner.actor)).credits;
    const client = await dataReceiptClient(context, input);
    const a = randomUUID();
    const b = randomUUID();
    await accept(
      registrations.register({
        headers: bearer(input.sandboxToken),
        body: { runId: input.runId, requestId: a },
      }),
      [409],
    );
    await firewall.requestFirewallAuth(
      bearer(input.firewallToken),
      {
        authHeaders: {
          Authorization: `Bearer ${secretTemplate("OKOU_DATA_TOKEN")}`,
        },
        firewallBillable: true,
      },
      [502],
    );
    const first = client.sign(a, 3);
    const second = client.sign(b, 4);
    await client.report(client.sign(b, "pending"), "runner");
    await Promise.all([
      client.report(first, "runner"),
      client.report(first, "supplier"),
      client.report(second, "supplier"),
      client.report(second, "runner"),
    ]);
    await client.report(client.sign(b, "pending"), "runner");
    await client.report(client.sign(a, 8), "supplier", 409);
    await client.report(first.replace(".3.", ".30."), "supplier", 401);
    const free = randomUUID();
    await client.report(client.sign(free, 0), "runner");
    await client.report(client.sign(free, 1), "supplier", 409);
    await client.authorize();
    await complete(input);
    expect((await runs.readBillingStatus(owner.actor)).credits).toBe(
      opening - 7,
    );
    const view = await accept(
      history.list({ headers: session(owner.actor) }),
      [200],
    );
    expect(view.body.requestIds.sort()).toStrictEqual([a, b, free].sort());

    const next = await owner.sendChatRun(owner.actor, {
      prompt: "Continue in another Run",
    });
    const otherInput = await owner.executionInput(next.runId);
    const other = await dataReceiptClient(context, otherInput);
    await other.report(first, "runner", 401);
    await other.report(other.sign(a, 3), "supplier", 409);
    await complete(otherInput);
    expect((await runs.readBillingStatus(owner.actor)).credits).toBe(
      opening - 7,
    );
  },
);

test(
  "an unobserved call is attributed by the supplier and caps the next authorization locally",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      optionalEnvironmentNames: ["OKOU_DATA_ROUTER_URL", "OKOU_DATA_TOKEN"],
      tier: "pro",
    });
    configureDataReceipts();
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Check local budget",
    });
    const input = await owner.executionInput(launched.runId);
    const opening = (await runs.readBillingStatus(owner.actor)).credits;
    const client = await dataReceiptClient(context, input);
    const budget = Math.floor(opening / 10);
    await client.report(client.sign(randomUUID(), budget), "supplier");
    const blocked = await client.authorize(402);
    expect(blocked.body).toMatchObject({
      error: { code: "INSUFFICIENT_CREDITS" },
    });
    await complete(input);
    expect((await runs.readBillingStatus(owner.actor)).credits).toBe(
      opening - budget,
    );
  },
);
