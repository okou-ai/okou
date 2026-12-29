import { randomUUID } from "node:crypto";
import { billingCreditCheckoutContract } from "@okouai/api-contracts/contracts/billing";
import { http, HttpResponse } from "msw";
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
import { createAppWithRoutes } from "../../../../app-factory-core";
import { env, mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { server } from "../../../../mocks/server";
import { mockStripeClient } from "../../../external/stripe-client";
import { billingCreditCheckoutRoutes } from "../../billing-credit-checkout";
import { webhooksStripeRoutes } from "../../webhooks-stripe";
import type { ApiTestUser } from "./api-bdd";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { createRouteMocks } from "./route-test";
import { useStripeHttp } from "./stripe-http";

const checkoutSchema = object({
  customer: string(),
  invoice_creation: object({
    invoice_data: object({ metadata: record(string(), string()) }),
  }),
  line_items: array(object({ quantity: number() })),
});

const SIGNED_WEBHOOK_SECRET = "whsec_signed_stripe_http";

function parseStripeCheckoutForm(
  body: URLSearchParams,
): zInfer<typeof checkoutSchema> {
  const invoiceMetadata: Record<string, string> = {};
  for (const [key, value] of body) {
    const name =
      /^invoice_creation\[invoice_data\]\[metadata\]\[([^\]]+)\]$/u.exec(
        key,
      )?.[1];
    if (name) {
      invoiceMetadata[name] = value;
    }
  }
  return checkoutSchema.parse({
    customer: body.get("customer"),
    invoice_creation: {
      invoice_data: { metadata: invoiceMetadata },
    },
    line_items: [{ quantity: Number(body.get("line_items[0][quantity]")) }],
  });
}

export async function purchaseToolCredits(
  context: TestContext,
  actor: ApiTestUser,
  purchase: {
    readonly credits: number;
    readonly customerId: string;
    readonly invoiceId: string;
    readonly stripeTransport?: "http";
    readonly onExternalStateReady?: (restore: () => void) => void;
  },
): Promise<void> {
  mockEnv("OKOU_PRICE_CUSTOM_CREDIT_UNIT", "price_public_tool_credit_unit");
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:admin",
  );
  let observed: zInfer<typeof checkoutSchema> | undefined;
  const url = `https://checkout.stripe.test/${randomUUID()}`;
  const session = { id: `cs_${randomUUID()}`, url };
  const recordCheckout = (parsed: zInfer<typeof checkoutSchema>) => {
    if (observed && JSON.stringify(parsed) !== JSON.stringify(observed)) {
      throw new Error("Unexpected checkout while draining the credit purchase");
    }
    observed = parsed;
    return session;
  };
  const stripeHttp =
    purchase.stripeTransport === "http"
      ? await useStripeHttp(context.signal)
      : undefined;
  const webhooks = stripeHttp ? undefined : createWebhookCallbackApi(context);
  let restoreCheckout: () => void;
  if (stripeHttp) {
    mockOptionalEnv("STRIPE_WEBHOOK_SECRET", SIGNED_WEBHOOK_SECRET);
    const handlers = [
      http.get(
        `https://api.stripe.com/v1/customers/${purchase.customerId}`,
        () => {
          return HttpResponse.json({
            id: purchase.customerId,
            metadata: { orgId: actor.orgId },
          });
        },
      ),
      http.post(
        "https://api.stripe.com/v1/checkout/sessions",
        async ({ request }) => {
          const parsed = parseStripeCheckoutForm(
            new URLSearchParams(await request.text()),
          );
          return HttpResponse.json(recordCheckout(parsed));
        },
      ),
    ];
    restoreCheckout = () => {
      mockStripeClient(stripeHttp);
      mockOptionalEnv("STRIPE_WEBHOOK_SECRET", SIGNED_WEBHOOK_SECRET);
      server.use(...handlers);
    };
    restoreCheckout();
  } else {
    webhooks?.configureStripeBillingEnv();
    const acceptCheckout = (input: unknown) => {
      return Promise.resolve(recordCheckout(checkoutSchema.parse(input)));
    };
    restoreCheckout = () => {
      context.mocks.stripe.checkout.sessions.create.mockReset();
      context.mocks.stripe.checkout.sessions.create.mockImplementation(
        acceptCheckout,
      );
    };
    context.mocks.stripe.checkout.sessions.create.mockImplementationOnce(
      acceptCheckout,
    );
  }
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
  if (stripeHttp) {
    const payload = JSON.stringify(invoicePaid);
    purchase.onExternalStateReady?.(restoreCheckout);
    const response = await createAppWithRoutes({
      signal: context.signal,
      routes: webhooksStripeRoutes,
    }).request("/api/webhooks/stripe", {
      method: "POST",
      headers: {
        "stripe-signature": stripeHttp.webhooks.generateTestHeaderString({
          payload,
          secret: SIGNED_WEBHOOK_SECRET,
        }),
      },
      body: payload,
    });
    context.signal.throwIfAborted();
    if (response.status !== 200) {
      throw new Error(
        `Expected Stripe webhook 200, got ${response.status}: ${await response.text()}`,
      );
    }
    return;
  }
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
  await webhooks?.postStripeEvent(invoicePaid, [200]);
}
