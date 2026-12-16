import { randomUUID } from "node:crypto";
import { createAppWithRoutes } from "../../../../app-factory-core";
import { mockOptionalEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { webhooksStripeRoutes } from "../../webhooks-stripe";
import { useStripeHttp } from "./stripe-http";

export async function deliverSignedStripeEvent(
  signal: AbortSignal,
  event: Readonly<Record<string, unknown>>,
  expectedStatus = 200,
) {
  const stripe = await useStripeHttp(signal);
  const secret = "whsec_signed_stripe_http";
  mockOptionalEnv("STRIPE_WEBHOOK_SECRET", secret);
  const payload = JSON.stringify({
    id: `evt_${randomUUID()}`,
    created: Math.floor(now() / 1000),
    ...event,
  });
  const response = await createAppWithRoutes({
    signal,
    routes: webhooksStripeRoutes,
  }).request("/api/webhooks/stripe", {
    method: "POST",
    headers: {
      "stripe-signature": stripe.webhooks.generateTestHeaderString({
        payload,
        secret,
      }),
    },
    body: payload,
  });
  signal.throwIfAborted();
  if (response.status !== expectedStatus) {
    throw new Error(
      `Expected Stripe webhook ${expectedStatus}, got ${response.status}: ${await response.text()}`,
    );
  }
  return response;
}
