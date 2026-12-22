import { randomUUID } from "node:crypto";

import { apiTestStripeCustomerId } from "../../../../__tests__/mocks";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { mockNow, now } from "../../../../lib/time";
import { createBddApi } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { http, HttpResponse } from "msw";
import { server } from "../../../../mocks/server";
import { apiTestRewardCatalog } from "../../../../test-fixtures/reward-catalog";
import { deliverSignedStripeEvent } from "./signed-stripe-event";
import { useStripeHttp } from "./stripe-http";

const stripeApi = "https://api.stripe.com/v1";
function serveCustomer(id: string, orgId: string) {
  server.use(
    http.get(`${stripeApi}/customers/${id}`, () => {
      return HttpResponse.json({ id, object: "customer", metadata: { orgId } });
    }),
  );
}

export function serveStripeWorkspace(customer: string, orgId: string) {
  serveCustomer(customer, orgId);
  const cancellations: string[] = [];
  server.use(
    http.get(`${stripeApi}/products/${apiTestRewardCatalog.id}`, () => {
      return HttpResponse.json(apiTestRewardCatalog);
    }),
    http.post(`${stripeApi}/customers`, async ({ request }) => {
      const requestedOrgId = new URLSearchParams(await request.text()).get(
        "metadata[orgId]",
      );
      if (!requestedOrgId) {
        return HttpResponse.json(
          { error: { message: "Missing orgId" } },
          { status: 400 },
        );
      }
      return HttpResponse.json({
        id: apiTestStripeCustomerId(requestedOrgId),
        metadata: { orgId: requestedOrgId },
      });
    }),
    http.get(`${stripeApi}/prices/:id`, ({ params }) => {
      if (params.id === "price_bdd_concurrency") {
        return HttpResponse.json({
          id: params.id,
          active: true,
          currency: "usd",
          unit_amount: 4200,
          type: "recurring",
          recurring: { interval: "month", interval_count: 1 },
          product: "prod_concurrency",
        });
      }
      return HttpResponse.json({
        id: params.id,
        active: true,
        currency: "usd",
        type: "one_time",
        product: { id: "prod_grant", metadata: {} },
      });
    }),
    http.get(`${stripeApi}/subscriptions`, () => {
      return HttpResponse.json({ data: [], has_more: false });
    }),
    http.delete(`${stripeApi}/subscriptions/:id`, ({ request }) => {
      cancellations.push(request.url);
      return HttpResponse.json({ status: "canceled" });
    }),
  );
  return cancellations;
}

export const proPrice = "price_one_time_pro";
export const teamPrice = "price_one_time_team";
export const singleCreditPrice = "price_single_credit";
export const thousandCreditPrice = "price_thousand_credits";
export const ends = "2026-06-08T12:00:00.000Z";

export function grantInvoice(
  customer: string,
  price: string,
  quantity: number,
  metadata: Record<string, string>,
  charge: "discounted" | "paid" = "discounted",
) {
  const start = Math.floor(now() / 1000);
  const expiry = metadata.planExpiresAt ?? metadata.creditsExpiresAt;
  const requestedEnd = expiry ? Date.parse(expiry) / 1000 : start;
  const end = requestedEnd > start ? Math.floor(requestedEnd) : start;
  const unitCents = price === singleCreditPrice ? 0.1 : 100;
  const subtotal = Math.round(quantity * unitCents);
  const amountPaid = charge === "paid" ? subtotal : 0;
  const discounts =
    charge === "paid" ? [] : [{ amount: subtotal, discount: "di_gift" }];
  return {
    id: `in_${randomUUID()}`,
    object: "invoice",
    created: start,
    status: "paid",
    amount_paid: amountPaid,
    amount_due: amountPaid,
    subtotal,
    total: amountPaid,
    total_discount_amounts: discounts,
    currency: "usd",
    customer,
    metadata,
    parent: null,
    lines: {
      has_more: false,
      data: [
        {
          id: `il_${randomUUID()}`,
          pricing: { type: "price_details", price_details: { price } },
          quantity,
          amount: subtotal,
          discount_amounts: discounts,
          parent: { type: "invoice_item_details" },
          period: { start, end },
        },
      ],
    },
  };
}

export function createInvoiceGrantFixture(context: TestContext) {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);

  async function workspace(options: { readonly provisionOnly?: boolean } = {}) {
    mockNow(Date.parse("2026-06-01T12:00:00.000Z"));
    await useStripeHttp(context.signal);
    mockEnv("OKOU_PRICE_PRO", "price_bdd_pro");
    mockEnv("OKOU_PRICE_TEAM", "price_bdd_team");
    mockEnv("OKOU_PRICE_CONCURRENCY", "price_bdd_concurrency");
    mockEnv("OKOU_PRICE_PLAN_GRANT_PRO", proPrice);
    mockEnv("OKOU_PRICE_PLAN_GRANT_TEAM", teamPrice);
    mockEnv("OKOU_PRICE_CREDIT_SINGLE", singleCreditPrice);
    mockEnv("OKOU_PRICE_CUSTOM_CREDIT_UNIT", thousandCreditPrice);
    const orgId = `org_${randomUUID()}`;
    const admin = bdd.user({ orgId });
    const customer = apiTestStripeCustomerId(orgId);
    const cancellations = serveStripeWorkspace(customer, orgId);
    if (options.provisionOnly) {
      await bdd.provisionWorkspace(admin);
    } else {
      await bdd.bootstrapLimitedFreeOnboarding(admin);
    }
    return {
      admin,
      cancellations,
      orgId,
      customer,
      status: () => {
        return runs.readBillingStatus(admin);
      },
      credits: () => {
        return runs.readUsagePackCredits(admin);
      },
    };
  }

  function deliver(type: string, object: unknown, status: 200 | 500 = 200) {
    return deliverSignedStripeEvent(
      context.signal,
      { type, data: { object } },
      status,
    );
  }

  return { bdd, runs, workspace, deliver };
}
