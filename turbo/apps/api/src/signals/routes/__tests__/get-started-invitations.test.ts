import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { http, HttpResponse } from "msw";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { marketingRewardConsumer } from "./helpers/marketing-reward-consumer";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { orgInviteRoutes } from "../org-invite";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

class ClerkInvitationTestError extends Error {
  static readonly kind = "ClerkAPIResponseError";
  readonly errors: readonly {
    readonly code: string;
    readonly message: string;
    readonly longMessage: string;
  }[];

  constructor(
    code: string,
    readonly status: number,
    longMessage = code,
  ) {
    super(`Clerk invitation failed: ${code}`);
    this.errors = [{ code, message: code, longMessage }];
  }
}

const headers = Object.freeze({ authorization: "Bearer clerk-session" });

async function org(
  userId = `user_${randomUUID()}`,
  tier: "limited-free-1" | "pro" = "pro",
) {
  const orgId = `org_${randomUUID()}`;
  const api = createBddApi(context);
  const actor = api.user({ userId, orgId });
  await api.completeOnboarding(actor);
  if (tier === "pro") {
    await publicPlanLifecycle(context, actor).update("active");
  }
  mocks.clerk.session(userId, orgId);
  return { userId, orgId };
}

test("shares three lifetime attempts across an inviter's free workspaces, including revoked invitations and concurrent sends", async () => {
  const { userId } = await org(`user_${randomUUID()}`, "limited-free-1");
  const client = setupApp({ context, routes: orgInviteRoutes })(
    orgInviteContract,
  );
  const invite = () => {
    return client.invite({
      headers,
      body: { email: `${randomUUID()}@example.com`, role: "member" },
    });
  };
  const send = context.mocks.clerk.organizations.createOrganizationInvitation;
  const revokedId = `inv_${randomUUID()}`;
  await accept(
    client.invite({ headers, body: { email: "invalid-address" } }),
    [400],
  );
  send.mockResolvedValueOnce({ id: revokedId });
  await accept(invite(), [200]);
  await accept(
    client.revoke({ headers, body: { invitationId: revokedId } }),
    [200],
  );

  await org(userId, "limited-free-1");
  await accept(invite(), [200]);
  const lastSlot = await Promise.all([invite(), invite()]);
  expect(
    lastSlot.map((response) => {
      return response.status;
    }),
  ).toContain(200);
  expect(
    lastSlot.find((response) => {
      return response.status === 403;
    })?.body,
  ).toStrictEqual({
    error: {
      code: "INVITATION_LIMIT_REACHED",
      message:
        "You have used all 3 member invitation attempts on the free plan. Upgrade your workspace plan to invite more people.",
    },
  });
  expect(send).toHaveBeenCalledTimes(3);
});

test("counts a send attempt when Clerk's outcome is unknown", async () => {
  await org(`user_${randomUUID()}`, "limited-free-1");
  const client = setupApp({ context, routes: orgInviteRoutes })(
    orgInviteContract,
  );
  const invite = () => {
    return client.invite({
      headers,
      body: { email: `${randomUUID()}@example.com` },
    });
  };
  const send = context.mocks.clerk.organizations.createOrganizationInvitation;
  send.mockRejectedValueOnce(new Error("Connection closed"));
  await accept(invite(), [500]);
  await accept(invite(), [200]);
  await accept(invite(), [200]);
  await accept(invite(), [403]);
  expect(send).toHaveBeenCalledTimes(3);
});

test("a free invitation accepted after upgrade has no Get more credits reward", async () => {
  const { userId, orgId } = await org(`user_${randomUUID()}`, "limited-free-1");
  const consumer = marketingRewardConsumer();
  const client = setupApp({ context, routes: orgInviteRoutes })(
    orgInviteContract,
  );
  const send = context.mocks.clerk.organizations.createOrganizationInvitation;
  const invitationId = `inv_${randomUUID()}`;
  const email = `${randomUUID()}@example.com`;
  send.mockResolvedValueOnce({ id: invitationId });
  await accept(client.invite({ headers, body: { email } }), [200]);
  expect(send.mock.lastCall?.[0]).not.toHaveProperty(
    "privateMetadata.getStartedClaimId",
  );

  const actor = createBddApi(context).user({ userId, orgId });
  await publicPlanLifecycle(context, actor).update("active");
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureClerkWebhookSecret();
  webhooks.verifyNextClerkWebhook({
    type: "organizationInvitation.accepted",
    data: {
      id: invitationId,
      organization_id: orgId,
      user_id: `user_${randomUUID()}`,
      email_address: email,
      updated_at: now(),
    },
  });
  await webhooks.requestClerkWebhook("{}", {}, [200]);
  await flushWaitUntilForTest();
  expect(
    consumer.received.filter((event) => {
      return "invitationId" in event && event.invitationId === invitationId;
    }),
  ).toStrictEqual([]);
  expect(
    (await createRunsApi(context).readUsagePackCredits(actor)).bonusCredits,
  ).toBe(0);
});

test("allows a limited-free workspace admin to revoke an existing pending invitation", async () => {
  await org(`user_${randomUUID()}`, "limited-free-1");
  const invitationId = `inv_${randomUUID()}`;
  context.mocks.clerk.organizations.revokeOrganizationInvitation.mockResolvedValueOnce(
    { id: invitationId, status: "revoked" },
  );

  const response = await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).revoke({
      headers,
      body: { invitationId },
    }),
    [200],
  );

  expect(response.body).toStrictEqual({ message: "Invitation revoked" });
});

test.each([
  [
    "already_a_member_in_organization",
    400,
    "INVITEE_ALREADY_MEMBER",
    "This person is already a member.",
  ],
  [
    "duplicate_record",
    422,
    "INVITATION_ALREADY_EXISTS",
    "This person already has a pending invitation.",
  ],
  [
    "organization_invitation_not_unique",
    409,
    "INVITATION_ALREADY_EXISTS",
    "This person already has a pending invitation.",
  ],
] as const)(
  "maps Clerk invitation conflict %s to a stable 409",
  async (code, status, errorCode, message) => {
    await org();
    context.mocks.clerk.organizations.createOrganizationInvitation.mockRejectedValueOnce(
      new ClerkInvitationTestError(code, status),
    );

    const response = await accept(
      setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).invite({
        headers,
        body: { email: `${randomUUID()}@example.com`, role: "member" },
      }),
      [409],
    );

    expect(response.body).toStrictEqual({
      error: { code: errorCode, message },
    });
  },
);

test("returns an address-level error when Clerk rejects the email format without recording invitation progress", async () => {
  await org();
  context.mocks.clerk.organizations.createOrganizationInvitation.mockRejectedValueOnce(
    new ClerkInvitationTestError(
      "form_param_format_invalid",
      422,
      "Email address must be a valid email address.",
    ),
  );

  const response = await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).invite({
      headers,
      body: { email: `${randomUUID()}@example.com`, role: "member" },
    }),
    [400],
  );

  expect(response.body).toStrictEqual({
    error: { code: "BAD_REQUEST", message: "Enter a valid email address." },
  });
});

test("returns a nonzero retry hint without resending a rate-limited invitation", async () => {
  await org();
  const send = context.mocks.clerk.organizations.createOrganizationInvitation;
  send.mockRejectedValueOnce(
    Object.assign(new ClerkInvitationTestError("too_many_requests", 429), {
      retryAfter: 0,
    }),
  );

  const response = await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).invite({
      headers,
      body: { email: `${randomUUID()}@example.com` },
    }),
    [429],
  );

  expect(response.body.error).toStrictEqual({
    code: "INVITATION_SEND_RATE_LIMITED",
    message:
      "Too many invitation requests. Try sending the invitation again later.",
  });
  expect(response.headers.get("Retry-After")).toBe("1");
  expect(response.headers.get("Cache-Control")).toBe("no-store");
  expect(send).toHaveBeenCalledOnce();
});

test("preserves Clerk's retry hint when revoking a direct invitation", async () => {
  await org();
  const revoke = context.mocks.clerk.organizations.revokeOrganizationInvitation;
  revoke.mockRejectedValueOnce(
    Object.assign(new ClerkInvitationTestError("too_many_requests", 429), {
      retryAfter: 12,
    }),
  );

  const response = await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).revoke({
      headers,
      body: { invitationId: `inv_${randomUUID()}` },
    }),
    [429],
  );

  expect(response.body.error).toStrictEqual({
    code: "INVITATION_REVOKE_RATE_LIMITED",
    message:
      "Too many invitation requests. Try revoking the invitation again later.",
  });
  expect(response.headers.get("Retry-After")).toBe("12");
  expect(revoke).toHaveBeenCalledOnce();
});

test("keeps an unrecognized revoke failure with status 429 as a server error", async () => {
  await org();
  context.mocks.clerk.organizations.revokeOrganizationInvitation.mockRejectedValueOnce(
    Object.assign(new Error("Unexpected upstream error"), { status: 429 }),
  );
  const response = await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).revoke({
      headers,
      body: { invitationId: `inv_${randomUUID()}` },
    }),
    [500],
  );
  expect(response.body).toStrictEqual({ error: "Internal server error" });
  expect(response.headers.get("Retry-After")).toBeNull();
});

test.each([
  ["invalid_clerk_configuration", 400, "invalid_clerk_configuration"],
  ["form_param_format_invalid", 422, "Redirect URL must be a valid URL."],
] as const)(
  "keeps unrelated Clerk invitation failure %s as a server error",
  async (code, status, longMessage) => {
    await org();
    context.mocks.clerk.organizations.createOrganizationInvitation.mockRejectedValueOnce(
      new ClerkInvitationTestError(code, status, longMessage),
    );

    const response = await accept(
      setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).invite({
        headers,
        body: { email: `${randomUUID()}@example.com`, role: "member" },
      }),
      [500],
    );

    expect(response.body).toStrictEqual({ error: "Internal server error" });
  },
);

test.each([
  ["revoked", 200, { message: "Invitation revoked" }],
  ["accepted", 409, { error: { code: "INVITATION_ALREADY_ACCEPTED" } }],
  ["expired", 409, { error: { code: "INVITATION_UNAVAILABLE" } }],
  ["missing", 409, { error: { code: "INVITATION_UNAVAILABLE" } }],
  ["pending", 409, { error: { code: "CONFLICT" } }],
  ["outage", 500, { error: "Internal server error" }],
] as const)(
  "a legacy revoke racing a status change resolves the exact invitation (%s)",
  async (finalState, status, body) => {
    const { orgId } = await org();
    const consumer = marketingRewardConsumer();
    const invitationId = `inv_${randomUUID()}`;
    let authority: typeof finalState = "pending";
    server.use(
      http.get(
        `https://api.clerk.com/v1/organizations/${orgId}/invitations/${invitationId}`,
        () => {
          if (authority === "missing" || authority === "outage") {
            return new HttpResponse(null, {
              status: authority === "missing" ? 404 : 503,
            });
          }
          return HttpResponse.json({
            id: invitationId,
            organization_id: orgId,
            status: authority,
            expires_at: 2_000_000_000_000,
          });
        },
      ),
    );
    context.mocks.clerk.organizations.createOrganizationInvitation.mockResolvedValueOnce(
      { id: invitationId },
    );
    const client = setupApp({ context, routes: orgInviteRoutes })(
      orgInviteContract,
    );
    await accept(
      client.invite({
        headers,
        body: { email: `${randomUUID()}@example.com`, role: "member" },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    authority = finalState;
    context.mocks.clerk.organizations.revokeOrganizationInvitation.mockRejectedValue(
      new ClerkInvitationTestError("organization_invitation_not_pending", 404),
    );
    const revoke = () => {
      return client.revoke({ headers, body: { invitationId } });
    };
    const response = await accept(revoke(), [status]);
    expect(response.body).toMatchObject(body);
    if (finalState === "revoked") {
      await accept(revoke(), [200]);
    }
    await flushWaitUntilForTest();
    const revocations = consumer.received.filter((event) => {
      return (
        event.type === "invitation.revoked" &&
        event.invitationId === invitationId
      );
    });
    expect(revocations).toHaveLength(finalState === "revoked" ? 1 : 0);
  },
);

test.each([
  ["resource_not_found", 404],
  ["organization_invitation_not_pending", 500],
] as const)(
  "preserves a Clerk revoke failure outside the known status/code pair (%s, %i)",
  async (code, status) => {
    const { orgId } = await org();
    const invitationId = `inv_${randomUUID()}`;
    server.use(
      http.get(
        `https://api.clerk.com/v1/organizations/${orgId}/invitations/${invitationId}`,
        () => {
          return HttpResponse.json({
            id: invitationId,
            organization_id: orgId,
            status: "revoked",
            expires_at: 2_000_000_000_000,
          });
        },
      ),
    );
    context.mocks.clerk.organizations.revokeOrganizationInvitation.mockRejectedValueOnce(
      new ClerkInvitationTestError(code, status),
    );
    const response = await accept(
      setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).revoke({
        headers,
        body: { invitationId },
      }),
      [500],
    );
    expect(response.body).toStrictEqual({ error: "Internal server error" });
  },
);
