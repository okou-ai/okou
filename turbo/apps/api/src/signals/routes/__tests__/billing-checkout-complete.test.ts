import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { useStripeHttp } from "./helpers/stripe-http";
import {
  stripeGet,
  stripePost,
  stripeMetadata,
} from "./helpers/stripe-requests";
import { deliverSignedStripeEvent } from "./helpers/signed-stripe-event";
import { randomUUID } from "node:crypto";
import {
  billingCheckoutCompletionContract,
  billingStatusContract,
  billingUsagePackCheckoutContract,
  billingUsagePackCreditsContract,
} from "@okouai/api-contracts/contracts/billing";
import { webhookStripeContract } from "@okouai/api-contracts/contracts/webhooks";
import { describe, expect, it } from "vitest";

import { apiTestEnvironment } from "../../../__tests__/test-environment";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { billingCheckoutRoutes } from "../billing-checkout";
import { billingStatusRoutes } from "../billing-status";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { webhooksStripeRoutes } from "../webhooks-stripe";
import { createBddApi } from "./helpers/api-bdd";
import { grantInvoice, teamPrice } from "./helpers/stripe-invoice-grants";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

const APP_ORIGIN = "http://localhost:3002";
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const PRO_PRICE = apiTestEnvironment.OKOU_PRICE_PRO;
const TEAM_PRICE = apiTestEnvironment.OKOU_PRICE_TEAM;
const USAGE_PACK_PLAN_PRO_PRICE =
  apiTestEnvironment.OKOU_PRICE_USAGE_PACK_PLAN_PRO;
const USAGE_PACK_20_PRICE = apiTestEnvironment.OKOU_PRICE_USAGE_PACK_20;

interface Admin {
  readonly orgId: string;
  readonly userId: string;
}

function seconds(date: number): number {
  return Math.floor(date / 1000);
}

function setup() {
  const admin: Admin = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  createRouteMocks(context).clerk.session(admin.userId, admin.orgId);
  mockOptionalEnv("STRIPE_WEBHOOK_SECRET", "whsec_checkout_complete");
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: admin.orgId,
    slug: `billing-${admin.orgId.slice(-8)}`,
    name: "Checkout Complete Org",
    maxAllowedMemberships: 3,
    createdBy: admin.userId,
    createdAt: now(),
  });
  const appFor = setupApp({
    context,
    routes: [
      ...billingCheckoutRoutes,
      ...billingStatusRoutes,
      ...billingUsagePackCreditsRoutes,
      ...webhooksStripeRoutes,
    ],
  });
  const checkout = appFor(billingCheckoutCompletionContract);
  const usagePackCheckout = appFor(billingUsagePackCheckoutContract);
  const status = appFor(billingStatusContract);
  const credits = appFor(billingUsagePackCreditsContract);
  const webhook = appFor(webhookStripeContract);

  async function readStatus() {
    return (await accept(status.get({ headers }), [200])).body;
  }

  async function readCredits() {
    const body = (await accept(credits.get({ headers }), [200])).body;
    const sortGrants = (grants: typeof body.creditGrants) => {
      // Timestamp ties have no grant ordering contract; break ties by grant id.
      return [...grants].sort((left, right) => {
        return (
          right.createdAt.localeCompare(left.createdAt) ||
          left.id.localeCompare(right.id)
        );
      });
    };
    return {
      ...body,
      creditGrants: sortGrants(body.creditGrants),
      ...(body.memberCredits
        ? {
            memberCredits: body.memberCredits.map((member) => {
              return {
                ...member,
                creditGrants: sortGrants(member.creditGrants),
              };
            }),
          }
        : {}),
    };
  }

  async function complete(sessionId: string) {
    return await checkout.complete({ headers, body: { sessionId } });
  }

  async function deliverStripeEvent(event: Record<string, unknown>) {
    const stripeEvent = {
      id: `evt_${randomUUID()}`,
      created: seconds(now()),
      ...event,
    };
    context.mocks.stripe.webhooks.constructEventAsync.mockReturnValueOnce(
      stripeEvent,
    );
    return await webhook.post({
      body: JSON.stringify(stripeEvent),
      extraHeaders: { "stripe-signature": "t=1,v1=checkout-complete" },
    });
  }

  /**
   * Starts a Pro plan checkout through the current plan entry, which creates
   * the org's Stripe customer.
   */
  async function startProCheckout(customerId: string, sessionId: string) {
    const prices = context.mocks.stripe.prices.retrieve.getMockImplementation();
    mockUsagePackCatalog();
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            role: "org:admin",
            publicUserData: { userId: admin.userId },
            createdAt: now(),
          },
        ],
      },
    );
    context.mocks.clerk.organizations.getOrganizationInvitationList.mockResolvedValue(
      { data: [] },
    );
    context.mocks.stripe.customers.create.mockResolvedValueOnce({
      id: customerId,
    });
    context.mocks.stripe.checkout.sessions.create.mockResolvedValueOnce({
      id: sessionId,
      url: `https://checkout.stripe.test/${sessionId}`,
    });
    await accept(
      usagePackCheckout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: [{ memberId: admin.userId, usagePackUsd: 20 }],
          successUrl: `${APP_ORIGIN}/billing?billing=success`,
          cancelUrl: `${APP_ORIGIN}/billing?billing=canceled`,
        },
      }),
      [200],
    );
    // Later Stripe deliveries read their own prices, not this checkout's catalog.
    if (prices) {
      context.mocks.stripe.prices.retrieve.mockImplementation(prices);
    } else {
      context.mocks.stripe.prices.retrieve.mockReset();
    }
  }

  function stripeCustomerFor(customerId: string) {
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customerId,
      metadata: { orgId: admin.orgId },
    });
  }

  /** Stripe catalog for the configured usage-pack prices. */
  function usagePackPrice(id: string) {
    const packs = new Map<string, readonly [number, number]>([
      [apiTestEnvironment.OKOU_PRICE_USAGE_PACK_20, [20, 400]],
      [apiTestEnvironment.OKOU_PRICE_USAGE_PACK_50, [50, 2600]],
      [apiTestEnvironment.OKOU_PRICE_USAGE_PACK_100, [100, 8700]],
      [apiTestEnvironment.OKOU_PRICE_USAGE_PACK_200, [200, 22_200]],
    ]);

    const pack = typeof id === "string" ? packs.get(id) : undefined;
    const [usd, bonusCredits] = pack ?? [20, 0];
    return {
      id,
      active: true,
      currency: "usd",
      type: "recurring",
      recurring: { interval: "month", interval_count: 1 },
      unit_amount: usd * 100,
      tax_behavior: "exclusive",
      product: pack
        ? {
            id: `prod_usage_${usd}`,
            name: `$${usd} usage pack`,
            metadata: { bonusCredits: String(bonusCredits) },
            tax_code: "txcd_10000000",
          }
        : { id: `prod_${String(id)}`, metadata: {} },
    };
  }

  function mockUsagePackCatalog() {
    context.mocks.stripe.prices.retrieve.mockImplementation((id) => {
      return Promise.resolve(usagePackPrice(String(id)));
    });
  }

  return {
    admin,
    checkout,
    usagePackCheckout,
    usagePackPrice,
    readStatus,
    readCredits,
    complete,
    deliverStripeEvent,
    startProCheckout,
    stripeCustomerFor,
  };
}

interface SubscriptionShape {
  readonly subscriptionId: string;
  readonly customerId: string;
  readonly prices: readonly string[];
  readonly periodEnd: number;
  readonly metadata?: Record<string, unknown>;
}

function stripeInvoice(
  shape: SubscriptionShape,
  invoiceId: string,
  invoiceStatus: "open" | "paid",
  amountCents: number,
) {
  const periodStart = shape.periodEnd - 30 * 86_400;
  return {
    id: invoiceId,
    object: "invoice",
    status: invoiceStatus,
    customer: shape.customerId,
    amount_paid: invoiceStatus === "paid" ? amountCents : 0,
    amount_due: amountCents,
    total: amountCents,
    subtotal: amountCents,
    currency: "usd",
    metadata: shape.metadata ?? {},
    parent: {
      subscription_details: {
        subscription: shape.subscriptionId,
        metadata: shape.metadata ?? {},
      },
    },
    lines: {
      has_more: false,
      data: shape.prices.map((priceId, index) => {
        return {
          id: `il_${invoiceId}_${index}`,
          price: { id: priceId },
          quantity: 1,
          amount: index === 0 ? amountCents : 0,
          parent: { type: "subscription_item_details" },
          period: { start: periodStart, end: shape.periodEnd },
        };
      }),
    },
  };
}

function stripeSubscription(
  shape: SubscriptionShape,
  latestInvoice: Record<string, unknown>,
) {
  const periodStart = shape.periodEnd - 30 * 86_400;
  return {
    id: shape.subscriptionId,
    object: "subscription",
    status: "active",
    customer: shape.customerId,
    cancel_at_period_end: false,
    cancel_at: null,
    schedule: null,
    trial_end: null,
    metadata: shape.metadata ?? {},
    latest_invoice: latestInvoice,
    items: {
      data: shape.prices.map((priceId, index) => {
        return {
          id: `si_${shape.subscriptionId}_${index}`,
          price: { id: priceId },
          quantity: 1,
          current_period_start: periodStart,
          current_period_end: shape.periodEnd,
        };
      }),
    },
  };
}

function completedSession(
  sessionId: string,
  customerId: string,
  subscriptionId: string | null,
) {
  return {
    id: sessionId,
    object: "checkout.session",
    status: "complete",
    mode: "subscription",
    customer: customerId,
    subscription: subscriptionId,
  };
}

describe("POST /api/billing/checkout/complete", () => {
  it("billing-checkout-complete-007 rejects an expired checkout instead of reporting it as pending", async () => {
    const api = setup();
    const customerId = `cus_${randomUUID().slice(0, 8)}`;
    const sessionId = `cs_${randomUUID()}`;
    await api.startProCheckout(customerId, sessionId);
    context.mocks.stripe.checkout.sessions.retrieve.mockResolvedValue({
      id: sessionId,
      object: "checkout.session",
      status: "expired",
      mode: "subscription",
      customer: customerId,
      subscription: null,
    });

    const response = await accept(api.complete(sessionId), [400]);

    expect(response.body.error).toMatchObject({
      code: "BAD_REQUEST",
      message: "Checkout session expired",
    });
    expect(context.mocks.stripe.subscriptions.retrieve).not.toHaveBeenCalled();
  });

  it("billing-checkout-complete-008 rejects a completed checkout that belongs to another customer", async () => {
    const api = setup();
    const customerId = `cus_${randomUUID().slice(0, 8)}`;
    await api.startProCheckout(customerId, `cs_${randomUUID()}`);
    const sessionId = `cs_${randomUUID()}`;
    context.mocks.stripe.checkout.sessions.retrieve.mockResolvedValue(
      completedSession(
        sessionId,
        `cus_${randomUUID().slice(0, 8)}`,
        `sub_${randomUUID().slice(0, 8)}`,
      ),
    );

    const response = await accept(api.complete(sessionId), [400]);

    expect(response.body.error).toMatchObject({
      code: "BAD_REQUEST",
      message: "Checkout session does not belong to current organization",
    });
  });

  it("billing-checkout-complete-005 refuses a completed checkout that would downgrade a Team organization", async () => {
    const api = setup();
    const customerId = `cus_${randomUUID().slice(0, 8)}`;
    await api.startProCheckout(customerId, `cs_${randomUUID()}`);
    api.stripeCustomerFor(customerId);
    const team: SubscriptionShape = {
      subscriptionId: `sub_${randomUUID().slice(0, 8)}`,
      customerId,
      prices: [TEAM_PRICE],
      periodEnd: seconds(now()) + 30 * 86_400,
    };
    const teamInvoice = stripeInvoice(
      team,
      `in_${randomUUID().slice(0, 8)}`,
      "paid",
      10_000,
    );
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValueOnce(
      stripeSubscription(team, teamInvoice),
    );
    await accept(
      api.deliverStripeEvent({
        type: "invoice.paid",
        data: { object: teamInvoice },
      }),
      [200],
    );
    expect((await api.readStatus()).tier).toBe("team");
    const pro: SubscriptionShape = {
      ...team,
      subscriptionId: `sub_${randomUUID().slice(0, 8)}`,
      prices: [PRO_PRICE],
    };
    const sessionId = `cs_${randomUUID()}`;
    context.mocks.stripe.checkout.sessions.retrieve.mockResolvedValue(
      completedSession(sessionId, customerId, pro.subscriptionId),
    );
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(
      stripeSubscription(
        pro,
        stripeInvoice(pro, `in_${randomUUID().slice(0, 8)}`, "paid", 2000),
      ),
    );

    const response = await accept(api.complete(sessionId), [400]);

    expect(response.body.error).toMatchObject({
      code: "BAD_REQUEST",
      message:
        "Cannot create Pro checkout while current tier is Team; use billing management to change plans",
    });
    await expect(api.readStatus()).resolves.toMatchObject({
      tier: "team",
      subscriptionStatus: "active",
    });
  });

  it("billing-checkout-complete-001 grants a paid Pro checkout once even when the webhook arrives later", async () => {
    mockNow(Date.parse("2026-03-02T00:00:00.000Z"));
    const api = setup();
    const customerId = `cus_${randomUUID().slice(0, 8)}`;
    const sessionId = `cs_${randomUUID()}`;
    await api.startProCheckout(customerId, sessionId);
    api.stripeCustomerFor(customerId);
    const shape: SubscriptionShape = {
      subscriptionId: `sub_${randomUUID().slice(0, 8)}`,
      customerId,
      prices: [PRO_PRICE],
      periodEnd: seconds(now()) + 30 * 86_400,
    };
    const invoiceId = `in_${randomUUID().slice(0, 8)}`;
    const openInvoice = stripeInvoice(shape, invoiceId, "open", 2000);
    const paidInvoice = stripeInvoice(shape, invoiceId, "paid", 2000);
    context.mocks.stripe.checkout.sessions.retrieve.mockResolvedValue(
      completedSession(sessionId, customerId, shape.subscriptionId),
    );
    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(
      stripeSubscription(shape, openInvoice),
    );

    const pending = await accept(api.complete(sessionId), [200]);
    expect(pending.body).toStrictEqual({ completed: false });
    expect((await api.readStatus()).tier).not.toBe("pro");

    context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(
      stripeSubscription(shape, paidInvoice),
    );
    const concurrent = await Promise.all([
      accept(api.complete(sessionId), [200]),
      accept(api.complete(sessionId), [200]),
    ]);
    const later = await accept(api.complete(sessionId), [200]);
    for (const response of [...concurrent, later]) {
      expect(response.body).toStrictEqual({ completed: true });
    }

    const reconciled = await api.readStatus();
    expect(reconciled).toMatchObject({
      tier: "pro",
      subscriptionStatus: "active",
      hasSubscription: true,
      currentPeriodEnd: new Date(shape.periodEnd * 1000).toISOString(),
      credits: 20_000,
    });
    const reconciledCredits = await api.readCredits();

    await accept(
      api.deliverStripeEvent({
        type: "invoice.paid",
        data: { object: paidInvoice },
      }),
      [200],
    );

    await expect(api.readStatus()).resolves.toStrictEqual(reconciled);
    await expect(api.readCredits()).resolves.toStrictEqual(reconciledCredits);
  });

  it("billing-checkout-complete-002 grants a paid usage pack checkout once even when the webhook arrives later", async () => {
    const status = await settleUsagePackCheckout(
      "pro",
      USAGE_PACK_PLAN_PRO_PRICE,
    );
    expect(status.tier).toBe("pro");
  });

  it("settles a gifted Team workspace's paid Team checkout once before the webhook arrives", async () => {
    const status = await settleUsagePackCheckout(
      "team",
      apiTestEnvironment.OKOU_PRICE_USAGE_PACK_PLAN_TEAM,
    );
    expect(status.tier).toBe("team");
  });

  async function settleUsagePackCheckout(tier: "team" | "pro", price: string) {
    mockNow(Date.parse("2026-03-02T00:00:00.000Z"));
    const api = setup();
    await useStripeHttp(context.signal);
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            role: "org:admin",
            publicUserData: { userId: api.admin.userId },
            createdAt: now(),
          },
        ],
      },
    );
    context.mocks.clerk.organizations.getOrganizationInvitationList.mockResolvedValue(
      { data: [] },
    );
    const customerId = `cus_${randomUUID().slice(0, 8)}`;
    const sessionId = `cs_${randomUUID()}`;
    stripePost("customers", () => {
      return { id: customerId };
    });
    stripeGet(`customers/${customerId}`, {
      id: customerId,
      metadata: { orgId: api.admin.orgId },
    });
    stripeGet("subscriptions", { data: [], has_more: false });
    server.use(
      http.get("https://api.stripe.com/v1/prices/:price", ({ params }) => {
        return HttpResponse.json(api.usagePackPrice(String(params.price)));
      }),
    );
    if (tier === "team") {
      const bdd = createBddApi(context);
      await bdd.bootstrapLimitedFreeOnboarding(bdd.user(api.admin));
      mockEnv("OKOU_PRICE_PLAN_GRANT_TEAM", teamPrice);
      const grant = grantInvoice(customerId, teamPrice, 1, {
        orgId: api.admin.orgId,
        planExpiresAt: new Date(now() + 7 * 86_400_000).toISOString(),
      });
      await deliverSignedStripeEvent(context.signal, {
        type: "invoice.paid",
        data: { object: grant },
      });
      await expect(api.readStatus()).resolves.toMatchObject({
        tier: "team",
        hasSubscription: false,
      });
    }
    const before = await api.readCredits();
    let checkoutMetadata: Record<string, string> = {};
    stripePost("checkout/sessions", (body) => {
      checkoutMetadata = stripeMetadata(body);
      return {
        id: sessionId,
        url: `https://checkout.stripe.test/${sessionId}`,
      };
    });
    await accept(
      api.usagePackCheckout.create({
        headers,
        body: {
          tier,
          memberUsagePacks: [{ memberId: api.admin.userId, usagePackUsd: 20 }],
          successUrl: `${APP_ORIGIN}/billing?billing=success`,
          cancelUrl: `${APP_ORIGIN}/billing?billing=canceled`,
        },
      }),
      [200],
    );

    const shape: SubscriptionShape = {
      subscriptionId: `sub_${randomUUID().slice(0, 8)}`,
      customerId,
      prices: [USAGE_PACK_20_PRICE, price],
      periodEnd: seconds(now()) + 30 * 86_400,
      metadata: checkoutMetadata,
    };
    const invoiceId = `in_${randomUUID().slice(0, 8)}`;
    const openInvoice = stripeInvoice(shape, invoiceId, "open", 2000);
    const paidInvoice = stripeInvoice(shape, invoiceId, "paid", 2000);
    stripeGet(`checkout/sessions/${sessionId}`, {
      ...completedSession(sessionId, customerId, shape.subscriptionId),
      metadata: checkoutMetadata,
    });
    stripeGet(
      `subscriptions/${shape.subscriptionId}`,
      stripeSubscription(shape, openInvoice),
    );

    const pending = await accept(api.complete(sessionId), [200]);
    expect(pending.body).toStrictEqual({ completed: false });
    if (tier === "team") {
      await expect(api.readStatus()).resolves.toMatchObject({
        tier,
        hasSubscription: false,
      });
    } else {
      expect((await api.readStatus()).tier).not.toBe("pro");
    }

    stripeGet(
      `subscriptions/${shape.subscriptionId}`,
      stripeSubscription(shape, paidInvoice),
    );
    const concurrent = await Promise.all([
      accept(api.complete(sessionId), [200]),
      accept(api.complete(sessionId), [200]),
    ]);
    const later = await accept(api.complete(sessionId), [200]);
    for (const response of [...concurrent, later]) {
      expect(response.body).toStrictEqual({ completed: true });
    }

    const reconciled = await api.readStatus();
    expect(reconciled).toMatchObject({
      subscriptionStatus: "active",
      hasSubscription: true,
      currentPeriodEnd: new Date(shape.periodEnd * 1000).toISOString(),
    });
    const reconciledCredits = await api.readCredits();
    expect(reconciledCredits).toMatchObject({
      hasUsagePack: true,
      totalCredits: before.totalCredits + 20_400,
      purchasedCredits: 20_000,
      bonusCredits: before.bonusCredits + 400,
    });
    expect(reconciledCredits.creditGrants).toHaveLength(
      before.creditGrants.length + 2,
    );

    await deliverSignedStripeEvent(context.signal, {
      type: "invoice.paid",
      data: { object: paidInvoice },
    });
    await expect(api.readStatus()).resolves.toStrictEqual(reconciled);
    await expect(api.readCredits()).resolves.toStrictEqual(reconciledCredits);
    return reconciled;
  }
});
