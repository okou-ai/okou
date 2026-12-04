import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { randomUUID } from "node:crypto";

import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";

import { getStartedRoutes } from "../get-started";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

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
  expect((await client.dailyCheckin({ headers })).status).toBe(200);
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
test("returns yesterday and today's streak without configuring Marketing, including for old clients", async () => {
  const { client } = setup();
  mockNow(new Date("2026-11-30T16:00:00Z"));
  const first = await accept(client.checkin({ headers }), [202]);
  const again = await accept(client.checkin({ headers }), [202]);
  expect(again.body.requestId).toBe(first.body.requestId);
  mockNow(new Date("2026-12-01T00:10:12Z"));
  const next = await accept(
    client.checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  expect(next.body.checkin).toStrictEqual({
    utcDay: "2026-12-01",
    checkedInToday: true,
    streak: 2,
  });
  expect((await accept(client.status({ headers }), [200])).body).toMatchObject({
    claimedToday: true,
    checkinStreak: 2,
    recentGrants: [],
  });
});
