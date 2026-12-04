import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { marketingRewardSettlementContract } from "@okouai/api-contracts/contracts/marketing-reward-settlement";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { getStartedRoutes } from "../get-started";
import { marketingRewardSettlementRoutes } from "../marketing-reward-settlement";
import { campaignRequest } from "./helpers/marketing-reward-consumer";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

test("marketing-reward-routing-002 a native check-in cannot fabricate credits or be funded through the legacy settlement API", async () => {
  mockEnv("ENV", "development");
  const settlementSecret = `settlement-${randomUUID()}-${randomUUID()}`;
  mockEnv("MARKETING_REWARDS_SETTLEMENT_SECRET", settlementSecret);
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  const checkedInAt = new Date("2026-09-21T10:00:00.000Z");
  mockNow(checkedInAt);
  createRouteMocks(context).clerk.session(userId, orgId, "org:member");
  const getStarted = setupApp({ context, routes: getStartedRoutes })(
    getStartedContract,
  );
  const credits = setupApp({ context, routes: billingUsagePackCreditsRoutes })(
    billingUsagePackCreditsContract,
  );
  const settlement = setupApp({
    context,
    routes: marketingRewardSettlementRoutes,
  })(marketingRewardSettlementContract);

  const pending = await accept(
    getStarted.checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  const unfunded = await accept(credits.get({ headers }), [200]);

  expect(pending.body).toMatchObject({
    status: "pending",
    checkin: { utcDay: "2026-09-21", checkedInToday: true, streak: 1 },
  });
  expect(unfunded.body.bonusCredits).toBe(0);

  const intent = campaignRequest({
    version: 1,
    environment: "development",
    policy: "get-started-v1",
    sourceEventId: pending.body.requestId,
    questKey: "checkin",
    sourceKey: "2026-09-21",
    rewardKey: `checkin:${userId}:2026-09-21`,
    orgId,
    actorUserId: userId,
    beneficiaryUserId: userId,
    rewardTarget: "user",
    rewardAmount: 100,
    completedAt: checkedInAt.toISOString(),
  });
  const legacyAttempt = await settlement.settle({
    headers: { authorization: `Bearer ${settlementSecret}` },
    body: intent,
  });
  expect(legacyAttempt.status).toBe(404);
  expect(
    (await accept(credits.get({ headers }), [200])).body.bonusCredits,
  ).toBe(0);
});
