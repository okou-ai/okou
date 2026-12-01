import { randomUUID } from "node:crypto";
import { phoneUseContract } from "@okouai/api-contracts/contracts/phone-use";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { phoneUseRoutes } from "../phone-use";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();

function agent(token: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return { authorization: `Bearer ${token}` };
}

test(
  "pf-270 guides an issued Run without Phone Use permission to start a new Remote Devices Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const { actor } = owner;
    if (!actor.orgId) {
      throw new Error("Expected a workspace for the Phone Use preference");
    }
    const user = { ...actor, orgId: actor.orgId };
    owner.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(context, user, {
      [FeatureSwitchKey.PhoneUse]: true,
      [FeatureSwitchKey.RemoteDevices]: false,
    });
    const run = await owner.sendChatRun(actor, {
      prompt: "Review my saved phone",
    });
    const input = await owner.executionInput(run.runId);
    await updateFeatureSwitchesForUser(context, user, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    const result = await accept(
      setupApp({ context, routes: phoneUseRoutes })(phoneUseContract).create({
        headers: agent(okouTokenFromExecution(input)),
        body: { id: randomUUID(), action: { kind: "observe" } },
      }),
      [403],
    );
    expect(result.body.error.message).toBe(
      "Start a new Run to use Phone Use with Remote Devices.",
    );
  },
);
