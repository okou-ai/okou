import {
  getStartedContract,
  type GetStartedQuestKey,
} from "@okouai/api-contracts/contracts/get-started";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { getStartedRoutes } from "../../get-started";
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
