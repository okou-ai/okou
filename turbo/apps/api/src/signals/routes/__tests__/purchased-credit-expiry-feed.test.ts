import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";
import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";

import { cronCleanupSuggestionsContract } from "@okouai/api-contracts/contracts/cron";
import {
  feedContract,
  isPurchasedCreditExpiryEvent,
} from "@okouai/api-contracts/contracts/feed";
import { expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import androidCompatibility from "../../../lib/android-client-compatibility.json";
import webCompatibility from "../../../lib/web-client-compatibility.json";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { cronCleanupSuggestionsRoutes } from "../cron-cleanup-suggestions";
import { feedRoutes } from "../feed";
import { createBddApi } from "./helpers/api-bdd";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { chargePublicDataUsage } from "./helpers/public-data-charge";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { createRouteMocks } from "./helpers/route-test";
import { buildSuggestion } from "./helpers/suggestion";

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
const android = {
  "x-client-type": "Android",
  "x-client-version": androidCompatibility.minimumSupportedVersion,
} as const;
const web = {
  "x-client-type": "App",
  "x-client-version": webCompatibility.minimumSupportedVersion,
} as const;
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
  const { body } = await accept(
    feed.list({
      headers: headers(owner),
      extraHeaders: android,
      query: { type: "event" },
    }),
    [200],
  );
  return body.items.filter(isPurchasedCreditExpiryEvent);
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

test("pf-309 keeps the first card and unread badge consistent across installed readers", async () => {
  const { owner } = await purchase(false);
  mockNow(deadline - 7 * day);
  await deliver();
  const session = headers(owner);
  async function read(
    extraHeaders: Record<string, string>,
    query: { creditExpiry?: "1" },
  ) {
    const request = { headers: session, extraHeaders, query };
    const [page, summary] = await Promise.all([
      accept(feed.list(request), [200]),
      accept(feed.summary(request), [200]),
    ]);
    return { page: page.body, summary: summary.body };
  }

  const { page, summary } = await read(web, {});
  const [first] = page.items;
  expect(first).toMatchObject({
    content: { eventType: "purchased-credit-expiry" },
  });
  expect(page).toStrictEqual({ items: [first], receipts: [] });
  expect(summary).toStrictEqual({
    firstItem: first,
    hasUnread: true,
    unreadCount: 1,
  });
  await expect(read(web, optIn)).resolves.toStrictEqual({ page, summary });
  await expect(read(android, {})).resolves.toStrictEqual({ page, summary });
  await expect(read(android, optIn)).resolves.toStrictEqual({ page, summary });

  const ios = { "x-client-type": "iOS", "x-client-version": "0.105.0" };
  await expect(read(ios, optIn)).resolves.toStrictEqual({
    page: {
      items: [],
      creditExpiryReminders: [{ position: 0, item: first }],
      receipts: [],
    },
    summary: {
      firstItem: null,
      firstCreditExpiryReminder: first,
      hasUnread: true,
      unreadCount: 1,
    },
  });

  const hidden = {
    page: { items: [], receipts: [] },
    summary: { firstItem: null, hasUnread: false, unreadCount: 0 },
  };
  await expect(
    read({ ...ios, "x-client-version": "0.78.0" }, {}),
  ).resolves.toStrictEqual(hidden);
  await expect(read({ "x-client-type": "CLI" }, optIn)).resolves.toStrictEqual(
    hidden,
  );
  await expect(
    accept(
      feed.list({
        headers: session,
        extraHeaders: android,
        query: { type: "suggestion" },
      }),
      [200],
    ),
  ).resolves.toMatchObject({ body: { items: [] } });
});

test("pf-309 applies reminder eligibility before paging and counting unread cards", async () => {
  const { owner } = await purchase(false);
  mockNow(deadline - 7 * day);
  const fixture = createChatEventsFixture(context);
  const actor = fixture.bdd.user(owner);
  fixture.bdd.acceptStorageWrites();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  await Promise.all([
    fixture.api.configureRunnerGroup(),
    fixture.bdd.completeOnboarding(actor),
    deliver(),
  ]);
  const { runId } = await fixture.sendChatRun(actor, {
    prompt: "Suggest next steps",
  });
  const { execution, sandboxHeaders } = await fixture.runExecution(runId);
  onTestFinished(() => {
    return fixture.completeChatRunOk(runId, sandboxHeaders);
  });
  const agent = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  const suggestions = [5, 4, 3, 2, 1].map((priority) => {
    return buildSuggestion({ priority });
  });
  await Promise.all(
    suggestions.map((body) => {
      return accept(feed.create({ headers: agent, body }), [200]);
    }),
  );

  // The read suggestion is fifth without the reminder and sixth with it.
  const session = headers(owner);
  await accept(
    feed.markRead({ headers: session, params: { id: suggestions[4]!.id } }),
    [200],
  );
  const member = { headers: session, extraHeaders: web, query: {} };
  const legacy = {
    headers: session,
    extraHeaders: { "x-client-type": "iOS", "x-client-version": "0.78.0" },
    query: {},
  };
  const [page, summary, oldPage, oldSummary, agentPage] = await Promise.all([
    accept(feed.list(member), [200]),
    accept(feed.summary(member), [200]),
    accept(feed.list(legacy), [200]),
    accept(feed.summary(legacy), [200]),
    accept(feed.list({ ...member, headers: agent }), [200]),
  ]);
  expect(oldPage.body.items).toMatchObject(suggestions);
  expect(oldSummary.body).toStrictEqual({
    firstItem: oldPage.body.items[0],
    hasUnread: true,
    unreadCount: 4,
  });
  expect(agentPage.body).toStrictEqual(oldPage.body);
  expect(page.body.items[0]).toMatchObject({
    content: { eventType: "purchased-credit-expiry" },
  });
  expect(page.body.items.slice(1)).toStrictEqual(
    oldPage.body.items.slice(0, 4),
  );
  expect(summary.body).toStrictEqual({
    firstItem: page.body.items[0],
    hasUnread: true,
    unreadCount: 5,
  });
});

test("pf-309 counts only supported unread reminders and keeps changes scoped to the credit owner", async () => {
  const { owner, peer } = await purchase(false);
  const summary = () => {
    return accept(
      feed.summary({ headers: headers(owner), extraHeaders: web }),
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
    body: { unreadCount: 1, firstItem: params },
  });
  await accept(feed.markRead({ headers: headers(owner), params }), [200]);
  await expect(summary()).resolves.toMatchObject({
    body: { unreadCount: 0, firstItem: params },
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
  await postTaskInvoicePaid(context.signal, owner);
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
