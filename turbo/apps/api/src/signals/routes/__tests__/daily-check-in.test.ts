import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { getStartedRoutes } from "../get-started";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { marketingCheckinCampaign } from "./helpers/marketing-reward-consumer";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = {
  authorization: "Bearer clerk-session",
} as const;
function setup() {
  const actor = {
    userId: "user_" + randomUUID(),
    orgId: createUniqueStaffOrgIdFixture(),
  };
  const client = setupApp({ context, routes: getStartedRoutes })(
    getStartedContract,
  );
  mocks.clerk.session(actor.userId, actor.orgId);
  return { actor, client };
}
test("records a single native day across concurrent clicks and workspaces, independent of Marketing or a wallet", async () => {
  const { actor, client } = setup();
  mockNow(new Date("2026-12-01T23:59:59.900Z"));
  expect((await client.dailyCheckin({ headers })).status).toBe(404);
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.DailyCheckins]: true,
  });
  expect((await client.checkin({ headers: {} })).status).toBe(401);
  const initial = await accept(client.dailyCheckin({ headers }), [200]);
  expect(initial.body).toStrictEqual({
    utcDay: "2026-12-01",
    checkedInToday: false,
    streak: 0,
  });
  const receipts = await Promise.all(
    Array.from({ length: 4 }, () => {
      return accept(
        client.checkin({ headers, query: { receipt: "completion" } }),
        [202],
      );
    }),
  );
  expect(
    new Set(
      receipts.map((r) => {
        return r.body.requestId;
      }),
    ).size,
  ).toBe(1);
  const checked = { utcDay: "2026-12-01", checkedInToday: true, streak: 1 };
  expect(
    receipts.every((r) => {
      return r.body.checkin?.checkedInToday && r.body.checkin.streak === 1;
    }),
  ).toBeTruthy();
  expect(
    (await accept(client.dailyCheckin({ headers }), [200])).body,
  ).toStrictEqual(checked);
  mocks.clerk.session(actor.userId, "org_" + randomUUID());
  const replay = await accept(
    client.checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  expect(replay.body).toStrictEqual(receipts[0]?.body);
  // Pre-migration clients still receive their exact original pending receipt.
  const old = await accept(
    client.checkin({ headers: { authorization: headers.authorization } }),
    [202],
  );
  expect(old.body).toStrictEqual({
    status: "pending",
    requestId: replay.body.requestId,
  });
  mocks.clerk.session(actor.userId, actor.orgId);
  mockNow(new Date("2026-12-02T00:00:00.000Z"));
  expect(
    (await accept(client.dailyCheckin({ headers }), [200])).body,
  ).toStrictEqual({
    utcDay: "2026-12-02",
    checkedInToday: false,
    streak: 1,
  });
  expect(
    (
      await accept(
        client.checkin({ headers, query: { receipt: "completion" } }),
        [202],
      )
    ).body.checkin?.streak,
  ).toBe(2);
  mockNow(new Date("2026-12-04T00:00:01.000Z"));
  expect(
    (await accept(client.dailyCheckin({ headers }), [200])).body.streak,
  ).toBe(0);
});
test("preserves legacy awards and streaks and never sends a native day to the old campaign", async () => {
  const { actor, client } = setup();
  const campaign = marketingCheckinCampaign(context);
  mockNow(new Date("2026-11-30T16:00:00Z"));
  const legacy = await accept(
    client.checkin({ headers, query: { receipt: "completion" } }),
    [200],
  );
  await flushWaitUntilForTest();
  expect(legacy.body.status).toBe("granted");
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.DailyCheckins]: true,
  });
  const replay = await accept(
    client.checkin({ headers, query: { receipt: "completion" } }),
    [200],
  );
  expect(replay.body.id).toBe(legacy.body.id);
  mockNow(new Date("2026-12-01T00:10:12Z"));
  const local = await accept(
    client.checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  expect(local.body.checkin).toStrictEqual({
    utcDay: "2026-12-01",
    checkedInToday: true,
    streak: 2,
  });
  server.use(
    http.post(
      "https://marketing-consumer.example.test/api/internal/marketing/get-started/status",
      () => {
        return HttpResponse.json({
          serverNow: "2026-12-01T00:10:12Z",
          nextResetAt: "2026-12-02T00:00:00Z",
          claimedToday: false,
          checkinStreak: 1,
          recentGrants: [],
          quests: [
            {
              key: "checkin",
              rewardTarget: "user",
              rewardAmount: 100,
              earnedCredits: 100,
              limit: null,
              claimedCount: 1,
              pendingCount: 0,
              canEarnMore: true,
            },
          ],
        });
      },
    ),
  );
  const combined = await accept(client.status({ headers }), [200]);
  expect(combined.body).toMatchObject({ claimedToday: true, checkinStreak: 2 });
  expect(
    combined.body.quests.find((q) => {
      return q.key === "checkin";
    })?.canEarnMore,
  ).toBeFalsy();
  await flushWaitUntilForTest();
  expect(campaign.received).toHaveLength(1);
});
