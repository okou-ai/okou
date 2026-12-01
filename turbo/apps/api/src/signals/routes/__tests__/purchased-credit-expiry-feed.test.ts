import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { getStartedRoutes } from "../get-started";
import { marketingCheckinCampaign } from "./helpers/marketing-reward-consumer";
import { cronCleanupSuggestionsContract } from "@okouai/api-contracts/contracts/cron";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { cronCleanupSuggestionsRoutes } from "../cron-cleanup-suggestions";
import { feedRoutes } from "../feed";
import { createBddApi } from "./helpers/api-bdd";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { chargePublicDataUsage } from "./helpers/public-data-charge";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const app = setupApp({
  context,
  routes: [
    ...feedRoutes,
    ...cronCleanupSuggestionsRoutes,
    ...billingUsagePackCreditsRoutes,
  ],
});
const feed = app(feedContract);
const optIn = { creditExpiry: "1" } as const;
const day = 86_400_000;
const purchaseTime = Date.parse("2030-01-01T13:42:00Z");
const deadline = purchaseTime + 30 * day;
type Owner = { userId: string; orgId: string };

function headers(owner: Owner) {
  createRouteMocks(context).clerk.session(
    owner.userId,
    owner.orgId,
    "org:member",
  );
  return { authorization: "Bearer clerk-session" };
}

async function cards(owner: Owner) {
  return (
    (
      await accept(
        feed.list({
          headers: headers(owner),
          query: { ...optIn, type: "event" },
        }),
        [200],
      )
    ).body.creditExpiryReminders?.map(({ item }) => {
      return item;
    }) ?? []
  );
}

async function deliver() {
  await accept(
    app(cronCleanupSuggestionsContract).creditExpiry({
      headers: { authorization: "Bearer expiry-test" },
    }),
    [200],
  );
}

async function purchase() {
  mockEnv("ENV", "development");
  mockEnv("CRON_SECRET", "expiry-test");
  mockNow(purchaseTime);
  const owner = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  const peer = { orgId: owner.orgId, userId: `user_${randomUUID()}` };
  await purchaseUsagePacks(context, owner, [
    { userId: owner.userId, usd: 20 },
    { userId: peer.userId, usd: 50 },
  ]);
  return { owner, peer };
}

test("delivers each stage once to the credit owner and counts only supported, unread cards", async () => {
  const { owner, peer } = await purchase();
  await updateFeatureSwitchesForUser(context, peer, {
    [FeatureSwitchKey.PurchasedCreditExpiryReminders]: false,
  });
  mockNow(deadline - 7 * day - 1);
  await deliver();
  await expect(cards(owner)).resolves.toStrictEqual([]);

  mockNow(deadline - 7 * day);
  await Promise.all([deliver(), deliver()]);
  const [week] = await cards(owner);
  if (!week) {
    throw new Error("Expected a seven-day reminder");
  }
  expect(week).toMatchObject({
    content: {
      eventType: "purchased-credit-expiry",
      daysBeforeExpiry: 7,
      remainingCredits: 20_000,
    },
  });
  expect(Date.parse(week.content.creditExpiresAt)).toBe(deadline);
  await expect(cards(owner)).resolves.toHaveLength(1);
  await expect(cards(peer)).resolves.toStrictEqual([]);
  const otherWorkspace = { ...owner, orgId: `org_${randomUUID()}` };
  await expect(cards(otherWorkspace)).resolves.toStrictEqual([]);
  await updateFeatureSwitchesForUser(context, peer, {
    [FeatureSwitchKey.PurchasedCreditExpiryReminders]: true,
  });
  await expect(cards(peer)).resolves.toStrictEqual([]);
  await deliver();
  await expect(cards(peer)).resolves.toMatchObject([
    { content: { remainingCredits: 50_000 } },
  ]);
  const session = headers(owner);
  const legacyPage = (
    await accept(feed.list({ headers: session, query: {} }), [200])
  ).body;
  expect(legacyPage.items).toStrictEqual([]);
  expect(legacyPage).not.toHaveProperty("creditExpiryReminders");
  const legacySummary = (
    await accept(feed.summary({ headers: session }), [200])
  ).body;
  expect(legacySummary).toStrictEqual({
    unreadCount: 0,
    hasUnread: false,
    firstItem: null,
  });
  const summary = async () => {
    return (
      await accept(
        feed.summary({ headers: headers(owner), query: optIn }),
        [200],
      )
    ).body;
  };
  await expect(summary()).resolves.toMatchObject({
    unreadCount: 1,
    firstCreditExpiryReminder: { id: week.id },
  });
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.PurchasedCreditExpiryReminders]: false,
  });
  await expect(cards(owner)).resolves.toStrictEqual([]);
  await expect(summary()).resolves.toStrictEqual({
    unreadCount: 0,
    hasUnread: false,
    firstItem: null,
  });
  await deleteFeatureSwitchesForUser(context, owner);
  await expect(cards(owner)).resolves.toStrictEqual([week]);
  await expect(summary()).resolves.toMatchObject({
    unreadCount: 1,
    firstCreditExpiryReminder: { id: week.id },
  });
  await accept(
    feed.markRead({ headers: session, params: { id: week.id } }),
    [200],
  );
  await deliver();
  await expect(summary()).resolves.toMatchObject({
    unreadCount: 0,
    firstCreditExpiryReminder: { id: week.id },
  });
  await accept(
    feed.dismiss({ headers: session, params: { id: week.id } }),
    [204],
  );
  await deliver();
  await expect(cards(owner)).resolves.toStrictEqual([]);

  mockNow(deadline - day);
  await deliver();
  await expect(cards(peer)).resolves.toMatchObject([
    { content: { daysBeforeExpiry: 1, remainingCredits: 50_000 } },
  ]);
  const lastDay = await cards(owner);
  expect(lastDay).toMatchObject([
    { content: { daysBeforeExpiry: 1, remainingCredits: 20_000 } },
  ]);
  expect(lastDay[0]?.id).not.toBe(week.id);
  await expect(summary()).resolves.toMatchObject({ unreadCount: 1 });
  mockNow(deadline);
  await expect(cards(owner)).resolves.toStrictEqual([]);
  await expect(summary()).resolves.toMatchObject({
    unreadCount: 0,
    firstItem: null,
  });
});

test("uses the unspent purchased balance and skips disabled sources even when the week was missed", async () => {
  const { owner, peer } = await purchase();
  await accept(
    feed.updateSources({
      headers: headers(peer),
      body: { systemUpdates: false },
    }),
    [200],
  );
  mockNow(deadline - day + 1);
  await deliver();
  await expect(cards(peer)).resolves.toStrictEqual([]);
  await expect(cards(owner)).resolves.toMatchObject([
    { content: { daysBeforeExpiry: 1, remainingCredits: 20_000 } },
  ]);
  const spender = createBddApi(context).user(owner);
  await chargePublicDataUsage(context, spender, 4000);
  const balance = (
    await accept(
      app(billingUsagePackCreditsContract).get({ headers: headers(owner) }),
      [200],
    )
  ).body;
  expect(balance.purchasedCredits).toBeGreaterThan(0);
  expect(balance.purchasedCredits).toBeLessThan(20_000);
  await expect(cards(owner)).resolves.toMatchObject([
    { content: { remainingCredits: balance.purchasedCredits } },
  ]);
  await chargePublicDataUsage(context, spender, balance.totalCredits);
  await expect(cards(owner)).resolves.toStrictEqual([]);
  await deliver();
  await expect(cards(owner)).resolves.toStrictEqual([]);
});

test("skips a member whose only expiring balance is a check-in bonus", async () => {
  mockEnv("ENV", "development");
  mockEnv("CRON_SECRET", "expiry-test");
  mockNow(purchaseTime);
  const owner = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  marketingCheckinCampaign(context);
  await accept(
    setupApp({ context, routes: getStartedRoutes })(getStartedContract).checkin(
      { headers: headers(owner) },
    ),
    [200],
  );
  for (const at of [purchaseTime, purchaseTime + 6 * day]) {
    mockNow(at);
    const balance = (
      await accept(
        app(billingUsagePackCreditsContract).get({ headers: headers(owner) }),
        [200],
      )
    ).body;
    expect(balance.bonusCredits).toBeGreaterThan(0);
    expect(balance.purchasedCredits).toBe(0);
    await deliver();
    await expect(cards(owner)).resolves.toStrictEqual([]);
  }
});
