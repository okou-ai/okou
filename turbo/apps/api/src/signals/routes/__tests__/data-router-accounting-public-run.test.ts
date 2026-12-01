import { randomUUID } from "node:crypto";
import { runDataRouterRequestContract } from "@okouai/api-contracts/contracts/data-router";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { webhooksAgentDataRequestRoutes } from "../webhooks-agent-data-request";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const firewall = createFirewallApi(context);
const registrations = setupApp({
  context,
  routes: webhooksAgentDataRequestRoutes,
})(runDataRouterRequestContract);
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
      completion: {
        cliAgentType: input.cliAgentType,
        cliAgentSessionId: input.piSessionId ?? `router-${input.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    bearer(input.sandboxToken),
    [200],
  );
  await flushWaitUntilForTest();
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
