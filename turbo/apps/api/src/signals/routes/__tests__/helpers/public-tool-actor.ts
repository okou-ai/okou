import { randomUUID } from "node:crypto";
import { billingCreditCheckoutContract } from "@okouai/api-contracts/contracts/billing";
import { expect } from "vitest";
import {
  array,
  number,
  object,
  record,
  string,
  type infer as zInfer,
} from "zod";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { billingCreditCheckoutRoutes } from "../../billing-credit-checkout";
import type { ApiTestUser } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { createRouteMocks } from "./route-test";

const checkoutSchema = object({
  customer: string(),
  invoice_creation: object({
    invoice_data: object({ metadata: record(string(), string()) }),
  }),
  line_items: array(object({ quantity: number() })),
});

export async function purchaseToolCredits(
  context: TestContext,
  actor: ApiTestUser,
  purchase: {
    readonly credits: number;
    readonly customerId: string;
    readonly invoiceId: string;
    readonly onExternalStateReady?: (restore: () => void) => void;
  },
): Promise<void> {
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureStripeBillingEnv();
  mockEnv("OKOU_PRICE_CUSTOM_CREDIT_UNIT", "price_public_tool_credit_unit");
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:admin",
  );
  let observed: zInfer<typeof checkoutSchema> | undefined;
  const url = `https://checkout.stripe.test/${randomUUID()}`;
  const session = { id: `cs_${randomUUID()}`, url };
  const acceptCheckout = (input: unknown) => {
    const parsed = checkoutSchema.parse(input);
    if (observed && JSON.stringify(parsed) !== JSON.stringify(observed)) {
      throw new Error("Unexpected checkout while draining the credit purchase");
    }
    observed = parsed;
    return Promise.resolve(session);
  };
  const restoreCheckout = () => {
    context.mocks.stripe.checkout.sessions.create.mockReset();
    context.mocks.stripe.checkout.sessions.create.mockImplementation(
      acceptCheckout,
    );
  };
  context.mocks.stripe.checkout.sessions.create.mockImplementationOnce(
    acceptCheckout,
  );
  purchase.onExternalStateReady?.(restoreCheckout);
  const origin = new URL(env("APP_URL")).origin;
  const checkout = await accept(
    setupApp({ context, routes: billingCreditCheckoutRoutes })(
      billingCreditCheckoutContract,
    ).create({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        credits: purchase.credits,
        successUrl: `${origin}/billing`,
        cancelUrl: `${origin}/billing`,
      },
    }),
    [200],
  );
  expect(checkout.body).toStrictEqual({ url });
  if (!observed) {
    throw new Error("Expected Stripe to receive the credit checkout");
  }
  expect(observed.customer).toBe(purchase.customerId);
  expect(observed.line_items).toMatchObject([
    { quantity: purchase.credits / 1000 },
  ]);
  const invoicePaid = {
    id: `evt_${randomUUID()}`,
    type: "invoice.paid",
    created: Math.floor(now() / 1000),
    data: {
      object: {
        id: purchase.invoiceId,
        customer: observed.customer,
        subtotal: purchase.credits / 10,
        amount_paid: purchase.credits / 10,
        metadata: observed.invoice_creation.invoice_data.metadata,
        parent: null,
        lines: { has_more: false, data: [] },
      },
    },
  };
  purchase.onExternalStateReady?.(() => {
    restoreCheckout();
    context.mocks.stripe.webhooks.constructEventAsync.mockReset();
    context.mocks.stripe.webhooks.constructEventAsync.mockImplementation(
      (payload) => {
        if (String(payload) !== JSON.stringify(invoicePaid)) {
          throw new Error(
            "Unexpected Stripe webhook while draining the credit purchase",
          );
        }
        return invoicePaid;
      },
    );
  });
  await webhooks.postStripeEvent(invoicePaid, [200]);
  await flushWaitUntilForTest();
}
