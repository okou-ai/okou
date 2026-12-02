import { expect, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { setupRawAppRequest } from "../../../__tests__/test-helpers";
import { billingCheckoutRoutes } from "../billing-checkout";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

test.each([
  ["/api/billing/checkout", { tier: "pro" }],
  ["/api/billing/checkout", { tier: "team", previewToken: "old-preview" }],
  ["/api/billing/checkout/confirm", { previewToken: "old-preview" }],
])(
  "retired %s cannot create or pay a legacy subscription",
  async (path, body) => {
    mocks.clerk.session("retirement-admin", "retirement-org", "org:admin");
    const request = setupRawAppRequest({
      context,
      routes: billingCheckoutRoutes,
    });
    const result = await request(path, {
      method: "POST",
      headers: {
        authorization: "Bearer clerk-session",
        "content-type": "application/json",
      },
      body: JSON.stringify({
        ...body,
        successUrl: "http://localhost:3002/",
        cancelUrl: "http://localhost:3002/",
      }),
    });
    expect(result.status).toBe(404);
    expect(
      context.mocks.stripe.checkout.sessions.create,
    ).not.toHaveBeenCalled();
    expect(context.mocks.stripe.subscriptions.create).not.toHaveBeenCalled();
    expect(context.mocks.stripe.invoices.pay).not.toHaveBeenCalled();
  },
);
