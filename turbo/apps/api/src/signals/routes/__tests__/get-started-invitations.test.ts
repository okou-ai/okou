import { cronReconcileBillingEntitlementsContract } from "@okouai/api-contracts/contracts/cron";
import { cronReconcileBillingEntitlementsRoutes } from "../cron-reconcile-billing-entitlements";
import { mockEnv } from "../../../lib/env";
import { number, object, string } from "zod";
import { orgMembershipRequestsRoutes } from "../org-membership-requests";
import {
  orgInviteContract,
  orgMembershipRequestsContract,
} from "@okouai/api-contracts/contracts/org-member-routes";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { http, HttpResponse } from "msw";
import { mockNow, now, withNowScopeForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { marketingRewardConsumer } from "./helpers/marketing-reward-consumer";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { orgInviteRoutes } from "../org-invite";
import { createBddApi } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { createDeferredPromise } from "../../utils";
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
  createAuthOrgBddApi(context).mockClerkOrg(actor);
  await api.completeOnboarding(actor);
  if (tier === "pro") {
    await publicPlanLifecycle(context, actor).update("active");
  }
  mocks.clerk.session(userId, orgId);
  return { userId, orgId };
}

// Model the vendor boundary: Clerk reserves a seat for a pending invitation and
// checks the configured organization maximum atomically when it creates one.
function clerkSeats(initialMembers: number, initialLimit = 0) {
  let members = initialMembers;
  let maxAllowedMemberships = initialLimit;
  const pending = new Set<string>();
  const organizations = context.mocks.clerk.organizations;
  function setNativeLimit(limit: number) {
    maxAllowedMemberships = limit;
    organizations.getOrganization.mockResolvedValue({ maxAllowedMemberships });
  }
  setNativeLimit(initialLimit);
  organizations.updateOrganization.mockImplementation((_orgId, params) => {
    setNativeLimit(
      object({ maxAllowedMemberships: number() }).parse(params)
        .maxAllowedMemberships,
    );
    return Promise.resolve({ maxAllowedMemberships });
  });
  function full() {
    return (
      maxAllowedMemberships > 0 &&
      members + pending.size >= maxAllowedMemberships
    );
  }
  organizations.createOrganizationInvitation.mockImplementation(() => {
    if (full()) {
      return Promise.reject(
        new ClerkInvitationTestError(
          "organization_membership_quota_exceeded",
          403,
        ),
      );
    }
    const id = `inv_${randomUUID()}`;
    pending.add(id);
    return Promise.resolve({ id, status: "pending" });
  });
  organizations.revokeOrganizationInvitation.mockImplementation((params) => {
    const { invitationId } = object({ invitationId: string() }).parse(params);
    pending.delete(invitationId);
    return Promise.resolve({ id: invitationId, status: "revoked" });
  });
  return {
    pending,
    pendingInvitation() {
      const [id] = pending;
      if (!id) {
        throw new Error("Expected an outstanding invitation");
      }
      return id;
    },
    setNativeLimit,
    approveJoin() {
      if (full()) {
        return false;
      }
      members++;
      return true;
    },
    accept(id: string) {
      if (!pending.delete(id)) {
        throw new Error("Invitation is not pending");
      }
      members++;
    },
    leave() {
      members--;
    },
    limit() {
      return maxAllowedMemberships;
    },
  };
}

function invitationClient() {
  const client = setupApp({ context, routes: orgInviteRoutes })(
    orgInviteContract,
  );
  return {
    invite: () => {
      return client.invite({
        headers,
        body: { email: `${randomUUID()}@example.com`, role: "member" },
      });
    },
    revoke: (invitationId: string) => {
      return client.revoke({ headers, body: { invitationId } });
    },
  };
}

test("the owner, members and pending invitations share three places across all admins of one Free workspace", async () => {
  const owner = await org(undefined, "limited-free-1");
  const clerk = clerkSeats(2);
  const client = invitationClient();
  const secondAdminId = `user_${randomUUID()}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValueOnce({
    isAuthenticated: true,
    toAuth: () => {
      return {
        userId: secondAdminId,
        orgId: owner.orgId,
        orgRole: "org:admin",
      };
    },
  });
  const first = await Promise.all([client.invite(), client.invite()]);
  expect(
    new Set(
      context.mocks.clerk.organizations.createOrganizationInvitation.mock.calls.map(
        ([input]) => {
          return object({ inviterUserId: string() }).parse(input).inviterUserId;
        },
      ),
    ),
  ).toStrictEqual(new Set([owner.userId, secondAdminId]));
  expect(
    first
      .map((result) => {
        return result.status;
      })
      .sort(),
  ).toStrictEqual([200, 403]);
  expect(clerk.limit()).toBe(3);
  expect(
    first.find((result) => {
      return result.status === 403;
    })?.body,
  ).toStrictEqual({
    error: {
      code: "INVITATION_LIMIT_REACHED",
      message:
        "This free workspace has room for 3 people, including the owner. Revoke a pending invitation or remove a member to make room.",
    },
  });
  mocks.clerk.session(secondAdminId, owner.orgId);
  await accept(client.invite(), [403]);
  // Canceling and replacing invitations never consumes a lifetime budget.
  for (let round = 0; round < 4; round++) {
    await accept(client.revoke(clerk.pendingInvitation()), [200]);
    await accept(client.invite(), [200]);
  }
  clerk.accept(clerk.pendingInvitation());
  await accept(client.invite(), [403]);
  clerk.leave();
  await accept(client.invite(), [200]);
});

test("an administrator approving a join request uses the same native workspace capacity as invitations", async () => {
  const owner = await org(undefined, "limited-free-1");
  const clerk = clerkSeats(1);
  const invites = invitationClient();
  server.use(
    http.post(
      `https://api.clerk.com/v1/organizations/${owner.orgId}/membership_requests/:requestId/accept`,
      () => {
        if (!clerk.approveJoin()) {
          return HttpResponse.json(
            { errors: [{ code: "organization_membership_quota_exceeded" }] },
            { status: 403 },
          );
        }
        return HttpResponse.json({ ok: true });
      },
    ),
  );
  const requests = setupApp({ context, routes: orgMembershipRequestsRoutes })(
    orgMembershipRequestsContract,
  );
  const approve = () => {
    return requests.accept({
      headers,
      body: { requestId: `req_${randomUUID()}` },
    });
  };
  await accept(approve(), [200]);
  expect(clerk.limit()).toBe(3);
  await accept(invites.invite(), [200]);
  const full = await accept(approve(), [403]);
  expect(full.body.error.code).toBe("INVITATION_LIMIT_REACHED");
  await accept(invites.revoke(clerk.pendingInvitation()), [200]);
  await accept(approve(), [200]);
});

test("the same owner can fill two additional places independently in each Free workspace", async () => {
  const userId = `user_${randomUUID()}`;
  const client = invitationClient();
  for (let workspace = 0; workspace < 2; workspace++) {
    await org(userId, "limited-free-1");
    const clerk = clerkSeats(1);
    await accept(client.invite(), [200]);
    await accept(client.invite(), [200]);
    await accept(client.invite(), [403]);
    expect(clerk.pending.size).toBe(2);
    // Expiration at Clerk releases the reservation without a local counter reset.
    clerk.pending.delete(clerk.pendingInvitation());
    await accept(client.invite(), [200]);
  }
});

test("a failed send leaves the available places with Clerk and a full existing workspace cannot add anyone", async () => {
  await org(undefined, "limited-free-1");
  const clerk = clerkSeats(4);
  const client = invitationClient();
  await accept(client.invite(), [403]);
  expect(clerk.pending.size).toBe(0);
  clerk.leave();
  await accept(client.invite(), [403]);
  clerk.leave();
  const send = context.mocks.clerk.organizations.createOrganizationInvitation;
  send.mockRejectedValueOnce(new Error("Connection closed"));
  await accept(client.invite(), [500]);
  await accept(client.invite(), [200]);
  await accept(client.invite(), [403]);
});

test("new Free workspaces have a native cap before the first invitation and replayed events converge", async () => {
  const actor = createBddApi(context).user();
  const clerk = clerkSeats(1);
  await deliverOrganizationCreated(context, actor);
  expect(clerk.limit()).toBe(3);
  const webhooks = createWebhookCallbackApi(context);
  async function notifyLimit(limit: number) {
    webhooks.verifyNextClerkWebhook({
      type: "organization.updated",
      data: { id: actor.orgId, max_allowed_memberships: limit },
    });
    await webhooks.requestClerkWebhook("{}", {}, [200]);
  }
  clerk.setNativeLimit(0);
  await notifyLimit(0);
  expect(clerk.limit()).toBe(3);
  const update = context.mocks.clerk.organizations.updateOrganization;
  update.mockClear();
  await notifyLimit(0);
  expect(update).not.toHaveBeenCalled();
});

test("the billing reconciliation applies the native limit to existing Free workspaces without an invitation", async () => {
  const app = await setupApp({
    context,
    routes: cronReconcileBillingEntitlementsRoutes,
    isolatePg: true,
  });
  const actor = await org(undefined, "limited-free-1");
  const clerk = clerkSeats(1);
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureStripeBillingEnv();
  mockEnv("CRON_SECRET", "member-limit-test");
  async function reconcile() {
    await accept(
      app(cronReconcileBillingEntitlementsContract).reconcile({
        headers: { authorization: "Bearer member-limit-test" },
      }),
      [200],
    );
  }
  await reconcile();
  expect(
    context.mocks.clerk.organizations.updateOrganization,
  ).toHaveBeenCalledWith(actor.orgId, { maxAllowedMemberships: 3 });
  expect(clerk.limit()).toBe(3);
  clerk.setNativeLimit(0);
  context.mocks.clerk.organizations.updateOrganization.mockRejectedValueOnce(
    new Error("Clerk unavailable"),
  );
  await accept(invitationClient().invite(), [500]);
  expect(clerk.pending.size).toBe(0);
  await withNowScopeForTest(async () => {
    // The hourly sweep can recover a worker that never received a PATCH response.
    mockNow(now() + 60 * 60 * 1000);
    await reconcile();
  });
  expect(clerk.limit()).toBe(3);
});

test("upgrading releases only the Free cap and restores the previous Clerk setting", async () => {
  const { userId, orgId } = await org(undefined, "limited-free-1");
  const clerk = clerkSeats(1, 8);
  const client = invitationClient();
  const update = context.mocks.clerk.organizations.updateOrganization;
  update.mockImplementationOnce((_id, params) => {
    clerk.setNativeLimit(
      object({ maxAllowedMemberships: number() }).parse(params)
        .maxAllowedMemberships,
    );
    return Promise.reject(
      new Error("Connection lost after Clerk applied the limit"),
    );
  });
  await accept(client.invite(), [500]);
  expect(clerk.pending.size).toBe(0);
  await accept(client.invite(), [200]);
  await accept(client.invite(), [200]);
  expect(update).toHaveBeenCalledOnce();
  await accept(client.invite(), [403]);
  const actor = createBddApi(context).user({ userId, orgId });
  await publicPlanLifecycle(context, actor).update("active");
  expect(clerk.limit()).toBe(8);
  await accept(client.invite(), [200]);
  clerk.setNativeLimit(10);
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureClerkWebhookSecret();
  webhooks.verifyNextClerkWebhook({
    type: "organization.updated",
    data: { id: orgId, max_allowed_memberships: 10 },
  });
  await webhooks.requestClerkWebhook("{}", {}, [200]);
  expect(clerk.limit()).toBe(10);
});

test("an upgrade recovers a Free limit write that finishes after the paid webhook loses the race", async () => {
  const app = await setupApp({
    context,
    routes: cronReconcileBillingEntitlementsRoutes,
    isolatePg: true,
  });
  const identity = await org(undefined, "limited-free-1");
  const actor = createBddApi(context).user(identity);
  const clerk = clerkSeats(1, 8);
  const started = createDeferredPromise<void>(context.signal);
  const finish = createDeferredPromise<void>(context.signal);
  context.mocks.clerk.organizations.updateOrganization.mockImplementationOnce(
    async () => {
      started.resolve();
      await finish.promise;
      clerk.setNativeLimit(3);
      throw new Error("Response lost after Clerk applied the Free limit");
    },
  );
  const invite = accept(invitationClient().invite(), [500]);
  await started.promise;
  const active = await publicPlanLifecycle(context, actor)
    .update("active")
    .finally(() => {
      finish.resolve();
    });
  context.mocks.stripe.subscriptions.retrieve.mockResolvedValue(active);
  await invite;
  expect(clerk.limit()).toBe(3);
  mockEnv("CRON_SECRET", "member-limit-test");
  await accept(
    app(cronReconcileBillingEntitlementsContract).reconcile({
      headers: { authorization: "Bearer member-limit-test" },
    }),
    [200],
  );
  expect(clerk.limit()).toBe(8);
  expect(clerk.pending.size).toBe(0);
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
