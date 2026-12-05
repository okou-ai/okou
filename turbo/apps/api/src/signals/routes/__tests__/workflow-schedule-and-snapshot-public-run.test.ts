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
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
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
  async function finish(
    execution: RunnerExecutionInput,
    exitCode: 0 | 1 = 0,
    failureReason: "provider_server_error" | null = "provider_server_error",
  ) {
    await owner.run(async () => {
      await callbacks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode,
          ...(exitCode === 1
            ? {
                error:
                  failureReason === "provider_server_error"
                    ? "Managed provider temporarily unavailable"
                    : "Workflow run failed",
                ...(failureReason ? { failureReason } : {}),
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
  "official-workflows-006 stops a user-created loop schedule after three failed manual runs",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await workflowOwner();
    const schedule = await scene.schedule();

    const first = await schedule.launch();
    await scene.finish(first, 1, null);
    await expect(schedule.read()).resolves.toMatchObject({
      enabled: true,
    });

    const second = await schedule.launch();
    await scene.finish(second, 1, null);
    await expect(schedule.read()).resolves.toMatchObject({
      enabled: true,
    });

    const third = await schedule.launch();
    await scene.finish(third, 1, null);
    await expect(schedule.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
  },
);

test(
  "official-workflows-010 mounts the current published instructions on each new Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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

test(
  "workflow-automations-064 keeps one public Workflow's destinations private to their automation owners",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const workspace = await publicChatActor(context, { tier: "team" });
    const owner = workspace.actor;
    const member = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const memberRun = publicRunOwner(context, member);
    const workflows = createWorkflowsBddApi(context);
    const chat = createChatFilesBddApi(context);
    const clock = new Date(now() + 86_400_000).toISOString();
    const schedule = { type: "once", atTime: clock, timezone: "UTC" } as const;

    function signIn(actor: typeof owner) {
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      return { authorization: "Bearer clerk-session" };
    }

    async function createSchedule(workflowId: string) {
      return await accept(
        automations.create({
          headers: { authorization: "Bearer clerk-session" },
          params: { workflowId },
          body: { kind: "schedule", schedule },
        }),
        [201],
      );
    }

    async function runNow(id: string) {
      return await accept(
        automations.run({
          headers: { authorization: "Bearer clerk-session" },
          params: { id },
        }),
        [201],
      );
    }

    const [release, roadmap] = await Promise.all([
      workflows.createWorkflow(owner, {
        name: `release-${randomUUID().slice(0, 8)}`,
        visibility: "public",
      }),
      workflows.createWorkflow(owner, {
        name: `roadmap-${randomUUID().slice(0, 8)}`,
      }),
    ]);
    const baseline = await chat.requestThreadEvents(owner, {}, [200]);
    if (baseline.status !== 200) {
      throw new Error(
        "Expected the owner's Chat lifecycle before the schedules",
      );
    }
    const cursor = baseline.body.events.at(-1)?.seqId;
    const afterSetup = cursor === undefined ? {} : { sinceSeqId: cursor };
    signIn(owner);
    const [first, second] = await Promise.all([
      createSchedule(release),
      createSchedule(roadmap),
    ]);
    const [firstLaunch, secondLaunch] = await Promise.all([
      runNow(first.body.id),
      runNow(second.body.id),
    ]);
    const destinations = [
      firstLaunch.body.chatThreadId,
      secondLaunch.body.chatThreadId,
    ];
    expect(new Set(destinations).size).toBe(2);
    await flushWaitUntilForTest();
    const ownerExecutions = runs
      .receivedDispatches(workspace.runnerGroup)
      .map(({ executionContext }) => {
        workspace.rememberExecution(
          executionContext.runId,
          executionContext.sandboxToken,
        );
        return executionContext;
      });
    expect(ownerExecutions.map(sameThread).sort()).toStrictEqual(
      [...destinations].sort(),
    );
    const ownerEvents = await chat.requestThreadEvents(
      owner,
      afterSetup,
      [200],
    );
    if (ownerEvents.status !== 200) {
      throw new Error(
        "Expected both of the owner's Chats to appear in the lifecycle",
      );
    }
    expect(
      ownerEvents.body.events
        .flatMap((event) => {
          return event.kind === "created" ? [event.chatThreadId] : [];
        })
        .sort(),
    ).toStrictEqual([...destinations].sort());

    await bdd.completeOnboarding(member);
    await runs.ensurePersonalSubscriptionModel(member);
    const memberHeaders = signIn(member);
    const own = await createSchedule(release);
    const { body: ownLaunch } = await runNow(own.body.id);
    await flushWaitUntilForTest();
    const execution = runs
      .receivedDispatches(workspace.runnerGroup)
      .find(({ executionContext }) => {
        return sameThread(executionContext) === ownLaunch.chatThreadId;
      })?.executionContext;
    if (!execution) {
      throw new Error("Expected a real dispatch to the member's separate Chat");
    }
    memberRun.rememberExecution(execution.runId, execution.sandboxToken);
    expect(destinations).not.toContain(ownLaunch.chatThreadId);

    const [history, lifecycle, privateChat] = await Promise.all([
      accept(
        detail.runHistory({
          headers: memberHeaders,
          params: { workflowId: release },
          query: {},
        }),
        [200],
      ),
      chat.requestThreadEvents(member, {}, [200]),
      chat.requestReadThreadMetadata(
        member,
        firstLaunch.body.chatThreadId,
        [404],
      ),
    ]);
    expect(history.body).toStrictEqual({ runs: [], nextCursor: null });
    if (lifecycle.status !== 200) {
      throw new Error("Expected the member's new Chat lifecycle");
    }
    expect(
      lifecycle.body.events.filter(({ kind }) => {
        return kind === "created";
      }),
    ).toMatchObject([{ chatThreadId: ownLaunch.chatThreadId, seqId: 1 }]);
    expect(privateChat.status).toBe(404);

    await workflows.demoteWorkflow(owner, release);
    signIn(member);
    await Promise.all([
      accept(
        detail.runHistory({
          headers: memberHeaders,
          params: { workflowId: release },
          query: {},
        }),
        [404],
      ),
      accept(
        automations.run({
          headers: memberHeaders,
          params: { id: own.body.id },
        }),
        [404],
      ),
    ]);
    await expect(
      chat.requestThreadEvents(owner, afterSetup, [200]),
    ).resolves.toMatchObject({
      body: { events: ownerEvents.body.events },
    });
  },
);
