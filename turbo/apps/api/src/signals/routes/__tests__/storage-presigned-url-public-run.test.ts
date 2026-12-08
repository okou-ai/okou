import { randomUUID } from "node:crypto";
import { GetObjectCommand } from "@aws-sdk/client-s3";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { workflowsRoutes } from "../workflows";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import type { RunnerExecutionInput } from "./helpers/chat-events-fixture";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { publicChatActor } from "./helpers/public-chat-actor";
import { readPublishedArchive } from "./helpers/published-archive";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const connectors = createConnectorBddApi(context);
const workflows = setupApp({ context, routes: workflowsRoutes })(
  workflowsCollectionContract,
);

function installSigner() {
  const issued = new Map<string, string[]>();
  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client, command, signing) => {
      const original = apiTestS3PresignedUrl(command);
      if (!(command instanceof GetObjectCommand) || !command.input.Key) {
        return Promise.resolve(original);
      }
      if (
        typeof signing !== "object" ||
        signing === null ||
        !("expiresIn" in signing) ||
        typeof signing.expiresIn !== "number"
      ) {
        throw new Error(
          "Expected the storage provider's expiration in seconds",
        );
      }
      const key = command.input.Key;
      const signatures = issued.get(key) ?? [];
      const url = new URL(original);
      url.searchParams.set("sig", randomUUID());
      url.searchParams.set("X-Amz-Expires", String(signing.expiresIn));
      signatures.push(url.href);
      issued.set(key, signatures);
      return Promise.resolve(url.href);
    },
  );
  return issued;
}

async function signedArchiveOwner(initialClock = now()) {
  const namespace = randomUUID().slice(0, 8);
  mockEnv("R2_USER_STORAGES_BUCKET_NAME", `test-storage-cache-${namespace}`);
  let clock = initialClock;
  let connectorId: string | undefined;
  const owner = await publicChatActor(context, {
    clockTime: () => {
      return clock;
    },
    beforeWorkspaceCleanup: async (actor) => {
      if (connectorId) {
        await connectors.deleteCustomConnector(actor, connectorId);
      }
    },
  });
  const { actor } = owner;
  const { objects } = installWorkflowVolumeS3Fixture(context);
  const issued = installSigner();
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
  async function publishConnector() {
    const startWrite = context.mocks.s3.send.mock.calls.length;
    const connector = await owner.run(() => {
      return connectors.createCustomConnector(actor, {
        displayName: `Release catalog ${namespace}`,
        prefixTemplates: [`https://catalog-${namespace}.example.test/api/`],
        fields: [
          { key: "token", label: "Token", kind: "secret", required: true },
        ],
        headerInjections: [
          { name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" },
        ],
        queryInjections: [],
        authMode: "manual",
        skillMarkdown: `Use the release catalog ${namespace} to find release notes.`,
      });
    });
    connectorId = connector.id;
    const archive = readPublishedArchive(context, startWrite);
    const name = `custom-${connector.slug.slice(1, 49)}-${connector.id.replaceAll("-", "").slice(0, 8)}`;
    const account = await owner.run(() => {
      return connectors.setCustomConnectorValues(actor, connector.id, [
        { key: "token", kind: "secret", value: "release-catalog-test-token" },
      ]);
    });
    return {
      key: `bundles/v1/${archive.sha256}.tar.gz`,
      skill(execution: RunnerExecutionInput) {
        const mounts = execution.startupInputs.contentBundles.skills.filter(
          (entry) => {
            return entry.name === name;
          },
        );
        expect(mounts).toHaveLength(1);
        expect(execution.connectorRuntimeTargets).toContainEqual(
          expect.objectContaining({
            kind: "custom",
            customConnectorId: connector.id,
            sourceId: account.connectionId,
          }),
        );
        const [mount] = mounts;
        if (!mount) {
          throw new Error("Expected the connected catalog skill in the Runner");
        }
        expect(mount.bundle).toMatchObject(archive);
        return mount;
      },
    };
  }
  return {
    actor,
    namespace,
    objects,
    issued,
    start,
    cancel,
    fail,
    publishConnector,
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

function threadOf(execution: RunnerExecutionInput): string {
  const threadId = execution.platformEnvironment.OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the dispatched Run threadId");
  }
  return threadId;
}

test(
  "storage-presigned-url-cache-003 retains the exact connected skill archive after a Run fails",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const connector = await scene.publishConnector();
    const first = await scene.start("Read the release catalog");
    const reference = connector.skill(first);
    await scene.fail(first);
    await expect(
      runs.readThreadRunOutcome(scene.actor, threadOf(first), first.runId),
    ).resolves.toMatchObject({
      status: "failed",
    });

    const second = await scene.start("Read the same catalog on a fresh Run");
    expect(connector.skill(second)).toStrictEqual(reference);
    await scene.fail(second);
    expect(scene.issued.get(connector.key)).toStrictEqual([
      reference.bundle.downloadUrl,
    ]);
  },
);

test(
  "storage-presigned-url-cache-008 refreshes a hard-expired link for the same connected skill",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const connector = await scene.publishConnector();
    const first = await scene.start("Read the current release catalog");
    const reference = connector.skill(first);
    await scene.fail(first);

    await scene.advance(172_800_000 + 60_000);
    const second = await scene.start("Read the catalog after its link expires");
    const refreshed = connector.skill(second);
    expect(refreshed.bundle.downloadUrl).not.toBe(reference.bundle.downloadUrl);
    expect(refreshed).toStrictEqual({
      ...reference,
      bundle: {
        ...reference.bundle,
        downloadUrl: refreshed.bundle.downloadUrl,
      },
    });
    expect(scene.issued.get(connector.key)).toStrictEqual([
      reference.bundle.downloadUrl,
      refreshed.bundle.downloadUrl,
    ]);
  },
);

test(
  "storage-presigned-url-cache-009 gives a connected skill a two-day link that survives Run cancellation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await signedArchiveOwner();
    const connector = await scene.publishConnector();
    const first = await scene.start("Read the release catalog");
    const { downloadUrl } = connector.skill(first).bundle;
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
      "Read the same catalog after cancellation",
    );
    expect(connector.skill(second).bundle.downloadUrl).toBe(downloadUrl);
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
    expect(bundles.skills).toHaveLength(4);
    for (const bundle of [
      ...bundles.skills.map((skill) => {
        return skill.bundle;
      }),
      bundles.instructions,
    ]) {
      expect(
        new URL(bundle.downloadUrl).searchParams.get("X-Amz-Expires"),
      ).toBe("172800");
    }
  },
);

test(
  "storage-presigned-url-cache-012 refreshes expired Workflow links without extending the lifetime on a prior cache hit",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const secondMs = 1000;
    const scene = await signedArchiveOwner(
      Math.floor(now() / secondMs) * secondMs,
    );
    const name = await publishWorkflow(scene);
    const original = await scene.sampleSettledBundles(
      "Draft the first rollout update",
    );
    expect(original.skills).toContainEqual(expect.objectContaining({ name }));
    const hour = 3_600_000;
    await scene.advance(43 * hour);
    await expect(
      scene.sampleSettledBundles("Draft the update before expiry"),
    ).resolves.toStrictEqual(original);
    await scene.advance(6 * hour + secondMs);
    const refreshed = await scene.sampleSettledBundles(
      "Draft another update after expiry",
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
    function workflowSkill(
      bundles: RunnerExecutionInput["startupInputs"]["contentBundles"],
    ) {
      const [first] = bundles.skills;
      expect(first?.name).toBe(name);
      if (!first) {
        throw new Error("Expected the Workflow as the first skill bundle");
      }
      return first;
    }
    const cached = workflowSkill(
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
    const queued = workflowSkill(await scene.settleNext());
    const updated = await scene.sampleSettledBundles(
      "Draft the next release update",
    );
    const following = await scene.sampleSettledBundles(
      "Draft the following release update",
    );

    expect(queued).toStrictEqual(cached);
    expect(workflowSkill(updated).bundle.sha256).not.toBe(cached.bundle.sha256);
    expect(workflowSkill(updated).bundle.downloadUrl).not.toBe(
      cached.bundle.downloadUrl,
    );
    expect(following).toStrictEqual(updated);
  },
);
