import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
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

  let availableCredits = 3;
  const wham = "https://chatgpt.com/backend-api/wham";
  const resetAt = Math.floor(Date.parse(windowReset) / 1000);
  server.use(
    http.get(`${wham}/usage`, () => {
      return HttpResponse.json({
        plan_type: "pro",
        rate_limit_reset_credits: { available_count: availableCredits },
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
      });
    }),
    http.get(`${wham}/rate-limit-reset-credits`, () => {
      const credits = Array.from({ length: availableCredits }, () => {
        return { status: "available", expires_at: null };
      });
      return HttpResponse.json({ credits });
    }),
    http.post(`${wham}/rate-limit-reset-credits/consume`, () => {
      availableCredits -= 1;
      return HttpResponse.json({ outcome: "reset" });
    }),
  );
  const first = await fixtures.connectSubscriptionPiModel(actor, {
    accountId: "chatgpt-account-first",
  });
  const second = addSecond
    ? await fixtures.connectSubscriptionPiModel(actor, {
        accountId: "chatgpt-account-second",
      })
    : null;
  const launched = await owner.sendChatRun(actor, {
    model: null,
    prompt: "Check the connected subscription",
  });
  const execution = await owner.executionInput(launched.runId);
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
          completion: {
            cliAgentType: execution.cliAgentType,
            cliAgentSessionId: execution.piSessionId ?? launched.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
    },
  };
}

test(
  "subscription-controls-002 reads live usage for each connected Codex account from an executing Run",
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
