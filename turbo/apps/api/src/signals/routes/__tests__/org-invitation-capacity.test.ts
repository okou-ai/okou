import { randomUUID } from "node:crypto";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { expect, test } from "vitest";
import { object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { orgInviteRoutes } from "../org-invite";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { serveClerkInvitations } from "./helpers/clerk-http";

const context = testContext();
const client = setupApp({ context, routes: orgInviteRoutes })(
  orgInviteContract,
);

async function freeWorkspace() {
  const api = createAuthOrgBddApi(context);
  const owner = api.user();
  const colleague = api.user({ orgId: owner.orgId, orgRole: "org:admin" });
  const clerk = serveClerkInvitations(owner, {
    trackLimit: true,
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

test("two free workspace admins compete for one remaining seat and can replace a revoked invitation", async () => {
  const { clerk, owner, colleague, invite } = await freeWorkspace();
  const results = await Promise.allSettled([invite(owner), invite(colleague)]);
  const responses = results.map((result) => {
    if (result.status === "rejected") {
      throw result.reason;
    }
    return result.value;
  });
  expect(
    responses
      .map(({ status }) => {
        return status;
      })
      .sort(),
  ).toStrictEqual([200, 403]);
  expect(
    responses.find(({ status }) => {
      return status === 403;
    })?.body,
  ).toStrictEqual({
    error: {
      code: "INVITATION_LIMIT_REACHED",
      message:
        "This free workspace has room for 3 people, including the owner. Revoke a pending invitation or remove a member to make room.",
    },
  });
  expect(clerk.limits).toStrictEqual([3]);
  expect(
    clerk.created
      .map((body) => {
        return object({ inviter_user_id: string() }).parse(body)
          .inviter_user_id;
      })
      .sort(),
  ).toStrictEqual([owner.userId, colleague.userId].sort());
  await accept(invite(colleague), [403]);
  for (let round = 0; round < 4; round++) {
    const invitationId = clerk.pendingInvitation();
    const response = await accept(
      client.revoke({
        headers: { authorization: `Bearer ${colleague.userId}` },
        body: { invitationId },
      }),
      [200],
    );
    expect(response.body).toStrictEqual({ message: "Invitation revoked" });
    expect(clerk.revoked.at(-1)).toBe(invitationId);
    await accept(invite(owner), [200]);
  }
});

test.each(["before", "after"] as const)(
  "defers to Clerk when the connection drops %s a seat is reserved",
  async (stage) => {
    const { invite, clerk } = await freeWorkspace();
    clerk.disconnectNextSend(stage);
    await accept(invite(), [500]);
    expect(clerk.created).toHaveLength(1);
    if (stage === "before") {
      await accept(invite(), [200]);
    }
    const full = await accept(invite(), [403]);
    expect(full.body).toMatchObject({
      error: { code: "INVITATION_LIMIT_REACHED" },
    });
    expect(clerk.limits).toStrictEqual([3]);
  },
);
