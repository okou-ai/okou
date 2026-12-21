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
import { flushWaitUntilForTest } from "../../context/wait-until";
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

async function signedArchiveOwner(
  initialClock = Date.parse("2026-12-10T01:00:00.000Z"),
) {
  const namespace = randomUUID().slice(0, 8);
  mockR2BundleSigning();
  mockEnv("R2_USER_STORAGES_BUCKET_NAME", `test-storage-cache-${namespace}`);
  let clock = initialClock;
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
      await flushWaitUntilForTest();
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
      await flushWaitUntilForTest();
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
      await flushWaitUntilForTest();
      return execution.startupInputs.contentBundles;
    });
  }
  return {
    actor,
    namespace,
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
  const name = `release-workflow-${scene.namespace}`;
  createRouteMocks(context).clerk.session(
    scene.actor.userId,
    scene.actor.orgId,
    scene.actor.orgRole,
  );
  await accept(
    workflows.create({
      headers: { authorization: "Bearer clerk-session" },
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
  return name;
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
    const name = await publishWorkflow(scene);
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
  "storage-presigned-url-cache-009 gives a Workflow a two-day link that survives Run cancellation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const name = await publishWorkflow(scene);
    const first = await scene.start("Draft the release update");
    const { downloadUrl } = workflowSkill(
      name,
      first.startupInputs.contentBundles,
    ).bundle;
    expect(new URL(downloadUrl).searchParams.get("X-Amz-Expires")).toBe(
      "172800",
    );
    await scene.cancel(first);
    await expect(
      runs.readThreadRunOutcome(scene.actor, threadOf(first), first.runId),
    ).resolves.toMatchObject({
      status: "cancelled",
    });

    const second = await scene.start(
      "Draft the same update after cancellation",
    );
    expect(
      workflowSkill(name, second.startupInputs.contentBundles).bundle
        .downloadUrl,
    ).toBe(downloadUrl);
  },
);

test(
  "storage-presigned-url-cache-010 keeps all Workflow Run bundle links stable for unchanged inputs",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const name = await publishWorkflow(scene);
    const first = await scene.start("Draft a release update");
    await scene.cancel(first);
    const second = await scene.start("Draft another release update");
    await scene.cancel(second);

    const bundles = first.startupInputs.contentBundles;
    const workflow = bundles.skills.find((skill) => {
      return skill.name === name;
    });
    if (!workflow) {
      throw new Error("Expected the published release Workflow in the Runner");
    }
    const files = readExecutionContentBundle(scene.objects, workflow.bundle);
    expect(files.get("reference.md")?.toString()).toBe(
      "The rollout starts Friday.",
    );
    expect(second.startupInputs.contentBundles).toStrictEqual(bundles);
    expect(bundles.skills).toStrictEqual([workflow]);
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
    const name = await publishWorkflow(scene);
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
    expect(
      refreshed.skills.map(({ name: skillName, bundle }) => {
        return {
          name: skillName,
          sha256: bundle.sha256,
          archiveBytes: bundle.archiveBytes,
        };
      }),
    ).toStrictEqual(
      original.skills.map(({ name: skillName, bundle }) => {
        return {
          name: skillName,
          sha256: bundle.sha256,
          archiveBytes: bundle.archiveBytes,
        };
      }),
    );
    expect(refreshed.skills[0]?.bundle.downloadUrl).not.toBe(
      original.skills[0]?.bundle.downloadUrl,
    );
    expect(refreshed.instructions.sha256).toBe(original.instructions.sha256);
    expect(refreshed.instructions.downloadUrl).not.toBe(
      original.instructions.downloadUrl,
    );
    expect(
      new URL(original.instructions.downloadUrl).searchParams.get("X-Amz-Date"),
    ).toBe("20261210T000000Z");
    expect(
      new URL(refreshed.instructions.downloadUrl).searchParams.get(
        "X-Amz-Date",
      ),
    ).toBe("20261211T000000Z");
  },
);

test(
  "storage-presigned-url-cache-014 keeps a queued Run on its Workflow links and gives later Runs the edited package",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const name = `queued-workflow-${scene.namespace}`;
    function headers() {
      createRouteMocks(context).clerk.session(
        scene.actor.userId,
        scene.actor.orgId,
        scene.actor.orgRole,
      );
      return { authorization: "Bearer clerk-session" };
    }
    const created = await accept(
      workflows.create({
        headers: headers(),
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
    const cached = workflowSkill(
      name,
      await scene.sampleSettledBundles("Draft the first release update"),
    );

    await scene.queue("Draft the queued release update");
    await accept(
      setupApp({ context, routes: workflowsRoutes })(
        workflowsDetailContract,
      ).update({
        headers: headers(),
        params: { workflowId: created.body.id },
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
    expect(workflowSkill(name, updated).bundle.sha256).not.toBe(
      cached.bundle.sha256,
    );
    expect(workflowSkill(name, updated).bundle.downloadUrl).not.toBe(
      cached.bundle.downloadUrl,
    );
    expect(following).toStrictEqual(updated);
  },
);
