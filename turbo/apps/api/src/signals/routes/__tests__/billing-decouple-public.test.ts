import { chatThreadUsageContract } from "@okouai/api-contracts/contracts/chat-threads";
import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  decodeSandboxClaims,
  sandboxBillingClaimsSchema,
} from "./helpers/sandbox-billing-claims";
import { createUsageCompactionFixture } from "./helpers/usage-compaction-fixture";

const context = testContext();
const { callbacks, session } = createUsageCompactionFixture(context);
test(
  "embeds billing claims in sandbox JWTs and settles runner usage from JWT claims",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      clockTime: now,
    });
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Check JWT billing claims and settlement",
      model: null,
    });
    const execution = await owner.executionInput(launched.runId);

    const claims = sandboxBillingClaimsSchema.parse(
      decodeSandboxClaims(execution.sandboxToken),
    );
    expect(claims).toStrictEqual({
      threadId: launched.threadId,
      modelBillable: true,
      modelUsageProvider: "@preset/okou-1-0",
    });

    const telemetryApi = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(runWebhookContract);
    await accept(
      telemetryApi.usageEvent({
        headers: { authorization: `Bearer ${execution.sandboxToken}` },
        body: {
          runId: launched.runId,
          events: [
            {
              kind: "model",
              provider: "gpt-6-astra",
              category: "tokens.output",
              quantity: 10_000,
              idempotencyKey: randomUUID(),
            },
          ],
        },
      }),
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: launched.runId,
        exitCode: 0,
        completion: {
          cliAgentType: execution.cliAgentType,
          cliAgentSessionId: execution.piSessionId ?? `jwt-${launched.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    );
    const settled = await accept(
      usageApi.read({
        headers: session(owner.actor),
        params: { id: launched.threadId },
        body: { chatEventIds: [launched.runId] },
      }),
      [200],
    );
    expect(settled.body.runs).toStrictEqual([
      {
        runId: launched.runId,
        usage: expect.objectContaining({
          totalCredits: 10,
          breakdown: [
            expect.objectContaining({
              kind: "model",
              credits: 10,
              providers: [
                expect.objectContaining({
                  provider: "@preset/okou-1-0",
                  credits: 10,
                }),
              ],
            }),
          ],
        }),
      },
    ]);
  },
);
