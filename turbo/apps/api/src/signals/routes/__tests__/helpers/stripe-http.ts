import { vi } from "vitest";
import { mockStripeClient } from "../../../external/stripe-client";

export async function useStripeHttp(signal: AbortSignal) {
  const { default: Stripe } =
    await vi.importActual<typeof import("stripe")>("stripe");
  signal.throwIfAborted();
  const stripe = new Stripe("sk_test_billing_http", {
    httpClient: Stripe.createFetchHttpClient(),
    maxNetworkRetries: 0,
  });
  mockStripeClient(stripe);
  return stripe;
}
