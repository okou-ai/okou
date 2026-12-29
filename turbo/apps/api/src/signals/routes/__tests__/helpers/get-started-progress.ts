import {
  getStartedContract,
  type GetStartedQuestKey,
} from "@okouai/api-contracts/contracts/get-started";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { getStartedRoutes } from "../../get-started";
import { mockEnv } from "../../../../lib/env";
import { createRouteMocks } from "./route-test";
import type { ApiTestUser } from "./api-bdd";

/** Observe the signed-in caller's product progress using the same route as the Get started menu. */
export async function taskProgress(
  context: TestContext,
  actor: ApiTestUser,
  key: GetStartedQuestKey,
) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const result = await accept(
    setupApp({ context, routes: getStartedRoutes })(getStartedContract).status({
      headers: { authorization: "Bearer clerk-session" },
    }),
    [200],
  );
  return result.body.quests.find((q) => {
    return q.key === key;
  });
}

export function useCreationRewards(context: TestContext) {
  mockEnv("OKOU_ARTIFACT_REWARDS", "true");
  mockEnv("OKOU_REWARD_CATALOG_PRODUCT_ID", "prod_creation_rewards");
  context.mocks.stripe.products.retrieve.mockResolvedValue({
    id: "prod_creation_rewards",
    name: "Creation rewards",
    metadata: {
      okou_reward_catalog: "1",
      catalog_version: "creation",
      validity_days: "7",
      task_limits: JSON.stringify({
        presentation: 1,
        website: 1,
        imessage: 1,
        slack: 1,
        workflow: 1,
        invite: 15,
      }),
      presentation_credits: "200",
      website_credits: "200",
      workflow_credits: "200",
      imessage_credits: "50",
      slack_credits: "50",
      invite_credits: "100",
      checkin_credits: "100",
    },
  });
}
