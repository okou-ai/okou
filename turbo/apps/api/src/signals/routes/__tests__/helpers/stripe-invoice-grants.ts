import { randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { number, object, record, string } from "zod";

import { apiTestStripeCustomerId } from "../../../../__tests__/mocks";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { mockNow, now } from "../../../../lib/time";
import { createBddApi } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";

export const proPrice = "price_one_time_pro";
export const teamPrice = "price_one_time_team";
export const singleCreditPrice = "price_single_credit";
export const thousandCreditPrice = "price_thousand_credits";
export const ends = "2026-06-08T12:00:00.000Z";

function readHistoricalPlanFixture() {
  const source = new URL(
    "../../../../../../../../docs/billing/stripe-contract.md",
    import.meta.url,
  );
  const block =
    /^```json historical-plan-invoice-fixtures\r?\n([\s\S]*?)\r?\n```$/m.exec(
      readFileSync(source, "utf8"),
    );
  if (!block?.[1]) {
    throw new Error(
      "Missing historical plan invoice fixtures in the Stripe contract",
    );
  }
  const fields = record(string(), string());
  return object({
    subscriptionStatus: string(),
    line: object({
      price: object({ id: string() }),
      quantity: number().int().positive(),
      period: object({ start: number().int(), end: number().int() }),
    }),
    planMetadata: fields,
    bundledMetadata: fields,
  }).parse(JSON.parse(block[1]));
}

export const historicalPlanFixture = readHistoricalPlanFixture();

export function historicalPlanInvoice(
  customer: string,
  recipient: { orgId: string; tier: "pro" | "team"; userId?: string },
) {
  const template = recipient.userId
    ? historicalPlanFixture.bundledMetadata
    : historicalPlanFixture.planMetadata;
  return {
    id: `in_${randomUUID()}`,
    customer,
    status: "paid",
    amount_paid: 0,
    subtotal: 0,
    total: 0,
    metadata: { ...template, ...recipient },
    parent: null,
    lines: {
      has_more: false,
      data: [{ id: `il_${randomUUID()}`, ...historicalPlanFixture.line }],
    },
  };
}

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
  const webhooks = createWebhookCallbackApi(context);
  async function workspace() {
    mockNow(Date.parse("2026-06-01T12:00:00.000Z"));
    webhooks.configureStripeBillingEnv();
    mockEnv("OKOU_TASK_INVOICE_OFFERS_ONLY", "true");
    mockEnv("OKOU_PRICE_PLAN_GRANT_PRO", proPrice);
    mockEnv("OKOU_PRICE_PLAN_GRANT_TEAM", teamPrice);
    mockEnv("OKOU_PRICE_CREDIT_SINGLE", singleCreditPrice);
    mockEnv("OKOU_PRICE_CUSTOM_CREDIT_UNIT", thousandCreditPrice);
    const orgId = `org_${randomUUID()}`;
    const admin = bdd.user({ orgId });
    const customer = apiTestStripeCustomerId(orgId);
    await bdd.bootstrapLimitedFreeOnboarding(admin);
    context.mocks.stripe.customers.retrieve.mockResolvedValue({
      id: customer,
      object: "customer",
      metadata: { orgId },
    });
    context.mocks.stripe.subscriptions.list.mockResolvedValue({
      data: [],
      has_more: false,
    });
    return {
      admin,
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
    if (
      type === "invoice.created" ||
      type === "invoice.updated" ||
      type === "invoice.finalized"
    ) {
      context.mocks.stripe.invoices.retrieve.mockResolvedValue(object);
    }
    return webhooks.postStripeEvent(
      {
        id: `evt_${randomUUID()}`,
        type,
        created: Math.floor(now() / 1000),
        data: { object },
      },
      [status],
    );
  }

  return { bdd, runs, workspace, deliver };
}
