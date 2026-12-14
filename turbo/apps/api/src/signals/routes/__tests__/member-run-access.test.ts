import { randomUUID } from "node:crypto";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { emailSubscriptionContract } from "@okouai/api-contracts/contracts/email-subscription";
import { welcomeChatThreadsContract } from "@okouai/api-contracts/contracts/welcome-chat-threads";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { chatThreadRoutes } from "../chat-threads";
import { emailSubscriptionRoutes } from "../email-subscription";
import { welcomeChatThreadRoutes } from "../welcome-chat-threads";
import { createBddApi } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const execution = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});
const memberExecution = createRunExecutionCredentials(context);
const email = setupApp({ context, routes: emailSubscriptionRoutes })(
  emailSubscriptionContract,
);
const welcome = setupApp({ context, routes: welcomeChatThreadRoutes })(
  welcomeChatThreadsContract,
);
const threads = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadsContract,
);

test(
  "email-subscription-014 restricts email preferences to signed-in members",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await accept(email.get({ headers: {} }), [401]);
    await accept(
      email.update({ headers: {}, body: { subscribed: false } }),
      [401],
    );

    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const { token } = await execution.forActor(bdd.user());
    const headers = { authorization: `Bearer ${token}` };
    const denied = await accept(email.get({ headers }), [403]);
    expect(denied.body.error.code).toBe("FORBIDDEN");
    await accept(email.update({ headers, body: { subscribed: false } }), [403]);
  },
);

test(
  "welcome-chat-threads-003 refuses new welcome chats after a member leaves",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const admin = bdd.user();
    const member = bdd.user({ orgId: admin.orgId, orgRole: "org:member" });
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    const { token } = await memberExecution.forActor(member);
    await memberExecution.removeMember(member, admin);

    const clientThreadId = randomUUID();
    await accept(
      welcome.create({
        headers: { authorization: `Bearer ${token}` },
        body: { clientThreadId },
      }),
      [401],
    );

    createRouteMocks(context).clerk.session(
      admin.userId,
      admin.orgId,
      admin.orgRole,
    );
    const events = await accept(
      threads.events({
        headers: { authorization: "Bearer clerk-session" },
        query: {},
      }),
      [200],
    );
    expect(events.body.events).not.toContainEqual(
      expect.objectContaining({ chatThreadId: clientThreadId }),
    );
  },
);
