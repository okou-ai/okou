import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { now } from "../../../lib/time";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { meThirdPartySubscriptionsListRoutes } from "../me-model-providers-list";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const fixtures = createChatEventsFixture(context);
const callbacks = createWebhookCallbackApi(context);
const endpoints = setupApp({
  context,
  routes: [
    ...meModelProvidersDeleteRoutes,
    ...meThirdPartySubscriptionsListRoutes,
    ...meModelProviderAccountRoutes,
    ...webhooksSubscriptionUsageRoutes,
  ],
});
const subscriptions = endpoints(thirdPartySubscriptionsMainContract);
const details = endpoints(personalSubscriptionsContract);
const accounts = endpoints(personalModelProviderAccountsByIdContract);
const windowReset = "2029-12-31T20:00:00.000Z";
const sensitiveFields = [
  "secrets",
  "externalAccountId",
  "orgId",
  "userId",
] as const;

function expectSafeAccount(body: object) {
  for (const field of sensitiveFields) {
    expect(body).not.toHaveProperty(field);
  }
}

async function subscriptionScene(addSecond = false) {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const actor = owner.actor;
  const auth = createRouteMocks(context).clerk;
  auth.session(actor.userId, actor.orgId, actor.orgRole);
  await accept(
    endpoints(personalModelProvidersByTypeContract).delete({
      headers: { authorization: "Bearer clerk-session" },
      params: { type: "claude-code-oauth-token" },
    }),
    [204],
  );

  const first = await fixtures.connectCodexSubscription(actor, {
    accountId: randomUUID(),
  });
  const second = addSecond
    ? await fixtures.connectCodexSubscription(actor, {
        accountId: randomUUID(),
      })
    : null;
  const launched = await owner.sendChatRun(actor, {
    model: "gpt-6-sol",
    prompt: "Check the connected subscription",
  });
  const execution = await owner.executionInput(launched.runId);
  const resetAt = Math.floor(Date.parse(windowReset) / 1000);
  const published = await accept(
    endpoints(webhookSubscriptionUsageContract).publish({
      headers: { authorization: `Bearer ${execution.firewallToken}` },
      body: {
        accountId: first.accountSourceId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: JSON.stringify({
          plan_type: "pro",
          rate_limit_reset_credits: { available_count: 3 },
          rate_limit: {
            primary_window: {
              used_percent: 75,
              limit_window_seconds: 18_000,
              reset_at: resetAt,
            },
            secondary_window: {
              used_percent: 40,
              limit_window_seconds: 604_800,
              reset_at: resetAt + 86_400,
            },
          },
        }),
      },
    }),
    [200],
  );
  expect(published.body.status).toBe("published");
  auth.session(actor.userId, actor.orgId, actor.orgRole);
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });

  const headers = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  return {
    first: first.accountSourceId,
    second: second?.accountSourceId,
    headers,
    list() {
      return accept(subscriptions.list({ headers }), [200]);
    },
    detail(id: string) {
      return accept(details.get({ headers, params: { id } }), [200]);
    },
    async finish() {
      await callbacks.requestAgentComplete(
        {
          runId: launched.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
    },
  };
}

test(
  "subscription-controls-002 reads only the observed Codex account's usage from an executing Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await subscriptionScene(true);
    if (!scene.second) {
      throw new Error("Expected a second connected account");
    }
    const visible = (await scene.list()).body.subscriptions;
    expect(
      new Set(
        visible.map(({ id }) => {
          return id;
        }),
      ),
    ).toStrictEqual(new Set([scene.first, scene.second]));
    for (const item of visible) {
      expectSafeAccount(item);
    }
    const summary = visible.find(({ id }) => {
      return id === scene.first;
    });
    expect(summary?.modelProviderId).toStrictEqual(expect.any(String));

    const primary = (await scene.detail(scene.first)).body;
    expect(primary).toMatchObject({
      id: scene.first,
      modelProviderId: summary?.modelProviderId,
      subscriptionResetSupported: true,
      subscriptionResetCredits: 3,
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 75,
          remainingPercent: 25,
          resetAt: windowReset,
        },
        weekly: { remainingPercent: 60 },
      },
    });
    const alternate = (await scene.detail(scene.second)).body;
    expect(alternate).toMatchObject({
      id: scene.second,
      modelProviderId: primary.modelProviderId,
      type: "codex-oauth-token",
      subscriptionUsage: null,
    });
    const again = (await scene.detail(scene.first)).body;
    expect(again).toMatchObject({
      id: primary.id,
      modelProviderId: primary.modelProviderId,
    });
    for (const item of [primary, alternate, again]) {
      expectSafeAccount(item);
    }
    await scene.finish();
  },
);

test(
  "subscription-controls-003 activates the second Codex account once and keeps the same order on replay",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await subscriptionScene(true);
    if (!scene.second) {
      throw new Error("Expected a second connected account");
    }
    const prior = (await scene.list()).body.subscriptions;
    expect(prior).toMatchObject([
      { id: scene.first, isActive: true },
      { id: scene.second, isActive: false },
    ]);
    const request = {
      headers: scene.headers,
      params: { id: scene.second },
      body: {},
    };
    const activated = (await accept(accounts.activate(request), [200])).body;
    expect(activated).toMatchObject({ id: scene.second, isActive: true });
    expectSafeAccount(activated);
    const selected = (await scene.list()).body.subscriptions;
    expect(selected).toMatchObject([
      { id: scene.second, isActive: true },
      { id: scene.first, isActive: false },
    ]);
    const replayed = (await accept(accounts.activate(request), [200])).body;
    expect(replayed).toMatchObject({
      id: activated.id,
      modelProviderId: activated.modelProviderId,
      isActive: true,
    });
    expect((await scene.list()).body.subscriptions).toMatchObject(
      selected.map(({ id, modelProviderId, isActive }) => {
        return { id, modelProviderId, isActive };
      }),
    );
    const restored = await accept(
      accounts.activate({ ...request, params: { id: scene.first } }),
      [200],
    );
    expect(restored.body).toMatchObject({
      id: scene.first,
      isActive: true,
      subscriptionUsage: { fiveHour: { remainingPercent: 25 } },
      subscriptionResetCredits: 3,
    });
    expectSafeAccount(restored.body);
    await scene.finish();
  },
);

test(
  "subscription-controls-004 declines an executing Run's subscription reset and keeps the credits",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await subscriptionScene();
    expect(
      (await scene.detail(scene.first)).body.subscriptionResetCredits,
    ).toBe(3);
    const refused = await accept(
      accounts.resetSubscriptionUsage({
        headers: scene.headers,
        params: { id: scene.first },
        body: { idempotencyKey: randomUUID() },
      }),
      [403],
    );
    expect(refused.body.error.code).toBe("FORBIDDEN");
    expect(
      (await scene.detail(scene.first)).body.subscriptionResetCredits,
    ).toBe(3);
    await scene.finish();
  },
);
