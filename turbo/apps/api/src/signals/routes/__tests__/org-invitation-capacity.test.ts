import { randomUUID } from "node:crypto";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { expect, test } from "vitest";
import { object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { orgInviteRoutes } from "../org-invite";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { serveClerkInvitations } from "./helpers/clerk-http";

const context = testContext();
const client = setupApp({ context, routes: orgInviteRoutes })(
  orgInviteContract,
);

async function freeWorkspace(initialLimit = 0) {
  const api = createAuthOrgBddApi(context);
  const owner = api.user();
  const colleague = api.user({ orgId: owner.orgId, orgRole: "org:admin" });
  const clerk = serveClerkInvitations(owner, {
    trackLimit: true,
    initialLimit,
    otherAdmins: [colleague.userId],
  });
  await api.bootstrapLimitedFreeOnboarding(owner);
  context.mocks.clerk.authenticateRequest.mockImplementation(
    (request: unknown) => {
      const token =
        request instanceof Request
          ? request.headers.get("authorization")
          : null;
      const actor = [owner, colleague].find((user) => {
        return token === `Bearer ${user.userId}`;
      });
      if (!actor) {
        return Promise.resolve({ isAuthenticated: false });
      }
      return Promise.resolve({
        isAuthenticated: true,
        toAuth: () => {
          return {
            userId: actor.userId,
            orgId: actor.orgId,
            orgRole: "org:admin",
          };
        },
      });
    },
  );
  function invite(actor = owner) {
    return client.invite({
      headers: { authorization: `Bearer ${actor.userId}` },
      body: { email: `invitee_${randomUUID()}@example.test`, role: "member" },
    });
  }
  return { clerk, owner, colleague, invite };
}

test("two Free admins can invite members concurrently and keep inviting beyond three people", async () => {
  const { clerk, owner, colleague, invite } = await freeWorkspace();
  await Promise.all([
    accept(invite(owner), [200]),
    accept(invite(colleague), [200]),
  ]);
  expect(
    clerk.created
      .map((body) => {
        return object({ inviter_user_id: string() }).parse(body)
          .inviter_user_id;
      })
      .sort(),
  ).toStrictEqual([owner.userId, colleague.userId].sort());
  await accept(invite(colleague), [200]);
  await accept(invite(owner), [200]);
  expect(clerk.created).toHaveLength(4);
});

test("releases a pre-existing Clerk cap before sending invitations", async () => {
  const { clerk, invite } = await freeWorkspace(3);
  await accept(invite(), [200]);
  await accept(invite(), [200]);
  expect(clerk.limits).toStrictEqual([0]);
});

test("an invitation clears a restored Clerk cap before the update webhook arrives", async () => {
  const { owner, invite } = await freeWorkspace();
  await accept(invite(), [200]);
  const changed = serveClerkInvitations(owner, {
    trackLimit: true,
    initialLimit: 1,
  });
  await accept(invite(), [200]);
  expect(changed.created).toHaveLength(1);
});

test("a late Clerk cap change is released even after the workspace has been synchronized", async () => {
  const { owner, invite } = await freeWorkspace();
  await accept(invite(), [200]);
  const changed = serveClerkInvitations(owner, {
    trackLimit: true,
    initialLimit: 1,
  });
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureClerkWebhookSecret();
  webhooks.verifyNextClerkWebhook({
    type: "organization.updated",
    data: { id: owner.orgId, max_allowed_memberships: 1 },
  });
  await webhooks.requestClerkWebhook("{}", {}, [200]);
  expect(changed.limits).toStrictEqual([0]);
  await accept(invite(), [200]);
});

test.each(["before", "after"] as const)(
  "can send another invitation when the connection drops %s Clerk accepts one",
  async (stage) => {
    const { invite, clerk } = await freeWorkspace();
    clerk.disconnectNextSend(stage);
    await accept(invite(), [500]);
    expect(clerk.created).toHaveLength(1);
    await accept(invite(), [200]);
    expect(clerk.created).toHaveLength(2);
  },
);
