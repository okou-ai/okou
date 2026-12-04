import { randomUUID } from "node:crypto";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { marketingRewardSettlementContract } from "@okouai/api-contracts/contracts/marketing-reward-settlement";

import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";

import { getStartedRoutes } from "../get-started";
import { marketingRewardSettlementRoutes } from "../marketing-reward-settlement";
import { campaignRequest } from "./helpers/marketing-reward-consumer";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const settlementSecret = "financial-routing-test-1234567890123456789012345";
function financialClient() {
  mockEnv("MARKETING_REWARDS_SETTLEMENT_SECRET", settlementSecret);
  return setupApp({ context, routes: marketingRewardSettlementRoutes })(
    marketingRewardSettlementContract,
  );
}

test("a native check-in cannot be funded using the legacy settlement API", async () => {
  const actor = {
    orgId: "org_" + randomUUID(),
    userId: "user_" + randomUUID(),
  };
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const local = setupApp({ context, routes: getStartedRoutes })(
    getStartedContract,
  );
  const { body } = await accept(
    local.checkin({ headers, query: { receipt: "completion" } }),
    [202],
  );
  const at = body.checkin?.utcDay;
  if (!at) {
    throw new Error("Expected the recorded day");
  }
  const intent = campaignRequest({
    version: 1,
    environment: "development",
    policy: "get-started-v1",
    sourceEventId: body.requestId,
    questKey: "checkin",
    sourceKey: at,
    rewardKey: "checkin:" + actor.userId + ":" + at,
    orgId: actor.orgId,
    actorUserId: actor.userId,
    beneficiaryUserId: actor.userId,
    rewardTarget: "user",
    rewardAmount: 100,
    completedAt: at + "T00:00:00.000Z",
  });
  const result = await financialClient().settle({
    headers: { authorization: "Bearer " + settlementSecret },
    body: intent,
  });
  expect(result.status).toBe(404);
});
