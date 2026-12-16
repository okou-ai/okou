import type { TestContext } from "../../../../__tests__/test-context";
import type { ApiTestUser } from "./api-bdd";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { createRouteMocks } from "./route-test";

export function createUsageCompactionFixture(context: TestContext) {
  const callbacks = createWebhookCallbackApi(context);

  function session(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }

  return { callbacks, session };
}
