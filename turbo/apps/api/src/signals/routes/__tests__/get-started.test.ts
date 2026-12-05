import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { getStartedRoutes } from "../get-started";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [...getStartedRoutes, ...billingUsagePackCreditsRoutes],
});

function signIn(
  userId: string,
  orgId: string,
  role: "org:admin" | "org:member",
) {
  createRouteMocks(context).clerk.session(userId, orgId, role);
}

async function checkIn() {
  return (await accept(app(getStartedContract).checkin({ headers }), [202]))
    .body;
}

async function credits() {
  return (
    await accept(app(billingUsagePackCreditsContract).get({ headers }), [200])
  ).body;
}

test("get-started-003 shows a personal task bonus without a Usage Pack until it expires", async () => {
  mockEnv("ENV", "development");
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  mockNow(new Date("2026-09-15T06:30:00.000Z"));
  await postTaskInvoicePaid(context.signal, { userId, orgId });
  signIn(userId, orgId, "org:member");

  const fresh = await credits();
  expect(fresh).toMatchObject({
    hasUsagePack: false,
    purchasedCredits: 0,
    bonusCredits: 100,
    totalCredits: 100,
  });

  mockNow(new Date("2026-09-22T06:29:59.999Z"));
  const beforeExpiry = await credits();
  expect(beforeExpiry.bonusCredits).toBe(100);

  mockNow(new Date("2026-09-22T06:30:00.000Z"));
  const expired = await credits();
  expect(expired.bonusCredits).toBe(0);
  expect(expired.totalCredits).toBe(0);
  expect(expired.creditGrants).toStrictEqual([]);
});

test("get-started-001 records one check-in request across concurrent calls and workspaces while funding once via webhook replay", async () => {
  mockEnv("ENV", "development");
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  signIn(userId, orgId, "org:admin");
  mockNow(new Date("2026-09-15T23:59:59.000Z"));

  const receipts = await Promise.all([
    checkIn(),
    checkIn(),
    checkIn(),
    checkIn(),
    checkIn(),
  ]);
  const first = receipts[0];
  if (!first) {
    throw new Error("Expected a check-in receipt");
  }
  expect(first).toMatchObject({ status: "pending" });
  for (const other of receipts) {
    expect(other).toStrictEqual(first);
  }
  expect((await credits()).bonusCredits).toBe(0);

  const invoiceId = `in_task_${randomUUID()}`;
  const operationId = randomUUID();
  await postTaskInvoicePaid(context.signal, {
    userId,
    orgId,
    invoiceId,
    operationId,
  });
  await postTaskInvoicePaid(context.signal, {
    userId,
    orgId,
    invoiceId,
    operationId,
  });

  signIn(userId, orgId, "org:admin");
  const balance = await credits();
  expect(balance.bonusCredits).toBe(100);
  expect(balance.creditGrants).toHaveLength(1);
  expect(balance.creditGrants[0]).toMatchObject({
    grantType: "bonus",
    amount: 100,
    remaining: 100,
    expiresAt: "2026-09-22T23:59:59.000Z",
  });

  signIn(userId, `org_${randomUUID()}`, "org:admin");
  await expect(checkIn()).resolves.toStrictEqual(first);

  mockNow(new Date("2026-09-16T00:00:00Z"));
  const nextDay = await checkIn();
  expect(nextDay.requestId).not.toBe(first.requestId);
});

test("pf-368 hides the invite quest on Limited Free and restores it on a paid workspace", async () => {
  mockEnv("ENV", "development");
  const authApi = createAuthOrgBddApi(context);
  const runsApi = createRunsApi(context);
  const owner = authApi.user();
  authApi.acceptStorageWrites();
  authApi.mockClerkOrg(owner);
  await authApi.bootstrapLimitedFreeOnboarding(owner);

  const freeStatus = await accept(
    app(getStartedContract).status({ headers: authApi.authenticate(owner) }),
    [200],
  );
  const freeKeys = freeStatus.body.quests.map((quest) => {
    return quest.key;
  });
  expect(freeKeys).toContain("checkin");
  expect(freeKeys).not.toContain("invite");

  await runsApi.grantProEntitlement(owner);
  const paidStatus = await accept(
    app(getStartedContract).status({ headers: authApi.authenticate(owner) }),
    [200],
  );
  const paidKeys = paidStatus.body.quests.map((quest) => {
    return quest.key;
  });
  expect(paidKeys).toContain("checkin");
  expect(paidKeys).toContain("invite");
});
