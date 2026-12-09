import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { getStartedRoutes } from "../get-started";
import { createRouteMocks } from "./helpers/route-test";
import { taskProgress } from "./helpers/get-started-progress";
import {
  createInvoiceGrantFixture,
  grantInvoice,
  singleCreditPrice,
} from "./helpers/stripe-invoice-grants";
const context = testContext();
const { workspace, deliver } = createInvoiceGrantFixture(context);
function product() {
  const id = "prod_catalog_" + randomUUID().replaceAll("-", "");
  mockEnv("OKOU_REWARD_CATALOG_PRODUCT_ID", id);
  const value = {
    id,
    name: "Reward catalog v1",
    metadata: {
      okou_reward_catalog: "1",
      catalog_version: "v1",
      validity_days: "7",
      connector_credits: "111",
      slack_credits: "222",
      imessage_credits: "333",
      workflow_credits: "444",
      invite_credits: "555",
      checkin_credits: "137",
    },
  };
  context.mocks.stripe.products.retrieve.mockResolvedValue(value);
  return value;
}
test("shows cached Stripe reward amounts before any invoice exists, including daily check-in", async () => {
  const w = await workspace();
  const p = product();
  await expect(
    taskProgress(context, w.admin, "checkin"),
  ).resolves.toMatchObject({ rewardAmount: 137, offeredCount: 0 });
  await expect(
    taskProgress(context, w.admin, "workflow"),
  ).resolves.toMatchObject({ rewardAmount: 444, offeredCount: 0 });
  expect(
    context.mocks.stripe.products.retrieve.mock.calls.filter(([id]) => {
      return id === p.id;
    }),
  ).toHaveLength(1);
});
test("honors an existing advertised invoice and returns to catalog terms after withdrawal", async () => {
  const w = await workspace();
  product();
  const draft = {
    ...grantInvoice(w.customer, singleCreditPrice, 321, {
      type: "credit_purchase",
      orgId: w.orgId,
      userId: w.admin.userId,
      taskKey: "workflow",
      taskInstance: "existing-promise",
    }),
    status: "draft",
  };
  await deliver("invoice.created", draft);
  await expect(
    taskProgress(context, w.admin, "workflow"),
  ).resolves.toMatchObject({ rewardAmount: 321, offeredCount: 1 });
  await deliver("invoice.deleted", draft);
  await expect(
    taskProgress(context, w.admin, "workflow"),
  ).resolves.toMatchObject({ rewardAmount: 444, offeredCount: 0 });
});
test("does not advertise a fabricated reward when the configured Stripe catalog is invalid", async () => {
  const w = await workspace();
  const p = product();
  context.mocks.stripe.products.retrieve.mockResolvedValue({
    ...p,
    metadata: { ...p.metadata, checkin_credits: "not-a-number" },
  });
  createRouteMocks(context).clerk.session(
    w.admin.userId,
    w.admin.orgId,
    w.admin.orgRole,
  );
  const response = await setupApp({ context, routes: getStartedRoutes })(
    getStartedContract,
  ).status({ headers: { authorization: "Bearer clerk-session" } });
  expect(response.status).toBe(503);
});
