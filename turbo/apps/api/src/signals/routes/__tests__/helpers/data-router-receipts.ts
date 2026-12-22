import { createHmac, randomBytes } from "node:crypto";
import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import { expect } from "vitest";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../../lib/env";
import { webhooksAgentHealthUsageRoutes } from "../../webhooks-agent-health-usage";
import { createFirewallApi } from "./api-bdd-firewall";
import type { RunnerExecutionInput } from "./chat-events-fixture";

export function configureDataReceipts() {
  mockEnv(
    "OKOU_API_BACKEND_URL",
    "https://okou-api-preview-staging.vm0.workers.dev",
  );
  mockEnv("OKOU_DATA_ROUTER_URL", "https://router.example.test/mcp");
  mockEnv("OKOU_DATA_TOKEN", randomBytes(32).toString("base64url"));
}

/** Act as the supplier, using only credentials issued through firewall authorization. */
export async function dataReceiptClient(
  context: TestContext,
  execution: RunnerExecutionInput,
) {
  const token = env("OKOU_DATA_TOKEN");
  if (!token) {
    throw new Error("Missing test Router credential");
  }
  const entry = execution.firewalls?.find((item) => {
    return item.kind === "inline" && item.firewall.name === "data-router";
  });
  const authHeaders =
    entry?.kind === "inline"
      ? entry.firewall.apis[0]?.auth?.headers
      : undefined;
  if (!authHeaders || authHeaders["X-Okou-Data-Usage"] !== "v1") {
    throw new Error("Missing receipt-aware Run configuration");
  }
  expect(JSON.stringify(execution)).not.toContain(token);
  const firewall = createFirewallApi(context);
  const authorize = async (status: 200 | 402 = 200) => {
    return await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execution.firewallToken}` },
      {
        authHeaders,
        firewallBillable: true,
        dataRouterReceipts: true,
      },
      [status],
    );
  };
  const auth = await authorize();
  if (auth.status !== 200) {
    throw new Error("Missing Data Router authorization");
  }
  const credential = auth.body.headers.Authorization;
  const ref = credential?.split(".")[1];
  expect(credential).toBe(`Okou-Data-v1 staging.${ref}.${token}`);
  const api = setupApp({ context, routes: webhooksAgentHealthUsageRoutes })(
    runWebhookContract,
  );
  return {
    authorize,
    sign(requestId: string, credits: number | "pending") {
      const payload = `v1.staging.${ref}.${requestId}.${credits}`;
      const mac = createHmac("sha256", token)
        .update(`okou-data-receipt:${payload}`)
        .digest("base64url");
      return `${payload}.${mac}`;
    },
    async report(
      dataRouterReceipt: string,
      via: "runner" | "supplier",
      expected: 200 | 401 | 409 = 200,
    ) {
      return await accept(
        api.usageEvent({
          headers:
            via === "runner"
              ? { authorization: `Bearer ${execution.sandboxToken}` }
              : {},
          body: {
            dataRouterReceipt,
            ...(via === "runner" ? { runId: execution.runId } : {}),
          },
        }),
        [expected],
      );
    },
  };
}
