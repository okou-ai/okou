import { taskProgress } from "./helpers/get-started-progress";
import { randomUUID } from "node:crypto";
import { marketingRewardSettlementContract } from "@okouai/api-contracts/contracts/marketing-reward-settlement";

import { expect, test, vi } from "vitest";
import { Webhook } from "svix";
import { object, uuid } from "zod";
import { orgInviteContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { webhookClerkContract } from "@okouai/api-contracts/contracts/webhooks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";

import { marketingRewardSettlementRoutes } from "../marketing-reward-settlement";
import { createBddApi } from "./helpers/api-bdd";

import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

import { campaignRequest } from "./helpers/marketing-reward-consumer";

import { orgInviteRoutes } from "../org-invite";
import { webhooksClerkRoutes } from "../webhooks-clerk";

const context = testContext();
const mocks = createRouteMocks(context);
const bdd = createBddApi(context);
const secret = "marketing-financial-service-1234567890123456789012345";
const headers = Object.freeze({ authorization: `Bearer ${secret}` });

function client() {
  mockEnv("MARKETING_REWARDS_SETTLEMENT_SECRET", secret);
  return setupApp({ context, routes: marketingRewardSettlementRoutes })(
    marketingRewardSettlementContract,
  );
}

function missingIntent() {
  const userId = `user_${randomUUID()}`;
  return campaignRequest({
    version: 1,
    environment: "development",
    policy: "get-started-v1",
    sourceEventId: randomUUID(),
    questKey: "connector",
    sourceKey: "builtin:github",
    rewardKey: `connector:${userId}:builtin:github`,
    orgId: `org_${randomUUID()}`,
    actorUserId: userId,
    beneficiaryUserId: userId,
    rewardTarget: "user",
    rewardAmount: 100,
    completedAt: "2026-11-17T04:00:00.000Z",
  });
}

test("authenticates the dedicated financial capability and binds the immutable environment and terms before settling", async () => {
  const api = client();
  const body = missingIntent();
  for (const credential of [
    "clerk-session",
    "test-cron-secret",
    "read-only-receipt-secret",
    "source-intake-secret",
  ]) {
    const result = await api.settle({
      body,
      headers: { authorization: `Bearer ${credential}` },
    });
    expect(result.status).toBe(401);
    expect(result.headers.get("cache-control")).toBe("no-store");
  }
  expect((await api.settle({ body, headers })).status).toBe(404);
  expect(
    (await api.settle({ body: { ...body, orgId: "forged-org" }, headers }))
      .status,
  ).toBe(409);
  expect(
    (
      await api.settle({
        body: campaignRequest({ ...body, environment: "production" }),
        headers,
      })
    ).status,
  ).toBe(409);
  mockEnv("MARKETING_REWARDS_SETTLEMENT_SECRET", undefined);
  const disabled = await api.settle({ body, headers });
  expect(disabled.status).toBe(503);
  expect(disabled.headers.get("cache-control")).toBe("no-store");
});

async function acceptInvitation(
  actor: ReturnType<typeof bdd.user>,
  inviteeUserId: string,
) {
  mocks.clerk.session(actor.userId, actor.orgId);
  const signingSecret = `whsec_${Buffer.from("marketing-acceptance-test-secret").toString("base64")}`;
  mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", signingSecret);
  const sdk = await vi.importActual<typeof import("@clerk/backend/webhooks")>(
    "@clerk/backend/webhooks",
  );
  context.mocks.clerk.verifyWebhook.mockImplementation((request: unknown) => {
    if (!(request instanceof Request)) {
      throw new Error("Expected webhook Request");
    }
    return sdk.verifyWebhook(request, { signingSecret });
  });
  const invitationId = `inv_${randomUUID()}`;
  let claimId: string | undefined;
  context.mocks.clerk.organizations.createOrganizationInvitation.mockImplementationOnce(
    (input: unknown) => {
      claimId = object({
        privateMetadata: object({ getStartedClaimId: uuid() }),
      }).parse(input).privateMetadata.getStartedClaimId;
      return Promise.resolve({ id: invitationId });
    },
  );
  await accept(
    setupApp({ context, routes: orgInviteRoutes })(orgInviteContract).invite({
      headers: { authorization: "Bearer clerk-session" },
      body: { email: `${randomUUID()}@example.com`, role: "member" },
    }),
    [200],
  );
  if (!claimId) {
    throw new Error("Expected server-attributed invitation");
  }
  const body = JSON.stringify({
    type: "organizationInvitation.accepted",
    data: {
      id: invitationId,
      organization_id: actor.orgId,
      user_id: inviteeUserId,
      email_address: `${inviteeUserId}@example.com`,
      updated_at: nowDate().getTime(),
      private_metadata: { getStartedClaimId: claimId },
    },
  });
  const id = randomUUID();
  const at = nowDate();
  await accept(
    setupApp({ context, routes: webhooksClerkRoutes })(
      webhookClerkContract,
    ).post({
      body,
      extraHeaders: {
        "svix-id": id,
        "svix-timestamp": String(Math.floor(at.getTime() / 1000)),
        "svix-signature": new Webhook(signingSecret).sign(id, at, body),
      },
    }),
    [200],
  );
  await flushWaitUntilForTest();
}
test("records a signed acceptance for the inviter and leaves the member balance unchanged", async () => {
  const actor = bdd.user();
  await bdd.completeOnboarding(actor);
  await publicPlanLifecycle(context, actor).update("active");
  const inviteeUserId = "user_" + randomUUID();
  await acceptInvitation(actor, inviteeUserId);
  await expect(taskProgress(context, actor, "invite")).resolves.toMatchObject({
    completedCount: 1,
    claimedCount: 0,
    pendingCount: 0,
    earnedCredits: 0,
  });
});
