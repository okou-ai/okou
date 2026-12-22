import { randomUUID } from "node:crypto";
import { imageIoGenerateContract } from "@okouai/api-contracts/contracts/image-io-generate";
import { expect, test } from "vitest";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { imageIoGenerateRoutes } from "../image-io-generate";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { createPublicBillingZeroFixture } from "./helpers/public-billing-zero-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { purchaseToolCredits } from "./helpers/public-tool-actor";

const context = testContext();
const fixture = createChatEventsFixture(context);
const firewall = createFirewallApi(context);
const callbacks = createWebhookCallbackApi(context);
const images = setupApp({ context, routes: imageIoGenerateRoutes })(
  imageIoGenerateContract,
);

async function verifyActiveRunAtBalance(balance: 0 | -1) {
  const actor = fixture.bdd.user();
  const billing = createPublicBillingZeroFixture(context, actor);
  fixture.chatCallbacks.acceptChatObjectStorage();
  fixture.chatCallbacks.disableVapid();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  await billing.initialize();
  const owner = publicRunOwner(context, actor);
  return await owner.run(async () => {
    await fixture.api.configureRunnerGroup();
    await fixture.api.ensurePersonalSubscriptionModel(actor);
    const orgId = requireOrgId(actor);
    const customerId = apiTestStripeCustomerId(orgId);
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customerId,
      metadata: { orgId },
      discount: null,
    });
    await purchaseToolCredits(context, actor, {
      credits: 2000,
      customerId,
      invoiceId: `in_runtime_credit_${randomUUID()}`,
    });
    await expect(fixture.api.readBillingStatus(actor)).resolves.toMatchObject({
      tier: "limited-free-1",
      credits: 2000,
    });
    const primary = await fixture.sendChatRun(actor, {
      prompt: "Review the resulting artwork",
    });
    const active = await owner.executionInput(primary.runId);
    const firewallHeaders = { authorization: `Bearer ${active.firewallToken}` };
    const authorize = (billable: boolean) => {
      return firewall.requestFirewallAuth(
        firewallHeaders,
        { authHeaders: {}, firewallBillable: billable },
        billable ? [200, 402] : [200],
      );
    };
    const leaseTime = Math.floor(now() / 1000);
    const lease = await authorize(true);
    if (lease.status !== 200 || typeof lease.body.expiresAt !== "number") {
      throw new Error("Expected a funded tool-authorization lease");
    }
    expect(lease.body.expiresAt - leaseTime).toBeGreaterThanOrEqual(25);
    expect(lease.body.expiresAt - leaseTime).toBeLessThanOrEqual(35);

    const artwork = await fixture.sendChatRun(actor, {
      prompt: "Prepare the campaign artwork",
    });
    const carrier = await owner.executionInput(artwork.runId);
    const sandboxHeaders = { authorization: `Bearer ${carrier.sandboxToken}` };
    function imageUnits(provider: string, category: string, quantity: number) {
      return {
        idempotencyKey: randomUUID(),
        kind: "image" as const,
        provider,
        category,
        quantity,
      };
    }
    const usage =
      balance === 0
        ? [imageUnits("gpt-image-1", "output_image.high.large", 8)]
        : [
            imageUnits("gpt-image-1", "output_image.high.large", 7),
            imageUnits("gpt-image-2", "output_image.low.large", 20),
            imageUnits("gpt-image-1", "output_image.low.standard", 1),
          ];
    await callbacks.requestAgentUsageEvent(
      { runId: artwork.runId, events: usage },
      sandboxHeaders,
      [200],
    );
    await fixture.completeChatRunOk(artwork.runId, sandboxHeaders);
    await flushApiTasksForTest();
    await expect(fixture.api.readBillingStatus(actor)).resolves.toMatchObject({
      credits: balance,
    });
    await expect(
      fixture.api.readThreadRunOutcome(actor, primary.threadId, primary.runId),
    ).resolves.toMatchObject({ status: "running" });
    const blocked = await authorize(true);
    expect(blocked).toMatchObject({
      status: 402,
      body: { error: { code: "INSUFFICIENT_CREDITS" } },
    });
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const refusedImage = await accept(
      images.post({
        headers: { authorization: `Bearer ${okouTokenFromExecution(active)}` },
        body: { prompt: "Create another variation" },
      }),
      [402],
    );
    await authorize(false);
    return refusedImage.body.error.code;
  });
}

test(
  "runtime-credit-balance-001 refuses paid tools once the live Run's workspace reaches zero credits",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyActiveRunAtBalance(0)).resolves.toBe(
      "INSUFFICIENT_CREDITS",
    );
  },
);

test(
  "runtime-credit-balance-002 refuses paid tools once the live Run's workspace has one credit of debt",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(verifyActiveRunAtBalance(-1)).resolves.toBe(
      "INSUFFICIENT_CREDITS",
    );
  },
);
