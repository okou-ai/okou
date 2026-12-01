import { randomUUID } from "node:crypto";
import {
  workflowAutomationsContract,
  workflowsCollectionContract,
  workflowsDetailContract,
  type WorkflowUpdateRequest,
} from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const automations = setupApp({ context, routes: workflowAutomationsRoutes })(
  workflowAutomationsContract,
);
const collection = setupApp({ context, routes: workflowsRoutes })(
  workflowsCollectionContract,
);
const detail = setupApp({ context, routes: workflowsRoutes })(
  workflowsDetailContract,
);

function timeAt(minute: number) {
  mockNow(Date.parse("2030-01-01T00:00:00.000Z") + minute * 60_000);
}

function sameThread(execution: RunnerExecutionInput) {
  const id = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!id) {
    throw new Error("Expected a thread-linked workflow execution");
  }
  return id;
}

async function workflowOwner() {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const { objects } = installWorkflowVolumeS3Fixture(context);
  function session() {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }
  async function workflow(
    instruction: string,
    files: { path: string; content: string }[] = [],
  ) {
    const name = `release-${randomUUID().slice(0, 8)}`;
    const response = await accept(
      collection.create({
        headers: session(),
        body: { name, instruction, files, visibility: "public" },
      }),
      [201],
    );
    return { name, id: response.body.id };
  }
  async function edit(workflowId: string, body: WorkflowUpdateRequest) {
    await accept(
      detail.update({ headers: session(), params: { workflowId }, body }),
      [200],
    );
  }
  async function next() {
    return await owner.run(async () => {
      const execution = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      return execution;
    });
  }
  async function start(prompt: string) {
    const request = await owner.sendChatRun(actor, { prompt });
    return await owner.executionInput(request.runId);
  }
  async function finish(execution: RunnerExecutionInput, exitCode: 0 | 1 = 0) {
    await owner.run(async () => {
      await callbacks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode,
          ...(exitCode === 1
            ? {
                error: "Managed provider temporarily unavailable",
                failureReason: "provider_server_error",
              }
            : {
                completion: {
                  cliAgentType: "claude-code",
                  cliAgentSessionId: `workflow-${execution.runId}`,
                  cliAgentSessionHistoryDisposition: "native_only",
                },
              }),
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
    });
  }
  function skill(execution: RunnerExecutionInput, name: string) {
    const entry = execution.startupInputs.contentBundles.skills.find(
      (choice) => {
        return choice.name === name;
      },
    );
    if (!entry) {
      throw new Error(`Execution did not include Workflow ${name}`);
    }
    const files = readExecutionContentBundle(objects, entry.bundle);
    return {
      ...entry.bundle,
      file(path: string) {
        return files.get(path)?.toString("utf8");
      },
    };
  }
  async function schedule() {
    await bdd.updateUserTimezone(actor, "UTC");
    const { id: workflowId } = await workflow(
      "Prepare the next release report.",
    );
    const created = await accept(
      automations.create({
        headers: session(),
        params: { workflowId },
        body: {
          kind: "schedule",
          schedule: { type: "loop", intervalSeconds: 600 },
        },
      }),
      [201],
    );
    const params = { id: created.body.id };
    return {
      async launch() {
        await runs.heartbeatRunner(owner.runnerGroup);
        const response = await accept(
          automations.run({ headers: session(), params }),
          [201],
        );
        expect(response.body.runId).toBeNull();
        await flushWaitUntilForTest();
        const execution = await next();
        expect(sameThread(execution)).toBe(response.body.chatThreadId);
        return execution;
      },
      async cron() {
        return (
          await accept(
            automations.update({
              headers: session(),
              params,
              body: {
                schedule: {
                  type: "cron",
                  cronExpression: "*/5 * * * *",
                  timezone: "UTC",
                },
              },
            }),
            [200],
          )
        ).body;
      },
      async read() {
        return (
          await accept(automations.get({ headers: session(), params }), [200])
        ).body;
      },
    };
  }
  return {
    actor,
    owner,
    objects,
    workflow,
    edit,
    next,
    start,
    finish,
    skill,
    schedule,
  };
}

test(
  "official-workflows-005 keeps the edited cron recurrence after the in-flight automation finishes",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    timeAt(0);
    const scene = await workflowOwner();
    const schedule = await scene.schedule();
    const run = await schedule.launch();
    expect(run.cliAgentType).toBe("claude-code");
    timeAt(10);
    const configured = {
      type: "cron",
      cronExpression: "*/5 * * * *",
      timezone: "UTC",
    };
    await expect(schedule.cron()).resolves.toMatchObject({
      schedule: configured,
      nextRunAt: "2030-01-01T00:15:00.000Z",
    });
    timeAt(16);
    await scene.finish(run);
    await expect(schedule.read()).resolves.toMatchObject({
      enabled: true,
      schedule: configured,
      nextRunAt: "2030-01-01T00:20:00.000Z",
    });
  },
);

test(
  "official-workflows-010 mounts the current published instructions on each new Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await workflowOwner();
    const review = await scene.workflow("Review the staging rollout.");
    const report = await scene.workflow("Write deployment status.");
    const first = await scene.start("Review the release.");
    await scene.edit(review.id, {
      instruction: "Review the production rollout.",
    });
    await scene.finish(first, 1);
    const second = await scene.start("Review the new release.");
    expect(scene.skill(first, review.name).file("SKILL.md")).toContain(
      "Review the staging rollout.",
    );
    expect(scene.skill(second, review.name).file("SKILL.md")).toContain(
      "Review the production rollout.",
    );
    const firstReport = scene.skill(first, report.name);
    const secondReport = scene.skill(second, report.name);
    expect(secondReport.file("SKILL.md")).toContain("Write deployment status.");
    expect(secondReport.sha256).toBe(firstReport.sha256);
    expect(second.startupInputs.contentBundles.skills).toHaveLength(
      first.startupInputs.contentBundles.skills.length,
    );
    await scene.finish(second, 1);
  },
);

test(
  "official-workflows-011 launches a workflow from a Run and preserves the caller’s conversation reference",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await workflowOwner();
    const workflow = await scene.workflow("Prepare a release handoff.");
    const sent = await scene.owner.sendChatRun(scene.actor, {
      prompt: "Coordinate the release.",
    });
    const source = await scene.next();
    expect(source.runId).toBe(sent.runId);
    const request = await accept(
      detail.run({
        headers: { authorization: `Bearer ${okouTokenFromExecution(source)}` },
        extraHeaders: { origin: "https://app.okou.ai" },
        params: { workflowId: workflow.id },
      }),
      [200],
    );
    expect(request.body.runId).toBeNull();
    expect(request.body.chatThreadId).not.toBe(sent.threadId);
    await flushWaitUntilForTest();
    const launched = await scene.next();
    expect(sameThread(launched)).toBe(request.body.chatThreadId);
    expect(launched.runId).not.toBe(source.runId);
    expect(launched.prompt).toBe(`/${workflow.name}`);
    expect(launched.appendSystemPrompt).toContain(
      `SOURCE_RUN_ID: ${source.runId}`,
    );
    expect(launched.appendSystemPrompt).toContain(
      `SOURCE_THREAD_ID: ${sent.threadId}`,
    );
  },
);

test(
  "workflow-execution-distribution-001 (1/2) mounts dispatch-time documents for a queued Claude workflow",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await workflowOwner();
    await bdd.updatePersonalInstructions(
      scene.actor,
      "Escalate production rollout risks.",
    );
    const review = await scene.workflow("Initial workflow", [
      { path: "reference.md", content: "old attachment" },
    ]);
    const waiting = await scene.owner.queueChatRun(scene.actor, {
      prompt: `/${review.name} review this deployment`,
    });
    await scene.edit(review.id, {
      instruction: "Updated workflow",
      files: [
        { path: "reference.md", content: "new attachment" },
        { path: "资料/说明.md", content: "附件内容" },
      ],
    });
    const secondary = await scene.workflow("Record the approver’s decision.");
    const queued = await waiting.launch();
    const admitted = await scene.owner.executionInput(queued.runId);
    expect(admitted.cliAgentType).toBe("claude-code");
    const pinned = scene.skill(admitted, review.name);
    expect(pinned.file("SKILL.md")).toContain("Updated workflow");
    expect(pinned.file("reference.md")).toBe("new attachment");
    expect(pinned.file("资料/说明.md")).toBe("附件内容");
    expect(scene.skill(admitted, secondary.name).file("SKILL.md")).toContain(
      "Record the approver’s decision.",
    );
    const instructions = admitted.startupInputs.contentBundles.instructions;
    if (!instructions) {
      throw new Error("Execution did not include personal Instructions");
    }
    const instructionsFiles = readExecutionContentBundle(
      scene.objects,
      instructions,
    );
    const prompt = [...instructionsFiles.values()]
      .map((bytes) => {
        return bytes.toString("utf8");
      })
      .join("\n");
    expect(prompt).toContain("Escalate production rollout risks.");
    await scene.edit(review.id, {
      instruction: "Later workflow",
      files: [{ path: "reference.md", content: "later attachment" }],
    });
    await scene.finish(admitted);
    expect(scene.skill(admitted, review.name).file("reference.md")).toBe(
      "new attachment",
    );
    expect(scene.skill(admitted, review.name).file("资料/说明.md")).toBe(
      "附件内容",
    );
  },
);

test(
  "workflow-execution-distribution-001 (2/2) includes revised files only in a later Claude Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await workflowOwner();
    const review = await scene.workflow("First workflow", [
      { path: "reference.md", content: "new attachment" },
      { path: "资料/说明.md", content: "附件内容" },
    ]);
    const earlier = await scene.start("Check the initial deployment.");
    const pinned = scene.skill(earlier, review.name);
    expect(pinned.file("reference.md")).toBe("new attachment");
    await scene.edit(review.id, {
      instruction: "Later workflow",
      files: [{ path: "reference.md", content: "later attachment" }],
    });
    await scene.finish(earlier);
    const later = await scene.start("Review the follow-up deployment.");
    const updated = scene.skill(later, review.name);
    expect(updated.sha256).not.toBe(pinned.sha256);
    expect(updated.file("SKILL.md")).toContain("Later workflow");
    expect(updated.file("reference.md")).toBe("later attachment");
    expect(updated.file("资料/说明.md")).toBeUndefined();
  },
);
