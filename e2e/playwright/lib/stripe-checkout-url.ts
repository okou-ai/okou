import { RunnerApiError } from "./api-response";

// The hosted path prefix belongs to Stripe. Bind to one test Session in
// the path, never to a value in a query parameter or the secret fragment.
export function stripeTestSessionId(value: string, expected?: string): string {
  const url = URL.parse(value);
  if (
    url?.origin !== "https://checkout.stripe.com" ||
    url.username ||
    url.password
  ) {
    throw new RunnerApiError(
      "Expected the original hosted Stripe test Checkout session",
    );
  }
  const parts = url.pathname.split("/").filter(Boolean);
  const sessions = parts.filter((part) => part.startsWith("cs_"));
  const [id] = sessions;
  if (
    sessions.length !== 1 ||
    !/^cs_test_[a-zA-Z0-9_-]+$/u.test(id) ||
    parts.at(-1) !== id ||
    (expected !== undefined && id !== expected)
  ) {
    // Report only structure. Neither a Checkout URL nor its ID is safe to log.
    throw new RunnerApiError(
      `Expected the original hosted Stripe test Checkout session (path segments=${parts.length}, session segments=${sessions.length}, test prefix=${url.pathname.includes("cs_test_")})`,
    );
  }
  return id;
}
