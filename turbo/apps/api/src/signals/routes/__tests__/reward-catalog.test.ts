import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { useStripeHttp } from "./helpers/stripe-http";
import { expect, test } from "vitest";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { getStartedRoutes } from "../get-started";
import { createRouteMocks } from "./helpers/route-test";
import { taskProgress } from "./helpers/get-started-progress";
import { createInvoiceGrantFixture } from "./helpers/stripe-invoice-grants";
const context = testContext();
const { runs, workspace } = createInvoiceGrantFixture(context);
function product() {
  const id = "prod_catalog_" + randomUUID().replaceAll("-", "");
  mockEnv("OKOU_REWARD_CATALOG_PRODUCT_ID", id);
  return {
    id,
    name: "Reward catalog v1",
    metadata: {
      okou_reward_catalog: "1",
      catalog_version: "v1",
      validity_days: "7",
      task_limits: JSON.stringify({
        connector: 3,
        invite: 8,
        slack: 1,
        workflow: 1,
        imessage: 1,
      }),
      connector_credits: "111",
      slack_credits: "222",
      imessage_credits: "333",
      workflow_credits: "444",
      invite_credits: "555",
      checkin_credits: "137",
    },
  };
}
function serveProduct(p: { id: string; metadata: object }) {
  const requests: string[] = [];
  server.use(
    http.get(`https://api.stripe.com/v1/products/${p.id}`, ({ request }) => {
      requests.push(request.url);
      return HttpResponse.json(p);
    }),
  );
  return requests;
}

test("shows cached Stripe reward amounts before any invoice exists, including daily check-in", async () => {
  const w = await workspace();
  await runs.grantProEntitlement(w.admin, { stripeTransport: "http" });
  const requests = serveProduct(product());
  await expect(
    taskProgress(context, w.admin, "checkin"),
  ).resolves.toMatchObject({ rewardAmount: 137, limit: null });
  await expect(
    taskProgress(context, w.admin, "workflow"),
  ).resolves.toMatchObject({ rewardAmount: 444 });
  await expect(
    taskProgress(context, w.admin, "connector"),
  ).resolves.toMatchObject({ limit: 3, canEarnMore: true });
  await expect(taskProgress(context, w.admin, "invite")).resolves.toMatchObject(
    { limit: 8 },
  );
  expect(requests).toHaveLength(1);
});
test.each([
  ["missing", {}],
  ["invalid", { checkin_credits: "not-a-number" }],
  ["legacy", { task_limits: undefined }],
  ["malformed", { task_limits: "{" }],
  ["incomplete", { task_limits: '{"connector":2}' }],
  [
    "zero",
    {
      task_limits: JSON.stringify({
        connector: 0,
        invite: 8,
        slack: 1,
        workflow: 1,
        imessage: 1,
      }),
    },
  ],
] as const)(
  "returns provider unavailable when the reward catalog is %s",
  async (configuration, overrides) => {
    const w = await workspace();
    await useStripeHttp(context.signal);
    const p = product();
    let requests: string[] = [];
    if (configuration === "missing") {
      mockEnv("OKOU_REWARD_CATALOG_PRODUCT_ID", undefined);
    } else {
      requests = serveProduct({
        ...p,
        metadata: { ...p.metadata, ...overrides },
      });
    }
    createRouteMocks(context).clerk.session(
      w.admin.userId,
      w.admin.orgId,
      w.admin.orgRole,
    );
    const response = await setupApp({ context, routes: getStartedRoutes })(
      getStartedContract,
    ).status({ headers: { authorization: "Bearer clerk-session" } });
    expect(response.status).toBe(503);
    expect(requests).toHaveLength(configuration === "missing" ? 0 : 1);
  },
);
