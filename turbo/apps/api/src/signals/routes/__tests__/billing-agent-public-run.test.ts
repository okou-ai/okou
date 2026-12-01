import type { ApiTestUser } from "./helpers/api-bdd";
import {
  billingStatusContract,
  billingConcurrencyCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { billingConcurrencyCheckoutRoutes } from "../billing-concurrency-checkout";
import { billingStatusRoutes } from "../billing-status";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const status = setupApp({ context, routes: billingStatusRoutes })(
  billingStatusContract,
);
const checkout = setupApp({
  context,
  routes: billingConcurrencyCheckoutRoutes,
})(billingConcurrencyCheckoutContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

test(
  "billing-concurrency-checkout-034 adds two Team Plan slots through the admin Agent issued to its Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      tier: "team",
      stripeTransport: "http",
    });
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Add two slots to our Team Plan",
    });
    const execution = await owner.executionInput(run.runId);
    const origin = new URL(env("APP_URL")).origin;
    const before = await accept(
      status.get({ headers: session(owner.actor) }),
      [200],
    );
    expect(before.body).toMatchObject({
      tier: "team",
      concurrencySubscriptions: [],
    });
    const planPrice = env("OKOU_PRICE_TEAM")?.[0];
    const concurrencyPrice = env("OKOU_PRICE_CONCURRENCY")?.[0];
    if (!planPrice || !concurrencyPrice) {
      throw new Error("Expected public Team and concurrency prices");
    }
    mockNow(now());
    const period = Math.floor(now() / 1000);
    const updated: URLSearchParams[] = [];
    server.use(
      http.post(
        "https://api.stripe.com/v1/subscriptions/:id",
        async ({ params, request }) => {
          updated.push(new URLSearchParams(await request.text()));
          return HttpResponse.json({
            id: String(params.id),
            object: "subscription",
            customer: owner.customerId,
            status: "active",
            cancel_at_period_end: false,
            cancel_at: null,
            pending_update: null,
            latest_invoice: null,
            items: {
              object: "list",
              has_more: false,
              data: [
                {
                  id: "si_team_plan",
                  price: { id: planPrice },
                  current_period_start: period,
                  current_period_end: period + 2_592_000,
                  quantity: 1,
                },
                {
                  id: "si_two_seats",
                  price: { id: concurrencyPrice },
                  current_period_start: period,
                  current_period_end: period + 2_592_000,
                  quantity: 2,
                },
              ],
            },
          });
        },
      ),
    );
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const successUrl = `${origin}/billing?concurrency=2`;
    const result = await accept(
      checkout.create({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        body: { quantity: 2, successUrl, cancelUrl: `${origin}/billing` },
      }),
      [200],
    );
    expect(result.body).toStrictEqual({ url: successUrl });
    expect(updated).toHaveLength(1);
    expect(updated[0]?.get("payment_behavior")).toBe("pending_if_incomplete");
    expect(updated[0]?.get("proration_behavior")).toBe("always_invoice");
    expect(Number(updated[0]?.get("proration_date"))).toBe(period);
    expect(updated[0]?.get("items[0][price]")).toBe(concurrencyPrice);
    expect(updated[0]?.get("items[0][quantity]")).toBe("2");
  },
);
