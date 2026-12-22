import { randomUUID } from "node:crypto";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { workflowsRoutes } from "../workflows";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import {
  mockR2BundleSigning,
  readExecutionContentBundle,
} from "./helpers/execution-content-bundle";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const workflows = setupApp({ context, routes: workflowsRoutes })(
  workflowsCollectionContract,
);

async function signedArchiveOwner() {
  const namespace = randomUUID().slice(0, 8);
  mockR2BundleSigning();
  mockEnv("R2_USER_STORAGES_BUCKET_NAME", `test-storage-cache-${namespace}`);
  let clock = Date.parse("2026-12-10T01:00:00.000Z");
  const owner = await publicChatActor(context, {
    clockTime: () => {
      return clock;
    },
  });
  const { actor } = owner;
  const { objects } = installWorkflowVolumeS3Fixture(context);
  async function start(prompt: string) {
    const run = await owner.sendChatRun(actor, { prompt });
    return await owner.executionInput(run.runId);
  }
  async function cancel(execution: RunnerExecutionInput) {
    await owner.run(async () => {
      await runs.requestCancelRun(actor, execution.runId, [200]);
      await flushApiTasksForTest();
    });
  }
  async function fail(execution: RunnerExecutionInput) {
    await owner.run(async () => {
      await callbacks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          error: "Run could not finish the requested task",
          failureReason: "provider_server_error",
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushApiTasksForTest();
    });
  }
  async function queue(prompt: string) {
    await owner.requestSendEvent(
      actor,
      { prompt, hasTextContent: true },
      [201],
      {},
    );
  }
  async function settleNext() {
    return await owner.run(async () => {
      const execution = await runs.nextReceivedExecution(owner.runnerGroup);
      await runs.requestCancelRun(actor, execution.runId, [200]);
      // Settle this Runner before its credential expires when the clock advances.
      await callbacks.requestAgentComplete(
        { runId: execution.runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushApiTasksForTest();
      return execution.startupInputs.contentBundles;
    });
  }
  return {
    actor,
    headers() {
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      return { authorization: "Bearer clerk-session" };
    },
    objects,
    start,
    cancel,
    fail,
    async sampleSettledBundles(prompt: string) {
      await queue(prompt);
      return await settleNext();
    },
    queue,
    settleNext,
    async advance(milliseconds: number) {
      clock += milliseconds;
      await owner.run(() => {
        return runs.registerDirectRunner(owner.runnerGroup);
      });
    },
  };
}

async function publishWorkflow(
  scene: Awaited<ReturnType<typeof signedArchiveOwner>>,
) {
  const name = `release-workflow-${randomUUID().slice(0, 8)}`;
  const created = await accept(
    workflows.create({
      headers: scene.headers(),
      body: {
        name,
        instruction: "Draft a release update from the attached reference.",
        files: [
          { path: "reference.md", content: "The rollout starts Friday." },
        ],
        visibility: "public",
      },
    }),
    [201],
  );
  return { name, id: created.body.id };
}

function workflowSkill(
  name: string,
  bundles: RunnerExecutionInput["startupInputs"]["contentBundles"],
) {
  const [first] = bundles.skills;
  expect(first?.name).toBe(name);
  if (!first) {
    throw new Error("Expected the Workflow as the first skill bundle");
  }
  return first;
}

function threadOf(execution: RunnerExecutionInput): string {
  const threadId = execution.platformEnvironment.OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the dispatched Run threadId");
  }
  return threadId;
}

test(
  "storage-presigned-url-cache-003 retains the exact Workflow archive after a Run fails",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const { name } = await publishWorkflow(scene);
    const first = await scene.start("Draft the release update");
    const reference = workflowSkill(name, first.startupInputs.contentBundles);
    await scene.fail(first);
    await expect(
      runs.readThreadRunOutcome(scene.actor, threadOf(first), first.runId),
    ).resolves.toMatchObject({
      status: "failed",
    });

    const second = await scene.start("Draft the same update on a fresh Run");
    expect(
      workflowSkill(name, second.startupInputs.contentBundles),
    ).toStrictEqual(reference);
    await scene.fail(second);
  },
);

test(
  "storage-presigned-url-cache-010 preserves two-day Workflow and instruction links after cancellation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const { name } = await publishWorkflow(scene);
    const first = await scene.start("Draft a release update");
    await scene.cancel(first);
    await expect(
      runs.readThreadRunOutcome(scene.actor, threadOf(first), first.runId),
    ).resolves.toMatchObject({ status: "cancelled" });
    const second = await scene.start("Draft another release update");
    await scene.cancel(second);

    const bundles = first.startupInputs.contentBundles;
    const workflow = workflowSkill(name, bundles);
    const files = readExecutionContentBundle(scene.objects, workflow.bundle);
    expect(files.get("reference.md")?.toString()).toBe(
      "The rollout starts Friday.",
    );
    expect(second.startupInputs.contentBundles).toStrictEqual(bundles);
    for (const bundle of [workflow.bundle, bundles.instructions]) {
      expect(
        new URL(bundle.downloadUrl).searchParams.get("X-Amz-Expires"),
      ).toBe("172800");
    }
  },
);

test(
  "storage-presigned-url-cache-012 refreshes Workflow links at the UTC signing boundary",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const { name } = await publishWorkflow(scene);
    const original = await scene.sampleSettledBundles(
      "Draft the first rollout update",
    );
    expect(original.skills).toContainEqual(expect.objectContaining({ name }));
    const hour = 3_600_000;
    await scene.advance(22 * hour);
    await expect(
      scene.sampleSettledBundles("Draft the update in the same bucket"),
    ).resolves.toStrictEqual(original);
    await scene.advance(hour);
    const refreshed = await scene.sampleSettledBundles(
      "Draft another update in the next bucket",
    );
    const before = workflowSkill(name, original).bundle;
    const after = workflowSkill(name, refreshed).bundle;
    for (const [previous, current] of [
      [before, after],
      [original.instructions, refreshed.instructions],
    ] as const) {
      expect(current.sha256).toBe(previous.sha256);
      expect(current.archiveBytes).toBe(previous.archiveBytes);
      expect(new URL(previous.downloadUrl).searchParams.get("X-Amz-Date")).toBe(
        "20261210T000000Z",
      );
      expect(new URL(current.downloadUrl).searchParams.get("X-Amz-Date")).toBe(
        "20261211T000000Z",
      );
    }
  },
);

test(
  "storage-presigned-url-cache-014 keeps a queued Run on its Workflow links and gives later Runs the edited package",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const { name, id } = await publishWorkflow(scene);
    const cached = workflowSkill(
      name,
      await scene.sampleSettledBundles("Draft the first release update"),
    );

    await scene.queue("Draft the queued release update");
    await accept(
      setupApp({ context, routes: workflowsRoutes })(
        workflowsDetailContract,
      ).update({
        headers: scene.headers(),
        params: { workflowId: id },
        body: { instruction: "# Updated Workflow package" },
      }),
      [200],
    );
    const queued = workflowSkill(name, await scene.settleNext());
    const updated = await scene.sampleSettledBundles(
      "Draft the next release update",
    );
    const following = await scene.sampleSettledBundles(
      "Draft the following release update",
    );

    expect(queued).toStrictEqual(cached);
    const files = readExecutionContentBundle(
      scene.objects,
      workflowSkill(name, updated).bundle,
    );
    expect(files.get("SKILL.md")?.toString()).toContain(
      "# Updated Workflow package",
    );
    expect(following).toStrictEqual(updated);
  },
);
