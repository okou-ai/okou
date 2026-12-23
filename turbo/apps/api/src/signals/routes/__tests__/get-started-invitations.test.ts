import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { randomUUID } from "node:crypto";

import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { http, HttpResponse } from "msw";
import { Webhook } from "svix";
import { describe, expect, it, vi } from "vitest";
import { literal, number, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../lib/env";
import { now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { orgInviteRoutes } from "../org-invite";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import { taskProgress } from "./helpers/get-started-progress";
import {
  createBillingWebhookFixture,
  postSubscriptionInvoicePaid,
  generatedStripeCustomerId,
  generatedStripeSubscriptionId,
} from "./helpers/stripe-billing-webhook";

const context = testContext();
const api = createAuthOrgBddApi(context);
const runs = createRunsApi(context);

async function onboardedAdmin(): Promise<ApiTestUser> {
  const admin = api.user();
  api.acceptStorageWrites();
  api.mockClerkOrg(admin);
  await api.bootstrapLimitedFreeOnboarding(admin);
  await runs.grantProEntitlement(admin);
  return admin;
}

function clerkRejectsInvitation(
  status: number,
  error: { readonly code: string; readonly longMessage?: string },
): void {
  context.mocks.clerk.organizations.createOrganizationInvitation.mockRejectedValue(
    new ClerkTransportTestError(status, [
      { message: error.longMessage ?? error.code, ...error },
    ]),
  );
}

function invite(
  admin: ApiTestUser,
  email = `invitee_${randomUUID()}@example.test`,
) {
  return setupApp({ context, routes: orgInviteRoutes })(
    orgInviteContract,
  ).invite({
    headers: api.authenticate(admin),
    body: { email, role: "member" },
  });
}

async function useClerkTransport() {
  const { createClerkClient } =
    await vi.importActual<typeof import("@clerk/backend")>("@clerk/backend");
  const { verifyWebhook } = await vi.importActual<
    typeof import("@clerk/backend/webhooks")
  >("@clerk/backend/webhooks");
  const { organizations } = createClerkClient({
    secretKey: env("CLERK_SECRET_KEY"),
    publishableKey: env("CLERK_PUBLISHABLE_KEY"),
  });
  const clerk = context.mocks.clerk;
  // Forward the route's original arguments, including the configured signing secret.
  clerk.verifyWebhook.mockImplementation((...args) => {
    return Reflect.apply(verifyWebhook, undefined, args);
  });
  for (const name of [
    "getOrganization",
    "updateOrganization",
    "createOrganizationInvitation",
  ] as const) {
    clerk.organizations[name].mockImplementation((...args) => {
      return Reflect.apply(organizations[name], organizations, args);
    });
  }
}

function serveInvitation(inviter: ApiTestUser, email: string) {
  const url = `https://api.clerk.com/v1/organizations/${inviter.orgId}`;
  const workspace = {
    object: "organization",
    id: inviter.orgId,
    created_by: inviter.userId,
    name: "Invitation workspace",
    slug: `invite-${randomUUID()}`,
    max_allowed_memberships: 0,
  };
  const invitation = {
    object: "organization_invitation",
    id: `orginv_${randomUUID()}`,
    organization_id: inviter.orgId,
    email_address: email,
    role: "org:member",
  };
  const requestBody = object({
    inviter_user_id: literal(inviter.userId),
    email_address: literal(email),
    role: literal("org:member"),
    private_metadata: object({ getStartedClaimId: string().min(1) }),
  });
  let privateMetadata: { getStartedClaimId: string } | undefined;
  server.use(
    http.get(url, () => {
      return HttpResponse.json(workspace);
    }),
    http.patch(url, async ({ request }) => {
      const body = object({
        max_allowed_memberships: number().int().nonnegative(),
      }).parse(await request.json());
      workspace.max_allowed_memberships = body.max_allowed_memberships;
      return HttpResponse.json(workspace);
    }),
    http.post(`${url}/invitations`, async ({ request }) => {
      const body = requestBody.parse(await request.json());
      privateMetadata = body.private_metadata;
      return HttpResponse.json({
        ...invitation,
        private_metadata: privateMetadata,
        status: "pending",
      });
    }),
  );
  return () => {
    if (!privateMetadata) {
      throw new Error("Expected an invitation sent to Clerk");
    }
    return { ...invitation, private_metadata: privateMetadata };
  };
}

describe("get-started invitations", () => {
  it("get-started-invitations-001 reports an invitee who is already a member as a conflict", async () => {
    const admin = await onboardedAdmin();
    clerkRejectsInvitation(400, { code: "already_a_member_in_organization" });

    const response = await accept(invite(admin), [409]);
    expect(response.body).toStrictEqual({
      error: {
        code: "INVITEE_ALREADY_MEMBER",
        message: "This person is already a member.",
      },
    });
  });

  it("get-started-invitations-002 reports an invitee with a pending invitation as a conflict", async () => {
    const admin = await onboardedAdmin();
    clerkRejectsInvitation(422, { code: "duplicate_record" });

    const response = await accept(invite(admin), [409]);
    expect(response.body).toStrictEqual({
      error: {
        code: "INVITATION_ALREADY_EXISTS",
        message: "This person already has a pending invitation.",
      },
    });
  });

  it("get-started-invitations-004 asks for a valid address when the identity provider rejects its format", async () => {
    const admin = await onboardedAdmin();
    clerkRejectsInvitation(422, {
      code: "form_param_format_invalid",
      longMessage: "Email address must be a valid email address.",
    });

    const response = await accept(invite(admin), [400]);
    expect(response.body).toStrictEqual({
      error: { code: "BAD_REQUEST", message: "Enter a valid email address." },
    });
  });

  it("get-started-invitations-005 rejects an invalid signature and counts signed acceptance once for the original inviter without paying bonus credits", async () => {
    const secret = "whsec_" + Buffer.from(randomUUID()).toString("base64");
    mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", secret);
    const actor = createBillingWebhookFixture();
    const inviter = api.user(actor);
    await postSubscriptionInvoicePaid(context.signal, {
      ...actor,
      tier: "pro",
      customerId: generatedStripeCustomerId(),
      subscriptionId: generatedStripeSubscriptionId(),
      currentPeriodEnd: new Date(now() + 30 * 86_400_000),
    });
    await useClerkTransport();
    const email = `invitee_${randomUUID()}@example.test`;
    const pending = serveInvitation(inviter, email);
    await accept(invite(inviter, email), [200]);
    const progress = () => {
      return taskProgress(context, inviter, "invite");
    };
    const before = await progress();
    expect(before).toMatchObject({ completedCount: 0 });

    const webhooks = createWebhookCallbackApi(context);
    const body = JSON.stringify({
      object: "event",
      type: "organizationInvitation.accepted",
      data: {
        ...pending(),
        status: "accepted",
        user_id: `user_${randomUUID()}`,
        updated_at: now(),
      },
    });
    const signer = new Webhook(secret);
    const id = `msg_${randomUUID()}`;
    const time = nowDate();
    const headers = {
      "svix-id": id,
      "svix-timestamp": String(Math.floor(time.getTime() / 1000)),
      "svix-signature": signer.sign(id, time, body),
    };
    const credits = setupApp({
      context,
      routes: billingUsagePackCreditsRoutes,
    })(billingUsagePackCreditsContract);
    async function deliver(signedHeaders: typeof headers, status: 200 | 401) {
      await webhooks.requestClerkWebhook(body, signedHeaders, [status]);
      const balance = await accept(
        credits.get({ headers: api.authenticate(inviter) }),
        [200],
      );
      expect(balance.body.bonusCredits).toBe(0);
    }

    // The same JSON with one extra byte has a different signature.
    await deliver(
      { ...headers, "svix-signature": signer.sign(id, time, body + " ") },
      401,
    );
    await expect(progress()).resolves.toStrictEqual(before);
    await deliver(headers, 200);
    const first = await progress();
    expect(first).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
      pendingCount: 0,
    });
    const notices = channelsPublishedTo(
      context.mocks,
      GET_STARTED_REWARDS_CHANGED_EVENT,
    );
    expect(notices).toStrictEqual([
      `user:${inviter.userId}`,
      `user:${inviter.userId}`,
    ]);
    await deliver(headers, 200);
    await expect(progress()).resolves.toStrictEqual(first);
    expect(
      channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT),
    ).toStrictEqual([...notices, `user:${inviter.userId}`]);
  });
});
