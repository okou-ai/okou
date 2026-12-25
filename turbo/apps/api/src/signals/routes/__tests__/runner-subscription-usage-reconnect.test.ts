import { randomUUID } from "node:crypto";
import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { makeCodexAuthJson } from "./helpers/api-bdd-auth-device";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();

test("discards competing 429 retries when the same Codex binding changes members", async () => {
  // One connection queues the initial reads before the conflicting writes.
  // The pool is shared within a file, so keep this case separate.
  mockEnv("DB_POOL_MAX", 1);
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    skipPersonalModel: true,
  });
  const workspace = randomUUID();
  const runs = createRunsApi(context);
  function connect(email: string) {
    return runs.createPersonalModelProvider(owner.actor, {
      type: "codex-oauth-token",
      authMethod: "auth_json",
      secrets: {
        CODEX_AUTH_JSON: makeCodexAuthJson({ accountId: workspace, email }),
      },
    });
  }
  async function launch(prompt: string) {
    const { runId } = await owner.sendChatRun(owner.actor, {
      model: "gpt-6-sol",
      prompt,
    });
    const execution = await owner.executionInput(runId);
    return { runId, execution };
  }

  const { providerId } = await connect("first@example.com");
  const first = await launch("Use the first membership");
  const app = setupApp({ context, routes: webhooksSubscriptionUsageRoutes });
  const reports = ["600", "900", "1200", "1500", "1800"].map((retryAfter) => {
    return accept(
      app(webhookSubscriptionUsageContract).publish({
        headers: {
          authorization: `Bearer ${first.execution.firewallToken}`,
          "x-upstream-retry-after": retryAfter,
        },
        body: {
          accountId: providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 429,
        },
      }),
      [200],
    );
  });
  const [responses, rebound] = await Promise.all([
    Promise.all(reports),
    connect("next@example.com"),
  ]);
  expect(rebound.providerId).toBe(providerId);
  expect(responses).toContainEqual(
    expect.objectContaining({ body: { status: "published" } }),
  );

  const next = await launch("Use the second membership");
  const heartbeat = await createWebhookCallbackApi(
    context,
  ).requestAgentHeartbeat(
    { runId: next.runId, checkSubscriptionUsage: true },
    { authorization: `Bearer ${next.execution.sandboxToken}` },
    [200],
  );
  expect(heartbeat.body).toStrictEqual({
    ok: true,
    fetchSubscriptionUsage: true,
  });
});
