import { BUILT_IN_SKILLS } from "@okouai/core/built-in-skills";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { setPaidToolDisabled } from "./helpers/paid-tools";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const callbacks = createWebhookCallbackApi(context);

async function finish(input: RunnerExecutionInput, threadId: string) {
  await callbacks.requestAgentComplete(
    {
      runId: input.runId,
      exitCode: 0,
      completion: {
        cliAgentType: input.cliAgentType,
        cliAgentSessionId: input.piSessionId ?? threadId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${input.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

function namedSkills(input: RunnerExecutionInput) {
  const skills = input.startupInputs.contentBundles.skills;
  return skills.map(({ name, bundle }) => {
    const files = readExecutionContentBundle(new Map(), bundle);
    expect(files.get("SKILL.md")?.byteLength).toBeGreaterThan(0);
    return name;
  });
}

test(
  "cron-sync-skills-005 supplies the ordered and downloadable starter skills to Pi",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const actor = owner.actor;
    // Only Auto runs on Pi; personal subscriptions use their native harness.
    const sent = await owner.sendChatRun(actor, {
      prompt: "Use the starter workflow tools",
      model: null,
    });
    const input = await owner.executionInput(sent.runId);
    expect(input.cliAgentType).toBe("pi");
    expect(namedSkills(input)).toStrictEqual(BUILT_IN_SKILLS);
    await finish(input, sent.threadId);
  },
);

test(
  "cron-sync-skills-006 leaves image generation out of the starter skills after the member disables it",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const actor = owner.actor;
    await setPaidToolDisabled(context, actor, "image-generation", true);

    const sent = await owner.sendChatRun(actor, {
      prompt: "Draft the launch checklist",
    });
    const input = await owner.executionInput(sent.runId);

    expect(namedSkills(input)).toStrictEqual([
      "computer-use",
      "workflow-setup",
    ]);
    await finish(input, sent.threadId);
  },
);

test(
  "cron-sync-skills-007 leaves computer-use out of the starter skills when Remote Devices is off",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const actor = owner.actor;
    if (!actor.orgId) {
      throw new Error("Expected an organization member");
    }
    await updateFeatureSwitchesForUser(
      context,
      { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
      { [FeatureSwitchKey.RemoteDevices]: false },
    );

    const sent = await owner.sendChatRun(actor, {
      prompt: "Draft the launch checklist",
    });
    const input = await owner.executionInput(sent.runId);

    expect(namedSkills(input)).toStrictEqual(["gen", "workflow-setup"]);
    await finish(input, sent.threadId);
  },
);
