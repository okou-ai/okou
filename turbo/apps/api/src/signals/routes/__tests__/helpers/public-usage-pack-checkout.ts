import {
  billingCheckoutCompletionContract,
  billingUsagePackCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import { webhookStripeContract } from "@okouai/api-contracts/contracts/webhooks";
import { randomUUID } from "node:crypto";
import type StripeSDK from "stripe";
import { expect } from "vitest";
import { object, string, type infer as zInfer } from "zod";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { mockStripeClient } from "../../../external/stripe-client";
import { billingCheckoutRoutes } from "../../billing-checkout";
import { webhooksStripeRoutes } from "../../webhooks-stripe";
import { useStripeHttp } from "./stripe-http";
import { stripeGet, stripePost, stripeMetadata } from "./stripe-requests";
import { deliverSignedStripeEvent } from "./signed-stripe-event";
import { createRouteMocks } from "./route-test";

const selectionSchema = object({
  metadata: object({ usagePackSubscriptionId: string() }).catchall(string()),
});
const PRICE_PLAN = "price_public_usage_plan";
const PRICE_PLAN_TEAM = "price_public_usage_plan_team";
const PRICE_20 = "price_public_usage_20";
const PRICE_50 = "price_public_usage_50";
const PRICE_100 = "price_public_usage_100";
const PRICE_200 = "price_public_usage_200";
const STRIPE_CATALOG = [
  { id: PRICE_20, usd: 20, bonusCredits: 400 },
  { id: PRICE_50, usd: 50, bonusCredits: 2600 },
  { id: PRICE_100, usd: 100, bonusCredits: 8700 },
  { id: PRICE_200, usd: 200, bonusCredits: 22_200 },
] as const;

/** Purchase allocations through checkout; Stripe receives the application metadata. */
export async function purchaseUsagePacks(
  context: TestContext,
  actor: { readonly userId: string; readonly orgId: string },
  selections: readonly { readonly userId: string; readonly usd: 20 | 50 }[],
  options: {
    readonly stripeTransport?: "http";
    readonly amountPaid?: number;
    readonly deliveries?: number;
    readonly customerId?: string;
    readonly tier?: "pro" | "team";
    readonly completeCheckout?: boolean;
    readonly paidOutOfBand?: boolean;
  } = {},
) {
  if (options.stripeTransport === "http") {
    await useStripeHttp(context.signal);
  } else {
    mockStripeClient(context.mocks.stripe as unknown as StripeSDK);
  }
  mockOptionalEnv("STRIPE_SECRET_KEY", "sk_public_usage_pack");
  mockOptionalEnv("STRIPE_WEBHOOK_SECRET", "whsec_public_usage_pack");
  mockEnv("OKOU_PRICE_USAGE_PACK_PLAN_PRO", PRICE_PLAN);
  mockEnv("OKOU_PRICE_USAGE_PACK_PLAN_TEAM", PRICE_PLAN_TEAM);
  mockEnv("OKOU_PRICE_USAGE_PACK_20", PRICE_20);
  mockEnv("OKOU_PRICE_USAGE_PACK_50", PRICE_50);
  mockEnv("OKOU_PRICE_USAGE_PACK_100", PRICE_100);
  mockEnv("OKOU_PRICE_USAGE_PACK_200", PRICE_200);
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:admin",
  );
  const members = [
    ...new Set([
      actor.userId,
      ...selections.map((s) => {
        return s.userId;
      }),
    ]),
  ];
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: actor.orgId,
    name: "Public usage pack",
    slug: `pack-${randomUUID()}`,
    createdBy: actor.userId,
    createdAt: now(),
    maxAllowedMemberships: 3,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: members.map((userId) => {
        return {
          role: userId === actor.userId ? "org:admin" : "org:member",
          publicUserData: { userId },
          createdAt: now(),
        };
      }),
    },
  );
  context.mocks.clerk.organizations.getOrganizationInvitationList.mockResolvedValue(
    { data: [] },
  );
  const customerId = options.customerId ?? `cus_${randomUUID()}`;
  const sessionId = `cs_${randomUUID()}`;
  const subscriptionId = `sub_${randomUUID()}`;
  let checkoutMetadata: zInfer<typeof selectionSchema>["metadata"] | undefined;
  function packPrice(price: (typeof STRIPE_CATALOG)[number]) {
    const id = price.id;
    const { usd, bonusCredits } = price;
    return {
      id,
      active: true,
      currency: "usd",
      type: "recurring",
      recurring: { interval: "month", interval_count: 1 },
      unit_amount: usd * 100,
      tax_behavior: "exclusive",
      product: {
        id: `prod_${usd}`,
        name: `Usage ${usd}`,
        metadata: { bonusCredits: String(bonusCredits) },
        tax_code: "txcd_10000000",
      },
    };
  }

  function session(input: unknown) {
    checkoutMetadata = selectionSchema.parse(input).metadata;
    return { id: sessionId, url: `https://checkout.stripe.test/${sessionId}` };
  }
  if (options.stripeTransport === "http") {
    stripePost("customers", () => {
      return { id: customerId };
    });
    stripeGet(`customers/${customerId}`, {
      id: customerId,
      metadata: { orgId: actor.orgId },
    });
    stripePost("checkout/sessions", (form) => {
      return session({ metadata: stripeMetadata(form) });
    });
    for (const price of STRIPE_CATALOG) {
      stripeGet(`prices/${price.id}`, packPrice(price));
    }
  } else {
    context.mocks.stripe.customers.create.mockResolvedValueOnce({
      id: customerId,
    });
    context.mocks.stripe.checkout.sessions.create.mockImplementationOnce(
      (input) => {
        return Promise.resolve(session(input));
      },
    );
    context.mocks.stripe.prices.retrieve.mockImplementation((id) => {
      const price = STRIPE_CATALOG.find((item) => {
        return item.id === id;
      });
      if (!price) {
        throw new Error(`Unexpected purchase price ${String(id)}`);
      }
      return Promise.resolve(packPrice(price));
    });
  }
  const origin = new URL(env("APP_URL")).origin;
  const checkout = await accept(
    setupApp({ context, routes: billingCheckoutRoutes })(
      billingUsagePackCheckoutContract,
    ).create({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        tier: options.tier ?? "pro",
        memberUsagePacks: members.map((userId) => {
          const selected = selections.find((selection) => {
            return selection.userId === userId;
          });
          // Checkout requires an explicit selection for every Clerk member.
          return {
            memberId: userId,
            usagePackUsd: selected ? selected.usd : 0,
          };
        }),
        successUrl: `${origin}/billing`,
        cancelUrl: `${origin}/billing`,
      },
    }),
    [200],
  );
  expect(checkout.body).toStrictEqual({
    url: `https://checkout.stripe.test/${sessionId}`,
  });
  if (!checkoutMetadata) {
    throw new Error("Stripe checkout did not receive allocation metadata");
  }
  const metadata = checkoutMetadata;
  const start = Math.floor(now() / 1000);
  const end = start + 30 * 86_400;
  const quantities = [20, 50]
    .map((usd) => {
      return {
        usd,
        quantity: selections.filter((s) => {
          return s.usd === usd;
        }).length,
      };
    })
    .filter((s) => {
      return s.quantity > 0;
    });
  const subscription = {
    id: subscriptionId,
    customer: customerId,
    status: "active",
    cancel_at: null,
    cancel_at_period_end: false,
    schedule: null,
    trial_end: null,
    metadata,
    items: {
      data: [
        {
          price: { id: options.tier === "team" ? PRICE_PLAN_TEAM : PRICE_PLAN },
          quantity: 1,
          current_period_start: start,
          current_period_end: end,
        },
        ...quantities.map(({ usd, quantity }) => {
          return {
            price: { id: usd === 20 ? PRICE_20 : PRICE_50 },
            quantity,
            current_period_start: start,
            current_period_end: end,
          };
        }),
      ],
    },
  };
  if (options.stripeTransport === "http") {
    stripeGet(`subscriptions/${subscriptionId}`, subscription);
  } else {
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(subscription);
  }
  const event = {
    id: `evt_${randomUUID()}`,
    type: "invoice.paid",
    created: start,
    data: {
      object: {
        id: `in_${randomUUID()}`,
        customer: customerId,
        metadata,
        status: "paid",
        paid: true,
        paid_out_of_band: options.paidOutOfBand ?? false,
        currency: "usd",
        amount_paid:
          options.amountPaid ??
          selections.reduce((total, selection) => {
            return total + selection.usd * 100;
          }, 0),
        parent: {
          subscription_details: { subscription: subscriptionId, metadata },
        },
        lines: {
          has_more: false,
          data: quantities.map(({ usd, quantity }) => {
            return {
              id: `il_${randomUUID()}`,
              amount: usd * 100 * quantity,
              subtotal: usd * 100 * quantity,
              discount_amounts: [],
              quantity,
              price: { id: usd === 20 ? PRICE_20 : PRICE_50 },
              period: { start, end },
              parent: {
                type: "subscription_item_details",
                subscription_item_details: { proration: false },
              },
            };
          }),
        },
      },
    },
  };
  if (options.completeCheckout) {
    const completedSession = {
      id: sessionId,
      mode: "subscription",
      status: "complete",
      payment_status: "paid",
      customer: customerId,
      subscription: subscriptionId,
      metadata,
    };
    const paidSubscription = {
      ...subscription,
      latest_invoice: event.data.object,
    };
    if (options.stripeTransport === "http") {
      stripeGet(`checkout/sessions/${sessionId}`, completedSession);
      stripeGet(`subscriptions/${subscriptionId}`, paidSubscription);
    } else {
      context.mocks.stripe.checkout.sessions.retrieve.mockResolvedValue(
        completedSession,
      );
      context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(
        paidSubscription,
      );
    }
    const completed = await accept(
      setupApp({ context, routes: billingCheckoutRoutes })(
        billingCheckoutCompletionContract,
      ).complete({
        headers: { authorization: "Bearer clerk-session" },
        body: { sessionId },
      }),
      [200],
    );
    expect(completed.body).toStrictEqual({ completed: true });
  }
  const deliveries = options.deliveries ?? 1;
  if (options.stripeTransport === "http") {
    await Promise.all(
      Array.from({ length: deliveries }, () => {
        return deliverSignedStripeEvent(context.signal, event);
      }),
    );
    return event;
  }
  for (let index = 0; index < deliveries; index++) {
    context.mocks.stripe.webhooks.constructEventAsync.mockReturnValueOnce(
      event,
    );
  }
  await Promise.all(
    Array.from({ length: deliveries }, () => {
      return accept(
        setupApp({ context, routes: webhooksStripeRoutes })(
          webhookStripeContract,
        ).post({
          body: JSON.stringify(event),
          extraHeaders: { "stripe-signature": "t=1,v1=public-usage-pack" },
        }),
        [200],
      );
    }),
  );
  return event;
}
