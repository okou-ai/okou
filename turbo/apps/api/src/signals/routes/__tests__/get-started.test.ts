import { marketingCheckinCampaign } from "./helpers/marketing-reward-consumer";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { randomUUID } from "node:crypto";
import { beforeEach, expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { getStartedRoutes } from "../get-started";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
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
  marketingCheckinCampaign(context);
  signedInSession(`user_${randomUUID()}`, `org_${randomUUID()}`);
});

test("concurrent Marketing check-ins and org switches preserve one award and its exact 168-hour expiry", async () => {
  const userId = `user_${randomUUID()}`;
  signedInSession(userId, `org_${randomUUID()}`);
  mockNow(new Date("2026-09-15T23:59:59.123Z"));
  const results = await Promise.all(
    Array.from({ length: 5 }, () => {
      return accept(client().checkin({ headers }), [200]);
    }),
  );
  const first = results[0]?.body;
  expect(first).toMatchObject({
    status: "granted",
    rewardAmount: 100,
    rewardTarget: "user",
    grantedAt: "2026-09-15T23:59:59.123Z",
    expiresAt: "2026-09-22T23:59:59.123Z",
  });
  expect(
    new Set(
      results.map((result) => {
        return result.body.id;
      }),
    ).size,
  ).toBe(1);
  const balance = await accept(
    setupApp({ context, routes: billingUsagePackCreditsRoutes })(
      billingUsagePackCreditsContract,
    ).get({ headers }),
    [200],
  );
  expect(balance.body.bonusCredits).toBe(100);
  expect(balance.body.creditGrants).toStrictEqual([
    expect.objectContaining({
      grantType: "bonus",
      amount: 100,
      remaining: 100,
      expiresAt: "2026-09-22T23:59:59.123Z",
    }),
  ]);
  signedInSession(userId, `org_${randomUUID()}`);
  expect(
    (await accept(client().checkin({ headers }), [200])).body,
  ).toStrictEqual(first);
  mockNow(new Date("2026-09-16T00:00:00.000Z"));
  expect((await accept(client().checkin({ headers }), [200])).body.id).not.toBe(
    first?.id,
  );
});

test("concurrent check-ins across organizations return one personal award and publish credits only in the winning organization", async () => {
  const userId = `user_${randomUUID()}`;
  const orgIds = [`org_${randomUUID()}`, `org_${randomUUID()}`];
  const orgHeaders = orgIds.map((orgId) => {
    return { authorization: `Bearer ${orgId}` };
  });
  context.mocks.clerk.authenticateRequest.mockImplementation((request) => {
    if (!(request instanceof Request)) {
      throw new Error("Expected a Clerk authentication request");
    }
    const orgId = request.headers.get("authorization")?.slice(7);
    if (!orgId || !orgIds.includes(orgId)) {
      throw new Error("Expected a check-in organization token");
    }
    return Promise.resolve({
      isAuthenticated: true,
      toAuth: () => {
        return { userId, orgId, orgRole: "org:admin" };
      },
    });
  });
  mockNow(new Date("2026-09-15T08:00:00.000Z"));

  const results = await Promise.all(
    orgHeaders.flatMap((requestHeaders) => {
      return Array.from({ length: 5 }, () => {
        return accept(client().checkin({ headers: requestHeaders }), [200]);
      });
    }),
  );
  const award = results[0]?.body;
  expect(award).toMatchObject({
    status: "granted",
    rewardAmount: 100,
    rewardTarget: "user",
    grantedAt: "2026-09-15T08:00:00.000Z",
    expiresAt: "2026-09-22T08:00:00.000Z",
  });
  for (const result of results) {
    expect(result.body).toStrictEqual(award);
  }
  const balances = await Promise.all(
    orgHeaders.map((requestHeaders) => {
      return accept(
        setupApp({ context, routes: billingUsagePackCreditsRoutes })(
          billingUsagePackCreditsContract,
        ).get({ headers: requestHeaders }),
        [200],
      );
    }),
  );
  expect(
    balances
      .map((balance) => {
        return balance.body.bonusCredits;
      })
      .sort((a, b) => {
        return a - b;
      }),
  ).toStrictEqual([0, 100]);
  expect(
    balances.flatMap((balance) => {
      return balance.body.creditGrants;
    }),
  ).toStrictEqual([
    expect.objectContaining({
      grantType: "bonus",
      amount: 100,
      remaining: 100,
      expiresAt: "2026-09-22T08:00:00.000Z",
    }),
  ]);
});

test("a personal check-in bonus is visible without a purchased Usage Pack and disappears exactly at expiry", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  signedInSession(userId, orgId, "org:member");
  mockNow(new Date("2026-09-15T06:30:00.500Z"));
  await accept(client().checkin({ headers }), [200]);
  const credits = () => {
    return accept(
      setupApp({ context, routes: billingUsagePackCreditsRoutes })(
        billingUsagePackCreditsContract,
      ).get({ headers }),
      [200],
    );
  };
  expect((await credits()).body).toMatchObject({
    hasUsagePack: false,
    purchasedCredits: 0,
    bonusCredits: 100,
    totalCredits: 100,
  });
  mockNow(new Date("2026-09-22T06:30:00.499Z"));
  expect((await credits()).body.bonusCredits).toBe(100);
  mockNow(new Date("2026-09-22T06:30:00.500Z"));
  expect((await credits()).body).toMatchObject({
    bonusCredits: 0,
    totalCredits: 0,
    creditGrants: [],
  });
});

test("omits the invite quest on limited-free workspaces and includes it on paid plans", async () => {
  server.use(
    http.post(
      "https://marketing-consumer.example.test/api/internal/marketing/get-started/status",
      () => {
        return HttpResponse.json({
          serverNow: "2026-09-15T12:00:00.000Z",
          nextResetAt: "2026-09-16T00:00:00.000Z",
          claimedToday: false,
          checkinStreak: 0,
          recentGrants: [],
          quests: [
            {
              key: "connector",
              earnedCredits: 0,
              claimedCount: 0,
              pendingCount: 0,
              limit: 10,
              canEarnMore: true,
              rewardAmount: 100,
              rewardTarget: "user",
            },
            {
              key: "invite",
              earnedCredits: 0,
              claimedCount: 0,
              pendingCount: 0,
              limit: 15,
              canEarnMore: true,
              rewardAmount: 100,
              rewardTarget: "user",
            },
          ],
        });
      },
    ),
  );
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
  ).toStrictEqual(["connector"]);

  await publicPlanLifecycle(context, actor).update("active");
  signedInSession(actor.userId, orgId, "org:admin");

  const paidStatus = await accept(client().status({ headers }), [200]);
  expect(
    paidStatus.body.quests.map((quest) => {
      return quest.key;
    }),
  ).toStrictEqual(["connector", "invite"]);
});
