import {
  billingStatusContract,
  billingUsagePackCreditsContract,
} from "@okouai/api-contracts/contracts/billing";
import { billingStatusRoutes } from "../billing-status";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { randomUUID } from "node:crypto";
import { beforeEach, expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";

import { getStartedRoutes } from "../get-started";

import { createBddApi } from "./helpers/api-bdd";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const client = () => {
  return setupApp({ context, routes: getStartedRoutes })(getStartedContract);
};

function signedInSession(
  userId = `user_${randomUUID()}`,
  orgId = `org_${randomUUID()}`,
  orgRole: "org:admin" | "org:member" = "org:admin",
) {
  const actor = { userId, orgId, orgRole };
  mocks.clerk.session(userId, orgId, orgRole);
  return actor;
}

beforeEach(() => {
  signedInSession(`user_${randomUUID()}`, `org_${randomUUID()}`);
});

test("keeps completion separate from a paid invoice and is idempotent across webhook replays", async () => {
  const actor = signedInSession();
  mockNow(new Date("2026-12-03T12:00:00Z"));
  const { body: completion } = await accept(
    client().checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  expect(completion.checkin?.checkedInToday).toBeTruthy();
  const status = async () => {
    return (await accept(client().status({ headers }), [200])).body;
  };
  expect(
    (await status()).quests.find((q) => {
      return q.key === "checkin";
    }),
  ).toMatchObject({ completedCount: 1, claimedCount: 0, earnedCredits: 0 });
  const invoice = {
    ...actor,
    operationId: randomUUID(),
    invoiceId: "in_" + randomUUID(),
  };
  await postTaskInvoicePaid(context.signal, invoice);
  await postTaskInvoicePaid(context.signal, invoice);
  const funded = await status();
  expect(
    funded.quests.find((q) => {
      return q.key === "checkin";
    }),
  ).toMatchObject({
    completedCount: 1,
    claimedCount: 1,
    earnedCredits: 100,
  });
  expect(funded.recentGrants).toHaveLength(1);
  expect(funded.recentGrants[0]).toMatchObject({
    questKey: "checkin",
    rewardTarget: "user",
    expiresAt: "2026-12-10T12:00:00.000Z",
  });
});

test("credits the Slack workspace once across webhook replays and a second team, and keeps its receipt workspace-scoped", async () => {
  const installer = signedInSession();
  const invoice = {
    ...installer,
    target: "org" as const,
    credits: 2000,
    rewardKey: "slack:T_" + randomUUID(),
    invoiceId: "in_" + randomUUID(),
    operationId: randomUUID(),
    sourceEventId: randomUUID(),
  };
  await postTaskInvoicePaid(context.signal, invoice);
  await postTaskInvoicePaid(context.signal, invoice);
  await postTaskInvoicePaid(context.signal, {
    ...invoice,
    rewardKey: "slack:T_" + randomUUID(),
    invoiceId: "in_" + randomUUID(),
    operationId: randomUUID(),
    sourceEventId: randomUUID(),
  });
  signedInSession("user_" + randomUUID(), installer.orgId);
  const funded = (await accept(client().status({ headers }), [200])).body;
  expect(funded.recentGrants).toHaveLength(1);
  expect(funded.recentGrants[0]).toMatchObject({
    questKey: "slack",
    rewardTarget: "org",
    rewardAmount: 2000,
  });
  expect(
    (
      await accept(
        setupApp({ context, routes: billingStatusRoutes })(
          billingStatusContract,
        ).get({ headers }),
        [200],
      )
    ).body.credits,
  ).toBe(2000);
  signedInSession(installer.userId, installer.orgId);
  expect(
    (
      await accept(
        setupApp({ context, routes: billingUsagePackCreditsRoutes })(
          billingUsagePackCreditsContract,
        ).get({ headers }),
        [200],
      )
    ).body.bonusCredits,
  ).toBe(0);
  signedInSession(installer.userId, "org_" + randomUUID());
  expect(
    (await accept(client().status({ headers }), [200])).body.recentGrants,
  ).toHaveLength(0);
});

test("omits the invite quest on limited-free workspaces and includes it on paid plans", async () => {
  const bdd = createBddApi(context);
  const orgId = `org_${randomUUID()}`;
  const actor = bdd.user({ orgId });
  await bdd.completeOnboarding(actor);
  signedInSession(actor.userId, orgId, "org:admin");

  const freeStatus = await accept(client().status({ headers }), [200]);
  expect(
    freeStatus.body.quests.map((quest) => {
      return quest.key;
    }),
  ).not.toContain("invite");

  await publicPlanLifecycle(context, actor).update("active");
  signedInSession(actor.userId, orgId, "org:admin");

  const paidStatus = await accept(client().status({ headers }), [200]);
  expect(
    paidStatus.body.quests.map((quest) => {
      return quest.key;
    }),
  ).toContain("invite");
});
