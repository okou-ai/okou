import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { getStartedRoutes } from "../get-started";
import { marketingCheckinCampaign } from "./helpers/marketing-reward-consumer";
import { cronCleanupSuggestionsContract } from "@okouai/api-contracts/contracts/cron";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { cronCleanupSuggestionsRoutes } from "../cron-cleanup-suggestions";
import { feedRoutes } from "../feed";
import { createBddApi } from "./helpers/api-bdd";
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

async function purchase(includePeer = true) {
  mockEnv("ENV", "development");
  mockEnv("CRON_SECRET", "expiry-test");
  mockNow(purchaseTime);
  const owner = {
    orgId: `org_${randomUUID()}`,
    userId: `user_${randomUUID()}`,
  };
  const peer = { orgId: owner.orgId, userId: `user_${randomUUID()}` };
  const buyer = { userId: owner.userId, usd: 20 as const };
  const buyers = includePeer
    ? [buyer, { userId: peer.userId, usd: 50 as const }]
    : [buyer];
  await purchaseUsagePacks(context, owner, buyers);
  return { owner, peer };
}

test("pf-309 opens the seven-day delivery window once for each credit owner", async () => {
  const { owner, peer } = await purchase();
  mockNow(deadline - 7 * day - 1);
  await deliver();
  await expect(cards(owner)).resolves.toStrictEqual([]);

  mockNow(deadline - 7 * day);
  await Promise.all([deliver(), deliver()]);
  for (const [buyer, remainingCredits] of [
    [owner, 20_000],
    [peer, 50_000],
  ] as const) {
    const visible = await cards(buyer);
    expect(visible).toMatchObject([
      {
        content: {
          eventType: "purchased-credit-expiry",
          daysBeforeExpiry: 7,
          remainingCredits,
        },
      },
    ]);
    expect(Date.parse(visible[0]?.content.creditExpiresAt ?? "")).toBe(
      deadline,
    );
  }
  const otherWorkspace = { ...owner, orgId: `org_${randomUUID()}` };
  await expect(cards(otherWorkspace)).resolves.toStrictEqual([]);
});

test("pf-309 counts only supported unread reminders and keeps changes scoped to the credit owner", async () => {
  const { owner, peer } = await purchase(false);
  const summary = () => {
    return accept(
      feed.summary({ headers: headers(owner), query: optIn }),
      [200],
    );
  };
  mockNow(deadline - 7 * day);
  await deliver();
  const [week] = await cards(owner);
  if (!week) {
    throw new Error("Expected the purchased credit reminder");
  }
  const params = { id: week.id };
  const ownerSession = headers(owner);
  const [legacyPage, legacySummary] = await Promise.all([
    accept(feed.list({ headers: ownerSession, query: {} }), [200]),
    accept(feed.summary({ headers: ownerSession }), [200]),
  ]);
  expect(legacyPage.body.items).toStrictEqual([]);
  expect(legacyPage.body).not.toHaveProperty("creditExpiryReminders");
  expect(legacySummary.body).toStrictEqual({
    unreadCount: 0,
    hasUnread: false,
    firstItem: null,
  });
  const peerSession = headers(peer);
  await Promise.all([
    accept(feed.markRead({ headers: peerSession, params }), [404]),
    accept(feed.dismiss({ headers: peerSession, params }), [404]),
  ]);
  await expect(summary()).resolves.toMatchObject({
    body: { unreadCount: 1, firstCreditExpiryReminder: params },
  });
  await accept(feed.markRead({ headers: headers(owner), params }), [200]);
  await expect(summary()).resolves.toMatchObject({
    body: { unreadCount: 0, firstCreditExpiryReminder: params },
  });
});

test("pf-309 delivers the final stage once after the owner closes the week reminder", async () => {
  const { owner } = await purchase(false);
  mockNow(deadline - 7 * day);
  await deliver();
  const [week] = await cards(owner);
  if (!week) {
    throw new Error("Expected the dismissed reminder to exist");
  }
  await accept(
    feed.dismiss({ headers: headers(owner), params: { id: week.id } }),
    [204],
  );
  await deliver();
  await expect(cards(owner)).resolves.toStrictEqual([]);

  mockNow(deadline - day);
  await Promise.all([deliver(), deliver()]);
  const lastDay = await cards(owner);
  expect(lastDay).toMatchObject([
    { content: { daysBeforeExpiry: 1, remainingCredits: 20_000 } },
  ]);
  expect(lastDay[0]?.id).not.toBe(week.id);
  await expect(
    accept(feed.summary({ headers: headers(owner), query: optIn }), [200]),
  ).resolves.toMatchObject({ body: { unreadCount: 1 } });
  mockNow(deadline);
  await expect(cards(owner)).resolves.toStrictEqual([]);
  await expect(
    accept(feed.summary({ headers: headers(owner), query: optIn }), [200]),
  ).resolves.toMatchObject({ body: { unreadCount: 0, firstItem: null } });
});

function setReminders(buyer: Owner, enabled: boolean) {
  return accept(
    feed.updateSources({
      headers: headers(buyer),
      body: { systemUpdates: enabled },
    }),
    [200],
  );
}

function creditBalance(buyer: Owner) {
  return accept(
    app(billingUsagePackCreditsContract).get({ headers: headers(buyer) }),
    [200],
  );
}

test(
  "pf-310 updates a late expiry card to the unspent credits and skips the disabled source",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, peer } = await purchase();
    await setReminders(peer, false);
    mockNow(deadline - day + 1);
    await deliver();
    await expect(cards(peer)).resolves.toStrictEqual([]);
    const initial = await cards(owner);
    expect(initial).toMatchObject([
      { content: { daysBeforeExpiry: 1, remainingCredits: 20_000 } },
    ]);

    await chargePublicDataUsage(
      context,
      createBddApi(context).user(owner),
      4000,
    );
    const { body: balance } = await creditBalance(owner);
    expect(balance.purchasedCredits).toBeGreaterThan(0);
    expect(balance.purchasedCredits).toBeLessThan(20_000);
    await expect(cards(owner)).resolves.toMatchObject([
      {
        id: initial[0]?.id,
        content: {
          daysBeforeExpiry: 1,
          remainingCredits: balance.purchasedCredits,
        },
      },
    ]);
  },
);

test(
  "pf-310 clears a reminder when the buyer spends the full balance and only redelivers to the opted-in peer",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, peer } = await purchase();
    await setReminders(peer, false);
    mockNow(deadline - day + 1);
    await deliver();
    await expect(cards(owner)).resolves.toHaveLength(1);
    await expect(cards(peer)).resolves.toStrictEqual([]);
    const { body: before } = await creditBalance(owner);
    expect(before.totalCredits).toBeGreaterThan(0);
    await chargePublicDataUsage(
      context,
      createBddApi(context).user(owner),
      before.totalCredits,
    );
    const { body: after } = await creditBalance(owner);
    expect(after.purchasedCredits).toBe(0);
    await expect(cards(owner)).resolves.toStrictEqual([]);
    await setReminders(peer, true);
    await deliver();
    await expect(cards(owner)).resolves.toStrictEqual([]);
    await expect(cards(peer)).resolves.toMatchObject([
      { content: { daysBeforeExpiry: 1, remainingCredits: 50_000 } },
    ]);
  },
);

test("pf-311 skips a member whose only expiring balance is a check-in bonus", async () => {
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
    const [reminders, summary] = await Promise.all([
      cards(owner),
      accept(feed.summary({ headers: headers(owner), query: optIn }), [200]),
    ]);
    expect(reminders).toStrictEqual([]);
    expect(summary.body).toStrictEqual({
      unreadCount: 0,
      hasUnread: false,
      firstItem: null,
    });
  }
});
