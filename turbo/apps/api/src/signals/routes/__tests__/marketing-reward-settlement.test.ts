import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { orgInviteRoutes } from "../org-invite";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { taskProgress } from "./helpers/get-started-progress";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";

const context = testContext();
const api = createAuthOrgBddApi(context);
const orgInviteClient = setupApp({ context, routes: orgInviteRoutes })(
  orgInviteContract,
);
const creditsClient = setupApp({
  context,
  routes: billingUsagePackCreditsRoutes,
})(billingUsagePackCreditsContract);

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function extractPrivateMetadata(callArg: unknown): Record<string, unknown> {
  if (isRecord(callArg) && isRecord(callArg.privateMetadata)) {
    return callArg.privateMetadata;
  }
  return {};
}

async function prepareAcceptedInvite() {
  mockEnv("ENV", "development");
  mockEnv("CLERK_SECRET_KEY", "sk_test_invitation_settlement_fixture");
  const inviter = api.user();
  api.mockClerkOrg(inviter);
  await publicPlanLifecycle(context, inviter).update("active");
  const orgId = inviter.orgId;
  if (!orgId) {
    throw new Error("Expected a workspace member");
  }
  const invitationId = `orginv_${randomUUID()}`;
  const inviteeEmail = `invitee_${randomUUID()}@example.test`;
  const inviteeId = `user_${randomUUID()}`;
  const invitedAt = now();
  context.mocks.clerk.organizations.createOrganizationInvitation.mockResolvedValue(
    { id: invitationId },
  );
  server.use(
    http.get(
      "https://api.clerk.com/v1/organizations/:orgId/invitations/:invitationId",
      () => {
        return HttpResponse.json({
          object: "organization_invitation",
          id: invitationId,
          organization_id: orgId,
          email_address: inviteeEmail,
          role: "org:member",
          status: "pending",
          expires_at: invitedAt + 86_400_000,
          private_metadata: {},
          public_metadata: {},
          created_at: invitedAt,
          updated_at: invitedAt,
        });
      },
    ),
  );
  await accept(
    orgInviteClient.invite({
      headers: api.authenticate(inviter),
      body: { email: inviteeEmail, role: "member" },
    }),
    [200],
  );
  const lastCall: readonly unknown[] =
    context.mocks.clerk.organizations.createOrganizationInvitation.mock.calls.at(
      -1,
    ) ?? [];
  const privateMetadata = extractPrivateMetadata(lastCall[0]);
  const webhooks = createWebhookCallbackApi(context);
  webhooks.configureClerkWebhookSecret();
  const deliverAcceptance = async () => {
    webhooks.verifyNextClerkWebhook({
      type: "organizationInvitation.accepted",
      data: {
        id: invitationId,
        organization_id: orgId,
        user_id: inviteeId,
        email_address: inviteeEmail,
        updated_at: now(),
        private_metadata: privateMetadata,
      },
    });
    await webhooks.requestClerkWebhook("{}", {}, [200]);
    await flushWaitUntilForTest();
  };
  await deliverAcceptance();
  return { inviter, deliverAcceptance };
}

describe("Marketing reward settlement", () => {
  afterEach(() => {
    clearMockNow();
  });

  it("marketing-reward-settlement-007 (1/2) captures a signed acceptance for the original inviter and leaves bonus credits unchanged", async () => {
    const { inviter } = await prepareAcceptedInvite();

    const [progress, balance] = await Promise.all([
      taskProgress(context, inviter, "invite"),
      accept(creditsClient.get({ headers: api.authenticate(inviter) }), [200]),
    ]);
    expect(progress).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
      pendingCount: 0,
    });
    expect(balance.body.bonusCredits).toBe(0);
  });

  it("marketing-reward-settlement-007 (2/2) keeps invite completion idempotent on webhook replay", async () => {
    const { inviter, deliverAcceptance } = await prepareAcceptedInvite();
    const first = await taskProgress(context, inviter, "invite");

    await deliverAcceptance();
    const repeat = await taskProgress(context, inviter, "invite");

    expect(repeat).toStrictEqual(first);
    expect(repeat).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
      pendingCount: 0,
    });
  });
});
