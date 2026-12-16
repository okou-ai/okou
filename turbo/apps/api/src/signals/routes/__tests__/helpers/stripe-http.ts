import { vi } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../../../mocks/server";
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
  server.use(
    http.get("https://api.stripe.com/v1/customers/search", () => {
      return HttpResponse.json({ data: [], has_more: false });
    }),
  );
  return stripe;
}
