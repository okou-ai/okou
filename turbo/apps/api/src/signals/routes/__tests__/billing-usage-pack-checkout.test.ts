import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { christmasContract } from "@okouai/api-contracts/contracts/christmas";
import { christmasRoutes } from "../christmas";
import { billingCreditCheckoutRoutes } from "../billing-credit-checkout";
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
  billingStatusContract,
  billingCreditCheckoutContract,
  billingUsagePackCatalogContract,
  billingUsagePackCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import { describe, expect, it, onTestFinished } from "vitest";

import { apiTestEnvironment } from "../../../__tests__/test-environment";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { billingCheckoutRoutes } from "../billing-checkout";
import { billingStatusRoutes } from "../billing-status";
import { createRouteMocks } from "./helpers/route-test";
import { createBddApi } from "./helpers/api-bdd";
import { grantInvoice } from "./helpers/stripe-invoice-grants";

import {
  generatedStripeCustomerId,
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";

const context = testContext();

const APP_ORIGIN = new URL(apiTestEnvironment.APP_URL).origin;
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const PLAN_PRO = apiTestEnvironment.OKOU_PRICE_USAGE_PACK_PLAN_PRO;
const PLAN_TEAM = apiTestEnvironment.OKOU_PRICE_USAGE_PACK_PLAN_TEAM;
const PACK_PRICE = {
  20: apiTestEnvironment.OKOU_PRICE_USAGE_PACK_20,
  50: apiTestEnvironment.OKOU_PRICE_USAGE_PACK_50,
  100: apiTestEnvironment.OKOU_PRICE_USAGE_PACK_100,
  200: apiTestEnvironment.OKOU_PRICE_USAGE_PACK_200,
} as const;
const PACK_BONUS = { 20: 400, 50: 2600, 100: 8700, 200: 22_200 } as const;
const SAVED_CARD = "pm_usage_pack_saved_card";
const redirects = Object.freeze({
  successUrl: `${APP_ORIGIN}/billing?usage=success`,
  cancelUrl: `${APP_ORIGIN}/billing?usage=canceled`,
});

type PackUsd = 0 | 20 | 50 | 100 | 200;

/** Stripe serves the configured usage pack Prices with their bonus metadata. */
function usagePackPrice(id: string) {
  const entry = Object.entries(PACK_PRICE).find(([, priceId]) => {
    return priceId === id;
  });
  if (!entry) {
    return {
      id,
      active: true,
      currency: "usd",
      type: "recurring",
      unit_amount: id === PLAN_TEAM ? 40_000 : 2000,
      recurring: { interval: "month", interval_count: 1 },
      product: "prod_usage_pack_plan",
    };
  }
  const usd = Number(entry[0]) as keyof typeof PACK_BONUS;
  return {
    id,
    active: true,
    currency: "usd",
    type: "recurring",
    recurring: { interval: "month", interval_count: 1 },
    unit_amount: usd * 100,
    tax_behavior: "exclusive",
    product: {
      id: `prod_usage_${usd}`,
      name: `Usage ${usd}`,
      metadata: { bonusCredits: String(PACK_BONUS[usd]) },
    },
  };
}

function stripeUsagePackCatalog() {
  context.mocks.stripe.prices.retrieve.mockImplementation((id) => {
    return Promise.resolve(usagePackPrice(String(id)));
  });
}

async function checkoutProvider(customerId: string, orgId: string) {
  await useStripeHttp(context.signal);
  stripePost("customers", () => {
    return { id: customerId };
  });
  stripeGet(`customers/${customerId}`, {
    id: customerId,
    metadata: { orgId },
    invoice_settings: { default_payment_method: SAVED_CARD },
    default_source: null,
  });
  stripeGet("subscriptions", { data: [], has_more: false });
  server.use(
    http.get("https://api.stripe.com/v1/prices/:price", ({ params }) => {
      return HttpResponse.json(usagePackPrice(String(params.price)));
    }),
  );
  const payments = stripePost("invoices/:id/pay", () => {
    return { status: "open" };
  });
  return payments;
}

function setup(
  options: {
    readonly otherMembers?: number;
    readonly invitations?: readonly string[];
  } = {},
) {
  const admin = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  const others = Array.from({ length: options.otherMembers ?? 0 }, () => {
    return `user_${randomUUID()}`;
  });
  const members = [admin.userId, ...others];
  createRouteMocks(context).clerk.session(admin.userId, admin.orgId);
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: admin.orgId,
    slug: `usage-${admin.orgId.slice(-8)}`,
    name: "Usage Pack Org",
    maxAllowedMemberships: 3,
    createdBy: admin.userId,
    createdAt: now(),
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
    (params: unknown) => {
      const { offset = 0, limit = 100 } = params as {
        offset?: number;
        limit?: number;
      };
      return Promise.resolve({
        data: members.slice(offset, offset + limit).map((userId) => {
          return {
            role: userId === admin.userId ? "org:admin" : "org:member",
            publicUserData: { userId },
            createdAt: now(),
          };
        }),
        totalCount: members.length,
      });
    },
  );
  context.mocks.clerk.organizations.getOrganizationInvitationList.mockResolvedValue(
    {
      data: (options.invitations ?? []).map((id) => {
        return {
          id,
          emailAddress: `${id}@example.com`,
          role: "org:member",
          status: "pending",
          createdAt: now(),
        };
      }),
      totalCount: options.invitations?.length ?? 0,
    },
  );
  stripeUsagePackCatalog();
  const customerId = `cus_${randomUUID().slice(0, 8)}`;
  context.mocks.stripe.customers.create.mockResolvedValue({ id: customerId });

  const appFor = setupApp({
    context,
    routes: [...billingCheckoutRoutes, ...billingStatusRoutes],
  });
  return {
    admin,
    members,
    customerId,
    checkout: appFor(billingUsagePackCheckoutContract),
    catalog: appFor(billingUsagePackCatalogContract),
    status: appFor(billingStatusContract),
  };
}

function packs(
  ...selections: readonly (readonly [string, PackUsd])[]
): { memberId: string; usagePackUsd: PackUsd }[] {
  return selections.map(([memberId, usagePackUsd]) => {
    return { memberId, usagePackUsd };
  });
}

/** The customer has a saved default card on Stripe. */
function savedCard(customerId: string, orgId: string): void {
  context.mocks.stripe.customers.retrieve.mockResolvedValue({
    id: customerId,
    metadata: { orgId },
    invoice_settings: { default_payment_method: SAVED_CARD },
    default_source: null,
  });
}

/** Stripe quotes the same amount for both preview modes unless given per mode. */
function stripeQuote(next: number, recurring: number = next): void {
  context.mocks.stripe.invoices.createPreview.mockImplementation(
    (params: unknown) => {
      const mode = (params as { preview_mode?: string }).preview_mode;
      const amount = mode === "recurring" ? recurring : next;
      return Promise.resolve({
        amount_due: amount,
        total: amount,
        subtotal: amount,
        currency: "usd",
        lines: { data: [], has_more: false },
      });
    },
  );
}

function paidSubscription(customerId: string, discount: number) {
  const subscriptionId = `sub_${randomUUID().slice(0, 8)}`;
  const start = Math.floor(now() / 1000);
  const period = { start, end: start + 30 * 86_400 };
  stripePost("subscriptions", (form) => {
    const metadata = stripeMetadata(form);
    const invoice = {
      id: `in_${subscriptionId}`,
      status: "paid",
      customer: customerId,
      amount_due: 2000 - discount,
      amount_paid: 2000 - discount,
      paid: true,
      paid_out_of_band: false,
      total: 2000 - discount,
      total_discount_amounts: [{ amount: discount }],
      subtotal: 2000,
      currency: "usd",
      hosted_invoice_url: null,
      metadata,
      parent: {
        subscription_details: { subscription: subscriptionId, metadata },
      },
      lines: {
        has_more: false,
        data: [
          {
            id: `il_${subscriptionId}`,
            amount: 2000,
            subtotal: 2000,
            discount_amounts: [{ amount: discount, discount: "di_test" }],
            quantity: 1,
            price: { id: PACK_PRICE[20] },
            period,
            parent: {
              type: "subscription_item_details",
              subscription_item_details: { proration: false },
            },
          },
        ],
      },
    };
    const subscription = {
      id: subscriptionId,
      customer: customerId,
      status: "active",
      cancel_at: null,
      cancel_at_period_end: false,
      schedule: null,
      trial_end: null,
      default_payment_method: SAVED_CARD,
      metadata,
      latest_invoice: invoice,
      items: {
        data: [
          {
            price: { id: PLAN_PRO },
            quantity: 1,
            current_period_start: period.start,
            current_period_end: period.end,
          },
          {
            price: { id: PACK_PRICE[20] },
            quantity: 1,
            current_period_start: period.start,
            current_period_end: period.end,
          },
        ],
      },
    };
    stripeGet(`subscriptions/${subscriptionId}`, subscription);
    return subscription;
  });
}

function previewTokenOf(body: unknown): string {
  if (
    typeof body !== "object" ||
    body === null ||
    !("previewToken" in body) ||
    typeof body.previewToken !== "string"
  ) {
    throw new Error("Expected a usage pack purchase preview");
  }
  return body.previewToken;
}

interface TrackedSession {
  id: string;
  url: string;
  status: "open" | "expired";
  params: unknown;
}

/** Stripe Checkout Sessions that can be read back and expired. */
function trackedCheckoutSessions(): TrackedSession[] {
  const sessions: TrackedSession[] = [];
  context.mocks.stripe.checkout.sessions.create.mockImplementation(
    (params: unknown) => {
      const id = `cs_${randomUUID()}`;
      const session: TrackedSession = {
        id,
        url: `https://checkout.stripe.test/${id}`,
        status: "open",
        params,
      };
      sessions.push(session);
      return Promise.resolve({ id, url: session.url, status: "open" });
    },
  );
  context.mocks.stripe.checkout.sessions.retrieve.mockImplementation(
    (id: unknown) => {
      const session = sessions.find((candidate) => {
        return candidate.id === id;
      });
      if (!session) {
        return Promise.reject(new Error(`Unknown session ${String(id)}`));
      }
      const { params } = session;
      const metadata = (params as { metadata?: unknown }).metadata;
      return Promise.resolve({
        id: session.id,
        url: session.status === "open" ? session.url : null,
        status: session.status,
        mode: "subscription",
        customer: (params as { customer?: unknown }).customer,
        metadata,
        subscription: null,
      });
    },
  );
  context.mocks.stripe.checkout.sessions.expire.mockImplementation(
    (id: unknown) => {
      const session = sessions.find((candidate) => {
        return candidate.id === id;
      });
      if (session) {
        session.status = "expired";
      }
      return Promise.resolve({ id, status: "expired" });
    },
  );
  return sessions;
}

describe("POST /api/billing/usage-pack-checkout", () => {
  it("billing-usage-pack-checkout-001 shows the Stripe-validated usage pack catalog", async () => {
    const { catalog, customerId, admin } = setup();
    await checkoutProvider(customerId, admin.orgId);

    const response = await accept(catalog.get({ headers }), [200]);

    expect(response.body).toStrictEqual({
      teamBasePriceUsd: 400,
      usagePacks: [
        {
          usagePackUsd: 20,
          priceUsd: 20,
          purchasedCredits: 20_000,
          bonusCredits: 400,
          totalCredits: 20_400,
        },
        {
          usagePackUsd: 50,
          priceUsd: 50,
          purchasedCredits: 50_000,
          bonusCredits: 2600,
          totalCredits: 52_600,
        },
        {
          usagePackUsd: 100,
          priceUsd: 100,
          purchasedCredits: 100_000,
          bonusCredits: 8700,
          totalCredits: 108_700,
        },
        {
          usagePackUsd: 200,
          priceUsd: 200,
          purchasedCredits: 200_000,
          bonusCredits: 22_200,
          totalCredits: 222_200,
        },
      ],
    });
  });

  it("billing-usage-pack-checkout-002 refuses a Pro checkout where no member gets a paid pack", async () => {
    const { admin, checkout } = setup();

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 0]),
          ...redirects,
        },
      }),
      [400],
    );

    expect(response.body.error).toMatchObject({
      message: "At least one member must have a paid usage pack",
      code: "BAD_REQUEST",
    });
  });

  it("billing-usage-pack-checkout-004 checks out Pro charging only the member with a paid pack", async () => {
    const { admin, members, checkout } = setup({ otherMembers: 1 });
    trackedCheckoutSessions();

    await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20], [members[1] ?? "", 0]),
          ...redirects,
        },
      }),
      [200],
    );

    const params = context.mocks.stripe.checkout.sessions.create.mock
      .calls[0]?.[0] as { metadata: Record<string, string> };
    expect(params).toMatchObject({
      line_items: [
        { price: PLAN_PRO, quantity: 1 },
        { price: PACK_PRICE[20], quantity: 1 },
      ],
    });
    expect(params.metadata.usagePackSubscriptionId).toStrictEqual(
      expect.any(String),
    );
  });

  it("opens paid Pro Checkout for the holder of a one-time Pro plan", async () => {
    mockNow(Date.parse("2026-06-01T12:00:00Z"));
    const { admin, customerId, checkout, status } = setup();
    await checkoutProvider(customerId, admin.orgId);
    const bdd = createBddApi(context);
    await bdd.bootstrapLimitedFreeOnboarding(bdd.user(admin));
    const price = "price_gift_to_purchase";
    stripeGet(`prices/${price}`, {
      id: price,
      type: "one_time",
      product: { id: "prod_gift", metadata: {} },
    });
    mockEnv("OKOU_PRICE_PLAN_GRANT_PRO", price);
    const start = Math.floor(now() / 1000);
    const end = start + 7 * 86_400;
    const expiresAt = new Date(end * 1000).toISOString();
    const invoice = grantInvoice(customerId, price, 1, {
      orgId: admin.orgId,
      planExpiresAt: expiresAt,
    });
    await deliverSignedStripeEvent(context.signal, {
      type: "invoice.paid",
      data: { object: invoice },
    });
    const before = (await accept(status.get({ headers }), [200])).body;
    expect(before).toMatchObject({
      tier: "pro",
      hasSubscription: false,
      currentPeriodEnd: expiresAt,
    });
    const id = `cs_${randomUUID()}`;
    const url = `https://checkout.stripe.test/${id}`;
    const sessions = stripePost("checkout/sessions", () => {
      return { id, url };
    });
    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    expect(response.body).toStrictEqual({ url });
    expect(sessions).toHaveLength(1);
    expect(Object.fromEntries(sessions[0] ?? [])).toMatchObject({
      mode: "subscription",
      customer: customerId,
      "line_items[0][price]": PLAN_PRO,
      "line_items[0][quantity]": "1",
      "line_items[1][price]": PACK_PRICE[20],
      "line_items[1][quantity]": "1",
    });
    expect(sessions[0]?.get("line_items[2][price]")).toBeNull();
  });

  it("billing-usage-pack-checkout-006 checks out Team for 101 members and a pending invitation", async () => {
    const invitationId = `orginv_${randomUUID()}`;
    const { admin, members, customerId, checkout } = setup({
      otherMembers: 100,
      invitations: [invitationId],
    });
    const sessions = trackedCheckoutSessions();
    const sizes: readonly PackUsd[] = [20, 50, 100, 200];
    const memberUsagePacks = [
      ...members.map((memberId, index) => {
        return { memberId, usagePackUsd: sizes[index] ?? (20 as PackUsd) };
      }),
      { memberId: invitationId, usagePackUsd: 20 as PackUsd },
    ];

    const response = await accept(
      checkout.create({
        headers,
        body: { tier: "team", memberUsagePacks, ...redirects },
      }),
      [200],
    );

    expect(response.body).toStrictEqual({ url: sessions[0]?.url });
    const [params, requestOptions] =
      context.mocks.stripe.checkout.sessions.create.mock.calls[0] ?? [];
    const snapshotId = (params as { metadata: Record<string, string> }).metadata
      .usagePackSubscriptionId;
    const metadata = {
      orgId: admin.orgId,
      tier: "team",
      priceId: PLAN_TEAM,
      purpose: "usage_pack_subscription",
      usagePackSubscriptionId: snapshotId,
    };
    expect(params).toStrictEqual({
      mode: "subscription",
      customer: customerId,
      line_items: [
        { price: PLAN_TEAM, quantity: 1 },
        { price: PACK_PRICE[20], quantity: 99 },
        { price: PACK_PRICE[50], quantity: 1 },
        { price: PACK_PRICE[100], quantity: 1 },
        { price: PACK_PRICE[200], quantity: 1 },
      ],
      allow_promotion_codes: true,
      success_url: redirects.successUrl,
      cancel_url: redirects.cancelUrl,
      metadata,
      subscription_data: { metadata },
    });
    expect(requestOptions).toStrictEqual({
      idempotencyKey: `usage-pack-checkout:${snapshotId}`,
    });
    const membershipReads =
      context.mocks.clerk.organizations.getOrganizationMembershipList.mock.calls.map(
        (call) => {
          return call[0];
        },
      );
    expect(membershipReads).toContainEqual(
      expect.objectContaining({ limit: 100, offset: 0 }),
    );
    expect(membershipReads).toContainEqual(
      expect.objectContaining({ limit: 100, offset: 100 }),
    );
  });

  it("billing-usage-pack-checkout-007 separates the immediate charge from the recurring amount", async () => {
    const { admin, customerId, checkout } = setup();
    await checkoutProvider(customerId, admin.orgId);
    const previews = stripePost("invoices/create_preview", (form) => {
      const amount = form.get("preview_mode") === "recurring" ? 4000 : 2000;
      return {
        currency: "usd",
        amount_due: amount,
        subtotal: amount,
        total: amount,
        lines: { data: [], has_more: false },
      };
    });
    paidSubscription(customerId, 0);
    const preview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    const confirmed = await accept(
      checkout.confirm({
        headers,
        body: { previewToken: previewTokenOf(preview.body) },
      }),
      [200],
    );

    expect(preview.body).toStrictEqual({
      status: "preview",
      purchaseType: "usage_pack",
      promotionCodesEnabled: true,
      tier: "pro",
      immediateAmountCents: 2000,
      nextRecurringAmountCents: 4000,
      currency: "usd",
      expiresAt: expect.any(String),
      previewToken: expect.any(String),
    });
    const modes = previews.map((form) => {
      return form.get("preview_mode");
    });
    expect(modes).toContain("next");
    expect(modes).toContain("recurring");
    expect(confirmed.body).toStrictEqual({
      status: "completed",
      hostedInvoiceUrl: null,
    });
  });

  it("billing-usage-pack-checkout-012 keeps one payable Checkout across concurrent different selections", async () => {
    const { admin, checkout, status } = setup();
    const sessions = trackedCheckoutSessions();
    const before = (await accept(status.get({ headers }), [200])).body;
    const request = (usd: PackUsd) => {
      return checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, usd]),
          ...redirects,
        },
      });
    };

    const concurrent = await Promise.all([
      accept(request(20), [200, 409]),
      accept(request(50), [200, 409]),
    ]);

    expect(
      concurrent.some((response) => {
        return response.status === 200;
      }),
    ).toBeTruthy();
    expect(sessions.length).toBeGreaterThanOrEqual(1);
    expect(sessions.length).toBeLessThanOrEqual(2);
    for (const session of sessions) {
      expect(session.params).toMatchObject({
        metadata: { usagePackSubscriptionId: expect.any(String) },
        line_items: [
          { price: PLAN_PRO, quantity: 1 },
          {
            price: expect.stringMatching(
              new RegExp(`^(${PACK_PRICE[20]}|${PACK_PRICE[50]})$`),
            ),
            quantity: 1,
          },
        ],
      });
    }
    expect(
      sessions.filter((session) => {
        return session.status === "open";
      }),
    ).toHaveLength(1);

    const replacement = await accept(request(100), [200]);

    expect(replacement.body).toStrictEqual({
      url: expect.stringMatching(/^https:\/\/checkout\.stripe\.test\//),
    });
    expect(
      sessions.filter((session) => {
        return session.status === "open";
      }),
    ).toHaveLength(1);
    const after = (await accept(status.get({ headers }), [200])).body;
    expect({ tier: after.tier, credits: after.credits }).toStrictEqual({
      tier: before.tier,
      credits: before.credits,
    });
  });

  it("billing-usage-pack-checkout-013 renews the expiry of a reused purchase preview", async () => {
    const start = Date.parse("2035-05-15T00:00:00.000Z");
    mockNow(start);
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(4000);
    const body = {
      tier: "pro" as const,
      supportsInAppPreview: true,
      memberUsagePacks: packs([admin.userId, 20]),
      ...redirects,
    };

    const first = await accept(checkout.create({ headers, body }), [200]);
    mockNow(start + 14 * 60_000);
    const reused = await accept(checkout.create({ headers, body }), [200]);

    expect(first.body).toMatchObject({
      expiresAt: new Date(start + 15 * 60_000).toISOString(),
    });
    expect(reused.body).toMatchObject({
      expiresAt: new Date(start + 29 * 60_000).toISOString(),
    });
  });

  it("billing-usage-pack-checkout-014 rejects a preview after a replacement preview retires it", async () => {
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(4000);
    const preview = (usd: PackUsd) => {
      return accept(
        checkout.create({
          headers,
          body: {
            tier: "pro",
            supportsInAppPreview: true,
            memberUsagePacks: packs([admin.userId, usd]),
            ...redirects,
          },
        }),
        [200],
      );
    };

    const first = await preview(20);
    await preview(50);
    const confirmed = await accept(
      checkout.confirm({
        headers,
        body: { previewToken: previewTokenOf(first.body) },
      }),
      [409],
    );

    expect(confirmed.body.error).toMatchObject({
      message: "Usage pack purchase preview is no longer valid",
      code: "CONFLICT",
    });
    expect(context.mocks.stripe.subscriptions.create).not.toHaveBeenCalled();
  });

  it("billing-usage-pack-checkout-016 retires a preview whose quote changed and allows a fresh preview", async () => {
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(4000);
    const body = {
      tier: "pro" as const,
      supportsInAppPreview: true,
      memberUsagePacks: packs([admin.userId, 20]),
      ...redirects,
    };
    const first = await accept(checkout.create({ headers, body }), [200]);
    const previewToken = previewTokenOf(first.body);
    stripeQuote(4100);

    const confirmed = await accept(
      checkout.confirm({ headers, body: { previewToken } }),
      [409],
    );
    const replay = await accept(
      checkout.confirm({ headers, body: { previewToken } }),
      [409],
    );
    stripeQuote(4000);
    const fresh = await accept(checkout.create({ headers, body }), [200]);

    const invalid = {
      message: "Usage pack purchase preview is no longer valid",
      code: "CONFLICT",
    };
    expect(confirmed.body.error).toMatchObject(invalid);
    expect(replay.body.error).toMatchObject(invalid);
    expect(fresh.body).toMatchObject({
      status: "preview",
      immediateAmountCents: 4000,
      nextRecurringAmountCents: 4000,
      currency: "usd",
    });
    expect(previewTokenOf(fresh.body)).not.toBe(previewToken);
    expect(context.mocks.stripe.subscriptions.create).not.toHaveBeenCalled();
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();
  });

  it.each(["once", "repeating", "forever"] as const)(
    "billing-usage-pack-checkout-030 prices and confirms a %s promotion on the saved card",
    async (duration) => {
      const { admin, customerId, checkout } = setup();

      const payments = await checkoutProvider(customerId, admin.orgId);
      const months = duration === "repeating" ? 3 : null;
      stripeGet("promotion_codes", {
        data: [
          {
            id: "promo_one",
            code: "SAVE",
            customer: customerId,
            promotion: {
              coupon: { valid: true, duration, duration_in_months: months },
            },
          },
        ],
      });
      const discounted = {
        currency: "usd",
        subtotal: 2000,
        amount_due: 1600,
        total_discount_amounts: [{ amount: 400 }],
      };
      const previews = stripePost("invoices/create_preview", (params) => {
        const mode = params.get("preview_mode");
        return mode === "recurring" && duration === "once"
          ? { currency: "usd", amount_due: 2000 }
          : discounted;
      });
      const url = "https://invoice.stripe.test/verification";
      const invoice = {
        ...discounted,
        id: "in_saved",
        status: "open",
        hosted_invoice_url: url,
      };
      const subscriptions = stripePost("subscriptions", () => {
        return {
          id: `sub_${randomUUID()}`,
          customer: customerId,
          status: "incomplete",
          metadata: { purchasePromotionId: "promo_one" },
          latest_invoice: invoice,
        };
      });
      const charges = stripePost("invoices/in_saved/pay", () => {
        return invoice;
      });
      const body = {
        tier: "pro" as const,
        supportsInAppPreview: true,
        memberUsagePacks: packs([admin.userId, 20]),
        ...redirects,
        promotionCode: " save ",
      };
      const preview = await accept(checkout.create({ headers, body }), [200]);
      expect(preview.body).toMatchObject({
        immediateAmountCents: 1600,
        nextRecurringAmountCents: duration === "once" ? 2000 : 1600,
        promotionCodesEnabled: true,
        promotion: {
          code: "SAVE",
          subtotalCents: 2000,
          discountCents: 400,
          duration,
          months,
        },
      });
      const result = await accept(
        checkout.create({
          headers,
          body: {
            ...body,
            promotionCode: undefined,
            previewToken: previewTokenOf(preview.body),
          },
        }),
        [200],
      );
      expect(result.body).toStrictEqual({
        status: "pending_payment",
        hostedInvoiceUrl: url,
      });
      expect(previews).toHaveLength(4);
      for (const form of [...previews, ...subscriptions]) {
        expect(form.getAll("discounts[0][promotion_code]")).toStrictEqual([
          "promo_one",
        ]);
        expect(form.get("discounts[1][promotion_code]")).toBeNull();
      }
      expect(subscriptions).toHaveLength(1);
      expect(charges).toHaveLength(1);
      expect(payments).toHaveLength(0);
    },
  );

  it("billing-usage-pack-checkout-032 activates a fully discounted first invoice without charging the card", async () => {
    const { admin, customerId, checkout, status } = setup();

    const payments = await checkoutProvider(customerId, admin.orgId);
    paidSubscription(customerId, 2000);

    stripeGet("promotion_codes", {
      data: [
        {
          id: "promo_free",
          code: "FREE",
          customer: null,
          promotion: {
            coupon: { valid: true, duration: "once", duration_in_months: null },
          },
        },
      ],
    });
    stripePost("invoices/create_preview", (params) => {
      const mode = params.get("preview_mode");
      return {
        currency: "usd",
        subtotal: 2000,
        amount_due: mode === "next" ? 0 : 2000,
        total_discount_amounts: mode === "next" ? [{ amount: 2000 }] : [],
      };
    });
    const preview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
          promotionCode: "FREE",
        },
      }),
      [200],
    );
    expect(preview.body).toMatchObject({
      immediateAmountCents: 0,
      nextRecurringAmountCents: 2000,
    });
    const result = await accept(
      checkout.confirm({
        headers,
        body: { previewToken: previewTokenOf(preview.body) },
      }),
      [200],
    );
    expect(result.body).toMatchObject({ status: "completed" });
    expect(payments).toHaveLength(0);
    const active = await accept(status.get({ headers }), [200]);
    expect(active.body.tier).toBe("pro");
  });

  it.each(["expired", "changed", "invoice"] as const)(
    "billing-usage-pack-checkout-031 never charges a stale 100% discount (%s)",
    async (reason) => {
      const { admin, customerId, checkout } = setup();

      const payments = await checkoutProvider(customerId, admin.orgId);
      const body = {
        tier: "pro" as const,
        supportsInAppPreview: true,
        memberUsagePacks: packs([admin.userId, 20]),
        ...redirects,
        promotionCode: "FREE",
      };
      stripeGet("promotion_codes", { data: [] });
      await accept(checkout.create({ headers, body }), [400]);
      stripeGet("promotion_codes", {
        data: [
          {
            id: "promo_free",
            code: "FREE",
            customer: null,
            promotion: {
              coupon: {
                valid: true,
                duration: "forever",
                duration_in_months: null,
              },
            },
          },
        ],
      });
      const invoice = {
        currency: "usd",
        subtotal: 2000,
        amount_due: 0,
        total_discount_amounts: [{ amount: 2000 }],
      };
      stripePost("invoices/create_preview", () => {
        return invoice;
      });
      const preview = await accept(checkout.create({ headers, body }), [200]);
      expect(preview.body).toMatchObject({
        immediateAmountCents: 0,
        nextRecurringAmountCents: 0,
      });
      if (reason === "expired") {
        stripeGet("promotion_codes", { data: [] });
      }
      if (reason === "changed") {
        let first = true;
        stripePost("invoices/create_preview", () => {
          if (first) {
            first = false;
            return invoice;
          }
          return { ...invoice, amount_due: 2000 };
        });
      }
      const subscriptions = stripePost("subscriptions", () => {
        return {
          id: `sub_${randomUUID()}`,
          customer: customerId,
          status: "incomplete",
          metadata: { purchasePromotionId: "promo_free" },
          latest_invoice: { ...invoice, status: "open", amount_due: 2000 },
        };
      });
      await accept(
        checkout.confirm({
          headers,
          body: { previewToken: previewTokenOf(preview.body) },
        }),
        [409],
      );
      expect(subscriptions).toHaveLength(reason === "invoice" ? 1 : 0);
      expect(payments).toHaveLength(0);
    },
  );

  it.each(["existing discount", "another customer", "ineligible items"])(
    "billing-usage-pack-checkout-033 rejects a promotion with %s without offering an undiscounted confirmation",
    async (reason) => {
      const { admin, customerId, checkout } = setup();
      const payments = await checkoutProvider(customerId, admin.orgId);
      stripeGet(`customers/${customerId}`, {
        id: customerId,
        metadata: { orgId: admin.orgId },
        invoice_settings: { default_payment_method: SAVED_CARD },
        discount:
          reason === "existing discount"
            ? { source: { coupon: "coupon_existing" } }
            : null,
      });
      stripeGet("promotion_codes", {
        data: [
          {
            id: "promo_other",
            code: "SAVE",
            customer: reason === "another customer" ? "cus_other" : null,
            promotion: {
              coupon: {
                valid: true,
                duration: "once",
                duration_in_months: null,
              },
            },
          },
        ],
      });
      const previews = stripePost("invoices/create_preview", () => {
        return {
          currency: "usd",
          amount_due: 2000,
          total: 2000,
          subtotal: 2000,
          lines: { data: [], has_more: false },
        };
      });
      const subscriptions = stripePost("subscriptions", () => {
        return {};
      });
      const sessions = stripePost("checkout/sessions", () => {
        return {};
      });
      const request = {
        tier: "pro" as const,
        supportsInAppPreview: true,
        memberUsagePacks: packs([admin.userId, 20]),
        ...redirects,
      };
      await accept(
        checkout.create({
          headers,
          body: { ...request, promotionCode: "SAVE" },
        }),
        [400],
      );
      expect(previews).toHaveLength(reason === "ineligible items" ? 2 : 0);
      expect(subscriptions).toHaveLength(0);
      expect(sessions).toHaveLength(0);
      expect(payments).toHaveLength(0);
      const fresh = await accept(
        checkout.create({ headers, body: request }),
        [200],
      );
      expect(fresh.body).toMatchObject({
        status: "preview",
        immediateAmountCents: 2000,
      });
      expect(fresh.body).not.toHaveProperty("promotion");
    },
  );

  it("billing-usage-pack-checkout-019 tries the saved card and hands back the open invoice", async () => {
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(4000);
    const subscriptionId = `sub_${randomUUID().slice(0, 8)}`;
    const hostedInvoiceUrl = `https://invoice.stripe.test/${subscriptionId}`;
    const openInvoice = {
      id: `in_${subscriptionId}`,
      status: "open",
      customer: customerId,
      amount_due: 4000,
      amount_paid: 0,
      currency: "usd",
      hosted_invoice_url: hostedInvoiceUrl,
      metadata: {},
      lines: { data: [], has_more: false },
    };
    context.mocks.stripe.subscriptions.create.mockImplementation(
      (params: unknown) => {
        const { metadata } = params as { metadata: Record<string, string> };
        return Promise.resolve({
          id: subscriptionId,
          customer: customerId,
          status: "incomplete",
          cancel_at: null,
          cancel_at_period_end: false,
          schedule: null,
          trial_end: null,
          default_payment_method: SAVED_CARD,
          metadata,
          latest_invoice: openInvoice,
          items: {
            data: [
              { price: { id: PLAN_PRO }, quantity: 1 },
              { price: { id: PACK_PRICE[20] }, quantity: 1 },
            ],
          },
        });
      },
    );
    context.mocks.stripe.invoices.pay.mockRejectedValue(
      Object.assign(new Error("Payment requires authentication"), {
        type: "StripeCardError",
        code: "invoice_payment_intent_requires_action",
      }),
    );
    context.mocks.stripe.invoices.retrieve.mockResolvedValue(openInvoice);

    const preview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    const confirmed = await accept(
      checkout.confirm({
        headers,
        body: { previewToken: previewTokenOf(preview.body) },
      }),
      [200],
    );

    expect(confirmed.body).toStrictEqual({
      status: "pending_payment",
      hostedInvoiceUrl,
    });
    expect(context.mocks.stripe.invoices.pay).toHaveBeenCalledWith(
      openInvoice.id,
      {},
      {
        idempotencyKey: expect.stringContaining(
          "billing-operation:usage-pack:",
        ),
      },
    );
  });

  it("billing-usage-pack-checkout-022 reuses one open Checkout when previews lose their saved card", async () => {
    const { admin, customerId, checkout } = setup();
    const withCard = {
      id: customerId,
      metadata: { orgId: admin.orgId },
      invoice_settings: { default_payment_method: SAVED_CARD },
      default_source: null,
    };
    context.mocks.stripe.customers.retrieve
      .mockResolvedValueOnce(withCard)
      .mockResolvedValueOnce(withCard)
      .mockResolvedValue({
        ...withCard,
        invoice_settings: { default_payment_method: null },
      });
    stripeQuote(4000);
    trackedCheckoutSessions();
    const memberUsagePacks = packs([admin.userId, 20]);
    const firstBody = {
      tier: "pro" as const,
      supportsInAppPreview: true,
      memberUsagePacks,
      ...redirects,
    };
    const secondBody = {
      ...firstBody,
      successUrl: `${APP_ORIGIN}/billing?usage=success-again`,
      cancelUrl: `${APP_ORIGIN}/billing?usage=canceled-again`,
    };

    const first = await accept(
      checkout.create({ headers, body: firstBody }),
      [200],
    );
    const second = await accept(
      checkout.create({ headers, body: secondBody }),
      [200],
    );
    const firstSubmit = await accept(
      checkout.create({
        headers,
        body: { ...firstBody, previewToken: previewTokenOf(first.body) },
      }),
      [200],
    );
    const secondSubmit = await accept(
      checkout.create({
        headers,
        body: { ...secondBody, previewToken: previewTokenOf(second.body) },
      }),
      [200],
    );
    const repeated = await accept(
      checkout.create({
        headers,
        body: { tier: "pro", memberUsagePacks, ...redirects },
      }),
      [200],
    );

    expect(firstSubmit.body).toStrictEqual({
      status: "checkout_required",
      checkoutUrl: expect.stringMatching(/^https:\/\/checkout\.stripe\.test\//),
    });
    const checkoutUrl = (firstSubmit.body as { checkoutUrl: string })
      .checkoutUrl;
    expect(secondSubmit.body).toStrictEqual({
      status: "checkout_required",
      checkoutUrl,
    });
    expect(repeated.body).toStrictEqual({ url: checkoutUrl });
    expect(context.mocks.stripe.checkout.sessions.create).toHaveBeenCalledTimes(
      1,
    );
    expect(
      context.mocks.stripe.checkout.sessions.retrieve,
    ).toHaveBeenCalledTimes(2);
  });

  it("billing-usage-pack-checkout-024 rejects a member selection that misses a current member", async () => {
    const { admin, checkout } = setup({ otherMembers: 1 });

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [400],
    );

    expect(response.body.error).toMatchObject({
      message: "Organization members changed; refresh billing and try again",
      code: "BAD_REQUEST",
    });
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();
  });
});

describe("Plan checkout through POST /api/billing/usage-pack-checkout", () => {
  /** A signed Stripe invoice activates a Plan subscription for the workspace. */
  async function activePlan(tier: "pro" | "team") {
    const workspace = setup();
    await postSubscriptionInvoicePaid(context.signal, {
      ...workspace.admin,
      tier,
      customerId: generatedStripeCustomerId(),
      subscriptionId: generatedStripeSubscriptionId(),
      currentPeriodEnd: new Date("2099-04-20T00:00:00.000Z"),
    });
    await expect(
      accept(workspace.status.get({ headers }), [200]),
    ).resolves.toMatchObject({ body: { tier, status: "active" } });
    stripeUsagePackCatalog();
    return workspace;
  }

  it.each([
    ["billing-checkout-017", "team"],
    ["billing-checkout-018", "pro"],
  ] as const)(
    "%s refuses a new Pro Plan checkout while a %s subscription is active",
    async (_id, current) => {
      const { admin, checkout } = await activePlan(current);

      const response = await accept(
        checkout.create({
          headers,
          body: {
            tier: "pro",
            memberUsagePacks: packs([admin.userId, 20]),
            ...redirects,
          },
        }),
        [400],
      );

      expect(response.body.error).toStrictEqual({
        message:
          "Existing subscriptions must migrate before starting usage pack checkout",
        code: "BAD_REQUEST",
      });
      expect(
        context.mocks.stripe.checkout.sessions.create,
      ).not.toHaveBeenCalled();
    },
  );
  it("billing-checkout-003 refuses Plan checkout for a member who is not an organization admin", async () => {
    const { admin, checkout } = setup();
    createRouteMocks(context).clerk.session(
      admin.userId,
      admin.orgId,
      "org:member",
    );

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [403],
    );

    expect(response.body.error).toStrictEqual({
      message: "Only org admins can manage billing",
      code: "FORBIDDEN",
    });
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();
  });

  it("billing-checkout-004 returns a hosted Stripe Checkout URL for an admin's Pro Plan", async () => {
    const { admin, customerId, checkout } = setup();
    const sessions = trackedCheckoutSessions();

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );

    expect(sessions).toHaveLength(1);
    expect(response.body).toMatchObject({ url: sessions[0]?.url });
    expect(context.mocks.stripe.customers.create).toHaveBeenCalledWith(
      expect.objectContaining({
        metadata: expect.objectContaining({ orgId: admin.orgId }),
      }),
      expect.anything(),
    );
    expect(sessions[0]?.params).toMatchObject({
      mode: "subscription",
      customer: customerId,
      allow_promotion_codes: true,
      success_url: redirects.successUrl,
      cancel_url: redirects.cancelUrl,
      line_items: [
        { price: PLAN_PRO, quantity: 1 },
        { price: PACK_PRICE[20], quantity: 1 },
      ],
      metadata: expect.objectContaining({ orgId: admin.orgId, tier: "pro" }),
    });
  });

  it("billing-checkout-013 refreshes a saved-card Plan preview whose card was replaced instead of charging the old card", async () => {
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(2000);
    const body = {
      tier: "pro" as const,
      supportsInAppPreview: true,
      memberUsagePacks: packs([admin.userId, 20]),
      ...redirects,
    };
    const preview = await accept(checkout.create({ headers, body }), [200]);
    const token = previewTokenOf(preview.body);
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customerId,
      metadata: { orgId: admin.orgId },
      invoice_settings: { default_payment_method: "pm_replacement_card" },
      default_source: null,
    });

    const stale = await accept(
      checkout.confirm({ headers, body: { previewToken: token } }),
      [409],
    );
    const refreshed = await accept(checkout.create({ headers, body }), [200]);

    expect(stale.body.error).toStrictEqual({
      message: "Usage pack purchase preview is no longer valid",
      code: "CONFLICT",
    });
    expect(context.mocks.stripe.subscriptions.create).not.toHaveBeenCalled();
    expect(refreshed.body).toMatchObject({
      status: "preview",
      tier: "pro",
      immediateAmountCents: 2000,
      nextRecurringAmountCents: 2000,
      currency: "usd",
    });
    expect(previewTokenOf(refreshed.body)).not.toBe(token);
  });

  it("billing-checkout-015 gives an opted-in admin without a saved card hosted Checkout instead of a preview", async () => {
    const { admin, customerId, checkout } = setup();
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customerId,
      metadata: { orgId: admin.orgId },
      invoice_settings: { default_payment_method: null },
      default_source: null,
    });
    const sessions = trackedCheckoutSessions();

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );

    expect(sessions).toHaveLength(1);
    expect(response.body).toMatchObject({ url: sessions[0]?.url });
    expect(response.body).not.toHaveProperty("previewToken");
    expect(context.mocks.stripe.invoices.createPreview).not.toHaveBeenCalled();
  });

  it("billing-checkout-022 refuses a success URL outside the platform origin", async () => {
    const { admin, checkout } = setup();

    const response = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          successUrl: "https://evil.example.com/billing?usage=success",
          cancelUrl: redirects.cancelUrl,
        },
      }),
      [400],
    );

    expect(response.body.error).toStrictEqual({
      message: "successUrl and cancelUrl must match the platform origin",
      code: "BAD_REQUEST",
    });
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();
  });

  it("billing-checkout-010 pays a saved-card Pro usage-pack preview through confirm and activates the plan", async () => {
    const start = Date.parse("2035-06-01T00:00:00.000Z");
    mockNow(start);
    const { admin, customerId, checkout, status } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(2000);
    const subscriptionId = `sub_${randomUUID().slice(0, 8)}`;
    const periodStart = Math.floor(start / 1000);
    const periodEnd = periodStart + 30 * 24 * 60 * 60;
    const invoiceLines = [
      {
        id: `il_plan_${subscriptionId}`,
        amount: 0,
        subtotal: 0,
        discount_amounts: [],
        quantity: 1,
        price: { id: PLAN_PRO },
        period: { start: periodStart, end: periodEnd },
        parent: {
          type: "subscription_item_details",
          subscription_item_details: { proration: false },
        },
      },
      {
        id: `il_pack_${subscriptionId}`,
        amount: 2000,
        subtotal: 2000,
        discount_amounts: [],
        quantity: 1,
        price: { id: PACK_PRICE[20] },
        period: { start: periodStart, end: periodEnd },
        parent: {
          type: "subscription_item_details",
          subscription_item_details: { proration: false },
        },
      },
    ];
    let createdSubscription: Record<string, unknown> | null = null;
    const makeInvoice = (
      invoiceStatus: "open" | "paid",
      metadata: Record<string, string>,
    ) => {
      return {
        id: `in_${subscriptionId}`,
        status: invoiceStatus,
        customer: customerId,
        amount_due: invoiceStatus === "paid" ? 0 : 2000,
        amount_paid: invoiceStatus === "paid" ? 2000 : 0,
        currency: "usd",
        billing_reason: "subscription_create",
        hosted_invoice_url:
          invoiceStatus === "paid"
            ? null
            : `https://invoice.stripe.test/${subscriptionId}`,
        metadata,
        parent: {
          type: "subscription_details",
          subscription_details: { subscription: subscriptionId, metadata },
        },
        lines: { data: invoiceLines, has_more: false },
      };
    };
    context.mocks.stripe.subscriptions.create.mockImplementation(
      (params: unknown) => {
        const { metadata } = params as { metadata: Record<string, string> };
        createdSubscription = {
          id: subscriptionId,
          customer: customerId,
          status: "incomplete",
          cancel_at: null,
          cancel_at_period_end: false,
          schedule: null,
          trial_end: null,
          default_payment_method: SAVED_CARD,
          metadata,
          latest_invoice: makeInvoice("open", metadata),
          items: {
            data: [
              {
                id: "si_plan",
                price: {
                  id: PLAN_PRO,
                  recurring: { interval: "month", interval_count: 1 },
                },
                quantity: 1,
                current_period_start: periodStart,
                current_period_end: periodEnd,
              },
              {
                id: "si_pack",
                price: {
                  id: PACK_PRICE[20],
                  recurring: { interval: "month", interval_count: 1 },
                },
                quantity: 1,
                current_period_start: periodStart,
                current_period_end: periodEnd,
              },
            ],
          },
        };
        context.mocks.stripe.invoices.pay.mockResolvedValue(
          makeInvoice("paid", metadata),
        );
        context.mocks.stripe.subscriptions.retrieve.mockResolvedValue({
          ...createdSubscription,
          status: "active",
        });
        return Promise.resolve(createdSubscription);
      },
    );

    const preview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    expect(preview.body).toMatchObject({
      status: "preview",
      tier: "pro",
      immediateAmountCents: 2000,
      nextRecurringAmountCents: 2000,
      currency: "usd",
    });
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();

    mockNow(start + 60_000);
    const confirmed = await accept(
      checkout.confirm({
        headers,
        body: { previewToken: previewTokenOf(preview.body) },
      }),
      [200],
    );
    expect(confirmed.body).toStrictEqual({
      status: "completed",
      hostedInvoiceUrl: null,
    });
    expect(context.mocks.stripe.subscriptions.create).toHaveBeenCalledWith(
      expect.objectContaining({
        customer: customerId,
        default_payment_method: SAVED_CARD,
        payment_behavior: "default_incomplete",
      }),
      {
        idempotencyKey: expect.stringMatching(/^usage-pack:.+:subscription$/u),
      },
    );
    expect(context.mocks.stripe.invoices.pay).toHaveBeenCalledWith(
      `in_${subscriptionId}`,
      {},
      {
        idempotencyKey: expect.stringContaining(
          "billing-operation:usage-pack:",
        ),
      },
    );

    const billing = await accept(status.get({ headers }), [200]);
    expect(billing.body).toMatchObject({
      tier: "pro",
      status: "active",
    });
  });

  it("billing-checkout-014 rejects competing previews, concurrent duplicate confirms, and stale replays", async () => {
    const start = Date.parse("2035-06-02T00:00:00.000Z");
    mockNow(start);
    const { admin, customerId, checkout } = setup();
    savedCard(customerId, admin.orgId);
    stripeQuote(2000);
    const periodStart = Math.floor(start / 1000);
    const periodEnd = periodStart + 30 * 24 * 60 * 60;
    const listedSubscriptions: Record<string, unknown>[] = [];
    context.mocks.stripe.subscriptions.list.mockResolvedValue({
      data: listedSubscriptions,
      has_more: false,
    });
    const subscriptionId = `sub_${randomUUID().slice(0, 8)}`;
    const createStarted = createDeferredPromise<void>(context.signal);
    const releaseCreate = createDeferredPromise<void>(context.signal);
    const release = () => {
      if (!releaseCreate.settled()) {
        releaseCreate.resolve();
      }
    };
    onTestFinished(release);
    context.mocks.stripe.subscriptions.create.mockImplementation(
      async (params: unknown) => {
        const { metadata } = params as { metadata: Record<string, string> };
        const paidInvoice = {
          id: `in_${subscriptionId}`,
          status: "paid",
          customer: customerId,
          amount_due: 0,
          amount_paid: 2000,
          currency: "usd",
          billing_reason: "subscription_create",
          hosted_invoice_url: null,
          metadata,
          parent: {
            type: "subscription_details",
            subscription_details: { subscription: subscriptionId, metadata },
          },
          lines: {
            data: [
              {
                id: `il_plan_${subscriptionId}`,
                amount: 0,
                subtotal: 0,
                discount_amounts: [],
                quantity: 1,
                price: { id: PLAN_PRO },
                period: { start: periodStart, end: periodEnd },
                parent: {
                  type: "subscription_item_details",
                  subscription_item_details: { proration: false },
                },
              },
              {
                id: `il_pack_${subscriptionId}`,
                amount: 2000,
                subtotal: 2000,
                discount_amounts: [],
                quantity: 1,
                price: { id: PACK_PRICE[20] },
                period: { start: periodStart, end: periodEnd },
                parent: {
                  type: "subscription_item_details",
                  subscription_item_details: { proration: false },
                },
              },
            ],
            has_more: false,
          },
        };
        const createdSubscription = {
          id: subscriptionId,
          customer: customerId,
          status: "active",
          cancel_at: null,
          cancel_at_period_end: false,
          schedule: null,
          trial_end: null,
          default_payment_method: SAVED_CARD,
          metadata,
          latest_invoice: paidInvoice,
          items: {
            data: [
              {
                id: "si_plan",
                price: {
                  id: PLAN_PRO,
                  recurring: { interval: "month", interval_count: 1 },
                },
                quantity: 1,
                current_period_start: periodStart,
                current_period_end: periodEnd,
              },
              {
                id: "si_pack",
                price: {
                  id: PACK_PRICE[20],
                  recurring: { interval: "month", interval_count: 1 },
                },
                quantity: 1,
                current_period_start: periodStart,
                current_period_end: periodEnd,
              },
            ],
          },
        };
        if (!createStarted.settled()) {
          createStarted.resolve();
          await releaseCreate.promise;
        }
        listedSubscriptions.push(createdSubscription);
        context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(
          createdSubscription,
        );
        return createdSubscription;
      },
    );

    const teamPreview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "team",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    const proPreview = await accept(
      checkout.create({
        headers,
        body: {
          tier: "pro",
          supportsInAppPreview: true,
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      }),
      [200],
    );
    const proToken = previewTokenOf(proPreview.body);
    const teamToken = previewTokenOf(teamPreview.body);

    const invalidError = {
      message: "Usage pack purchase preview is no longer valid",
      code: "CONFLICT",
    };
    const firstConfirmPromise = accept(
      checkout.confirm({ headers, body: { previewToken: proToken } }),
      [200],
    );
    const firstStage = await settleIncludingAbort(() => {
      return Promise.race([
        createStarted.promise.then(() => {
          return "created" as const;
        }),
        firstConfirmPromise.then(() => {
          return "completed" as const;
        }),
      ]);
    });
    if (!firstStage.ok) {
      release();
      await settleIncludingAbort(firstConfirmPromise);
      throw firstStage.error;
    }
    expect(firstStage.value).toBe("created");

    const secondConfirmResult = await settleIncludingAbort(() => {
      return accept(
        checkout.confirm({ headers, body: { previewToken: proToken } }),
        [409],
      );
    });
    release();
    const firstConfirmResult = await settleIncludingAbort(firstConfirmPromise);
    if (!secondConfirmResult.ok) {
      throw secondConfirmResult.error;
    }
    if (!firstConfirmResult.ok) {
      throw firstConfirmResult.error;
    }
    expect(firstConfirmResult.value.body).toStrictEqual({
      status: "completed",
      hostedInvoiceUrl: null,
    });
    expect(secondConfirmResult.value.body.error).toStrictEqual(invalidError);

    const rejectedTeam = await accept(
      checkout.confirm({ headers, body: { previewToken: teamToken } }),
      [409],
    );
    expect(rejectedTeam.body.error).toStrictEqual(invalidError);

    listedSubscriptions.push({
      id: `sub_other_team_${randomUUID().slice(0, 8)}`,
      customer: customerId,
      status: "active",
      metadata: { orgId: admin.orgId },
      items: { data: [{ price: { id: PLAN_TEAM }, quantity: 1 }] },
    });
    const staleReplay = await accept(
      checkout.confirm({ headers, body: { previewToken: teamToken } }),
      [409],
    );
    expect(staleReplay.body.error).toStrictEqual(invalidError);
    expect(context.mocks.stripe.subscriptions.create).toHaveBeenCalledTimes(1);
    expect(context.mocks.stripe.subscriptions.cancel).not.toHaveBeenCalled();
    expect(context.mocks.stripe.invoices.pay).not.toHaveBeenCalled();
  });
});

async function holidayBilling(enabled = true) {
  mockOptionalEnv("CHRISTMAS_2026_COUPON_ID", "coupon_30");
  mockNow(new Date("2026-12-25T08:00Z"));
  mockEnv("OKOU_PRICE_CUSTOM_CREDIT_UNIT", "price_christmas_unit");
  const { admin, checkout, customerId } = setup();
  await updateFeatureSwitchesForUser(context, admin, {
    [FeatureSwitchKey.Christmas2026]: enabled,
  });
  const topUp = setupApp({ context, routes: billingCreditCheckoutRoutes })(
    billingCreditCheckoutContract,
  );
  const stripe = context.mocks.stripe;
  stripe.customers.retrieve.mockResolvedValue({
    id: customerId,
    discount: null,
    metadata: { orgId: admin.orgId },
  });
  stripe.prices.retrieve.mockImplementation((id) => {
    return Promise.resolve(
      id === "price_christmas_unit"
        ? {
            id,
            active: true,
            type: "one_time",
            unit_amount: 100,
            currency: "usd",
            product: "prod_unit",
          }
        : usagePackPrice(String(id)),
    );
  });
  stripe.coupons.retrieve.mockResolvedValue({
    id: "coupon_30",
    valid: true,
    duration: "once",
    percent_off: 30,
    applies_to: { products: ["prod_unit", "prod_usage_pack_plan"] },
  });
  const promotionId = "promo_" + randomUUID().replaceAll("-", "");
  stripe.promotionCodes.create.mockResolvedValue({
    id: promotionId,
    customer: customerId,
  });
  const sessions = trackedCheckoutSessions();
  const paid = new Set<string>();
  const settling = new Set<string>();
  stripe.checkout.sessions.retrieve.mockImplementation((id) => {
    const session = sessions.find((s) => {
      return s.id === id;
    });
    if (!session) {
      throw new Error("Missing session");
    }
    return Promise.resolve({
      ...session,
      metadata: metadataOfCheckout(session),
      status:
        paid.has(session.id) || settling.has(session.id)
          ? "complete"
          : session.status,
      payment_status: paid.has(session.id) ? "paid" : "unpaid",
    });
  });
  return {
    sessions,
    admin,
    customerId,
    promotionId,
    paid,
    settling,
    stripe,
    pro: () => {
      return checkout.create({
        headers,
        body: {
          tier: "pro",
          memberUsagePacks: packs([admin.userId, 20]),
          ...redirects,
        },
      });
    },
    buy: (credits = 20_000) => {
      return topUp.create({ headers, body: { credits, ...redirects } });
    },
  };
}
function metadataOfCheckout(s: TrackedSession) {
  return (s.params as { metadata: Record<string, string> }).metadata;
}
test("the disabled campaign leaves top-ups and Pro checkout unchanged", async () => {
  const { buy, pro, sessions, stripe } = await holidayBilling(false);
  await accept(buy(), [200]);
  await accept(pro(), [200]);
  expect(sessions).toHaveLength(2);
  for (const session of sessions) {
    expect(session.params).not.toHaveProperty("discounts");
    expect(metadataOfCheckout(session)).not.toHaveProperty("christmasOffer");
  }
  expect(stripe.coupons.retrieve).not.toHaveBeenCalled();
  expect(stripe.promotionCodes.create).not.toHaveBeenCalled();
});
test("one paid $20 top-up uses the entire offer and a smaller top-up does not", async () => {
  const { promotionId, buy, pro, paid, sessions, stripe, customerId } =
    await holidayBilling();
  await accept(buy(19_000), [200]);
  expect(stripe.promotionCodes.create).not.toHaveBeenCalled();
  await accept(buy(), [200]);
  expect(stripe.promotionCodes.create).toHaveBeenCalledWith(
    expect.objectContaining({
      promotion: { type: "coupon", coupon: "coupon_30" },
      customer: customerId,
      max_redemptions: 1,
      restrictions: { minimum_amount: 2000, minimum_amount_currency: "usd" },
      expires_at: Date.parse("2027-01-11T08:00Z") / 1000,
    }),
    expect.anything(),
  );
  expect(sessions[1]?.params).toMatchObject({
    discounts: [{ promotion_code: promotionId }],
    metadata: { creditsAmountMode: "amount_subtotal" },
  });
  paid.add(sessions[1]?.id ?? "");
  await accept(pro(), [200]);
  expect(sessions[2]?.params).not.toHaveProperty("discounts");
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
});
test("a paid Pro subscription consumes the same account offer and discounts only the plan", async () => {
  const { buy, pro, paid, sessions, stripe, customerId } =
    await holidayBilling();
  await accept(pro(), [200]);
  expect(stripe.promotionCodes.create).toHaveBeenCalledWith(
    expect.objectContaining({
      promotion: { type: "coupon", coupon: "coupon_30" },
      customer: customerId,
      max_redemptions: 1,
      restrictions: { minimum_amount: 2000, minimum_amount_currency: "usd" },
      expires_at: Date.parse("2027-01-11T08:00Z") / 1000,
    }),
    expect.anything(),
  );
  paid.add(sessions[0]?.id ?? "");
  await accept(buy(), [200]);
  expect(sessions[1]?.params).not.toHaveProperty("discounts");
});
test("changing category reuses the same promotion after retiring an unpaid checkout", async () => {
  const { promotionId, buy, pro, sessions, stripe } = await holidayBilling();
  await accept(buy(), [200]);
  await accept(pro(), [200]);
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
  expect(sessions[0]?.status).toBe("expired");
  expect(sessions[1]?.params).toMatchObject({
    discounts: [{ promotion_code: promotionId }],
  });
});
test("simultaneous top-up and Pro requests leave at most one open discounted checkout", async () => {
  const { buy, pro, sessions } = await holidayBilling();
  const results = await Promise.all([buy(), pro()]);
  expect(
    results.some((r) => {
      return r.status === 200;
    }),
  ).toBeTruthy();
  expect(
    sessions.filter((s) => {
      return (
        s.status === "open" && metadataOfCheckout(s).christmasOffer === "2026"
      );
    }),
  ).toHaveLength(1);
});

test("a pending payment blocks a second discounted session until settlement", async () => {
  const { pro, buy, paid, settling, sessions, stripe } = await holidayBilling();
  await accept(pro(), [200]);
  const sessionId = sessions[0]?.id ?? "";
  settling.add(sessionId);
  await accept(buy(), [409]);
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
  paid.add(sessionId);
  await accept(buy(), [200]);
  expect(sessions[1]?.params).not.toHaveProperty("discounts");
});
test("switching from an unpaid Pro order to credits retires the Pro checkout", async () => {
  const { promotionId, pro, buy, sessions } = await holidayBilling();
  await accept(pro(), [200]);
  await accept(buy(), [200]);
  expect(sessions[0]?.status).toBe("expired");
  expect(sessions[1]?.params).toMatchObject({
    discounts: [{ promotion_code: promotionId }],
  });
});
test("discounted checkout is available through January 10 Pacific time only", async () => {
  const { promotionId, buy, sessions, stripe } = await holidayBilling();
  mockNow(new Date("2026-12-25T07:59:59Z"));
  await accept(buy(), [200]);
  expect(stripe.promotionCodes.create).not.toHaveBeenCalled();
  mockNow(new Date("2027-01-11T07:59:59Z"));
  await accept(buy(), [200]);
  expect(sessions[1]?.params).toMatchObject({
    discounts: [{ promotion_code: promotionId }],
  });
  mockNow(new Date("2027-01-11T08:00Z"));
  await accept(buy(), [200]);
  expect(sessions[2]?.params).not.toHaveProperty("discounts");
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
});

test("a verified failed delayed payment releases only the matching reservation", async () => {
  const { buy, sessions, settling } = await holidayBilling();
  const activity = setupApp({ context, routes: christmasRoutes })(
    christmasContract,
  );
  await accept(buy(), [200]);
  const first = sessions[0];
  if (!first) {
    throw new Error("Missing Checkout");
  }
  settling.add(first.id);
  expect((await accept(activity.status({ headers }), [200])).body.offer).toBe(
    "pending",
  );
  const failure = {
    type: "checkout.session.async_payment_failed",
    data: {
      object: {
        id: first.id,
        mode: "payment",
        status: "complete",
        payment_status: "unpaid",
        metadata: metadataOfCheckout(first),
      },
    },
  };
  await deliverSignedStripeEvent(context.signal, failure);
  await deliverSignedStripeEvent(context.signal, failure);
  expect((await accept(activity.status({ headers }), [200])).body.offer).toBe(
    "ready",
  );
});

test("keeps an unused promotion in the issuing workspace and blocks duplicate issuance by another admin", async () => {
  const { buy, admin, stripe } = await holidayBilling();
  const activity = setupApp({ context, routes: christmasRoutes })(
    christmasContract,
  );
  await accept(buy(), [200]);
  for (const [userId, orgId] of [
    [admin.userId, "org_" + randomUUID()],
    ["user_" + randomUUID(), admin.orgId],
  ] as const) {
    await updateFeatureSwitchesForUser(
      context,
      { userId, orgId },
      {
        [FeatureSwitchKey.Christmas2026]: true,
      },
    );
    if (orgId !== admin.orgId) {
      const id = "cus_" + randomUUID().slice(0, 8);
      stripe.customers.create.mockResolvedValue({ id });
      stripe.customers.retrieve.mockResolvedValue({
        id,
        discount: null,
        metadata: { orgId },
      });
    }
    expect((await accept(activity.status({ headers }), [200])).body.offer).toBe(
      "assigned",
    );
    await accept(buy(), [200]);
  }
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
});

test("recovers the same customer promotion after a partial Stripe response", async () => {
  const { buy, stripe, customerId, promotionId, sessions } =
    await holidayBilling();
  stripe.promotionCodes.create.mockResolvedValueOnce({
    id: promotionId,
    customer: null,
  });
  await accept(buy(), [409]);
  await accept(buy(), [409]);
  expect(sessions).toHaveLength(0);
  mockNow(new Date("2026-12-25T08:35Z"));
  stripe.promotionCodes.list.mockImplementation((params) => {
    return Promise.resolve({
      data: [
        {
          ...(params as { code: string }),
          id: promotionId,
          customer: customerId,
          promotion: { coupon: "coupon_30" },
        },
      ],
    });
  });
  await accept(buy(), [200]);
  expect(stripe.promotionCodes.list).toHaveBeenCalledWith(
    expect.objectContaining({
      customer: customerId,
      code: expect.stringMatching(/^OKOU[a-f0-9]{32}$/u),
    }),
  );
  expect(stripe.promotionCodes.create).toHaveBeenCalledTimes(1);
  expect(sessions[0]?.params).toMatchObject({
    discounts: [{ promotion_code: promotionId }],
  });
});
