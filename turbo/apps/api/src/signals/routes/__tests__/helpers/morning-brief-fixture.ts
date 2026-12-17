import { randomUUID } from "node:crypto";
import { webhookClerkContract } from "@okouai/api-contracts/contracts/webhooks";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { now } from "../../../../lib/time";
import { webhooksClerkRoutes } from "../../webhooks-clerk";
import { morningBriefPreferenceRoutes } from "../../morning-brief-preference";

export interface Member {
  readonly orgId: string;
  readonly userId: string;
}

export function createMorningBriefFixture(context: TestContext) {
  async function deliverOrganizationCreated(member: Member) {
    const data = {
      id: member.orgId,
      createdBy: member.userId,
      createdAt: Date.parse("2026-01-01T00:00:00Z"),
    };
    context.mocks.clerk.verifyWebhook.mockResolvedValue({
      type: "organization.created",
      data,
    });
    await accept(
      setupApp({ context, routes: webhooksClerkRoutes })(
        webhookClerkContract,
      ).post({
        body: JSON.stringify({ type: "organization.created", data }),
        extraHeaders: {
          "svix-id": `msg_${randomUUID()}`,
          "svix-timestamp": String(Math.floor(now() / 1000)),
          "svix-signature": "v1,signed-by-clerk",
        },
      }),
      [200],
    );
  }

  function morningBrief() {
    return setupApp({ context, routes: morningBriefPreferenceRoutes })(
      morningBriefPreferenceContract,
    );
  }

  return { deliverOrganizationCreated, morningBrief };
}
