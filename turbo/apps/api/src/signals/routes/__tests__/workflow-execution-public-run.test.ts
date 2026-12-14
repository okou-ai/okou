import { randomUUID } from "node:crypto";

import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import type { ExecutionContext } from "@okouai/api-contracts/contracts/runners";
import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { BUILT_IN_SKILLS } from "@okouai/core/built-in-skills";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { workflowsRoutes } from "../workflows";
import { getStartedRoutes } from "../get-started";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { credentials as codexCredentials } from "./helpers/codex-reset-credit-expiry";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const bdd = createBddApi(context);
const runsApi = createRunsApi(context);
const workflowsBdd = createWorkflowsBddApi(context);
const chatApi = createChatFilesBddApi(context);
const webhooksApi = createWebhookCallbackApi(context);
const chatCallbacks = createChatCallbacksApi(context);

const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });

const appFor = setupApp({
  context,
  routes: [
    ...workflowsRoutes,
    ...meModelProvidersUpsertRoutes,
    ...getStartedRoutes,
  ],
});
const workflowDetailApi = appFor(workflowsDetailContract);
const personalProvidersApi = appFor(personalModelProvidersMainContract);

function asUser(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return AUTH_HEADERS;
}

function slug(prefix: string): string {
  return `${prefix}-${randomUUID().slice(0, 8)}`;
}

function installExecutionBoundaries() {
  const storage = installWorkflowVolumeS3Fixture(context);
  runsApi.acceptStorageDownloads();
  runsApi.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  return storage;
}

function skillNames(execution: ExecutionContext): readonly string[] {
  return execution.startupInputs.contentBundles.skills.map((skill) => {
    return skill.name;
  });
}

function readSkillMd(
  objects: ReadonlyMap<string, Buffer>,
  execution: ExecutionContext,
  skillName: string,
): string {
  const entry = execution.startupInputs.contentBundles.skills.find((skill) => {
    return skill.name === skillName;
  });
  if (!entry) {
    throw new Error(`Expected mounted skill ${skillName}`);
  }
  const files = readExecutionContentBundle(objects, entry.bundle);
  const content = files.get("SKILL.md")?.toString("utf8");
  if (content === undefined) {
    throw new Error(`Expected SKILL.md in bundle ${skillName}`);
  }
  return content;
}

function registerRunCleanup(
  actors: () => readonly ApiTestUser[],
  runnerGroup: () => string,
) {
  onTestFinished(async () => {
    await flushWaitUntilForTest();
    const cleanedRunIds = new Set<string>();
    for (let round = 0; round < 5; round++) {
      const dispatches = runsApi.receivedDispatches(runnerGroup());
      let cleanedAny = false;
      for (const envelope of dispatches) {
        const { runId, sandboxToken } = envelope.executionContext;
        if (cleanedRunIds.has(runId)) {
          continue;
        }
        for (const actor of actors()) {
          const cancelled = await runsApi.requestCancelRun(
            actor,
            runId,
            [200, 400, 403, 404],
          );
          if (cancelled.status === 403 || cancelled.status === 404) {
            continue;
          }
          if (cancelled.status === 200) {
            await webhooksApi.requestAgentComplete(
              { runId, exitCode: 1, error: "Cancelled by test cleanup" },
              { authorization: `Bearer ${sandboxToken}` },
              [200],
            );
            await flushWaitUntilForTest();
            cleanedAny = true;
          }
          cleanedRunIds.add(runId);
          break;
        }
      }
      if (!cleanedAny) {
        break;
      }
    }
  });
}

describe("workflow execution public run", () => {
  it(
    "workflows-002 runs a workflow slash command with workflow timing attribution",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor: admin } = await workflowsBdd.setupWorkflowOrg({
        tier: "pro",
      });
      server.use(
        http.get("https://chatgpt.com/backend-api/wham/usage", () => {
          return HttpResponse.json({ plan_type: "pro" });
        }),
      );
      await accept(
        personalProvidersApi.upsert({
          headers: asUser(admin),
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: { CODEX_AUTH_JSON: codexCredentials().raw },
          },
        }),
        [201],
      );
      await runsApi.updateUserModelPreference(admin, "gpt-6-astra");
      installExecutionBoundaries();
      const runnerGroup = await runsApi.configureRunnerGroup();

      registerRunCleanup(
        () => {
          return [admin];
        },
        () => {
          return runnerGroup;
        },
      );

      const workflowId = await workflowsBdd.createWorkflow(admin, {
        name: slug("codex-wf"),
        visibility: "private",
      });
      const prepared = await accept(
        workflowDetailApi.chatThread({
          headers: asUser(admin),
          params: { workflowId },
          body: undefined,
        }),
        [200],
      );
      const threadId = prepared.body.chatThreadId;

      const firstRun = await accept(
        workflowDetailApi.run({
          headers: asUser(admin),
          params: { workflowId },
          body: undefined,
        }),
        [200],
      );
      expect(firstRun.body).toStrictEqual({
        chatThreadId: threadId,
        runId: null,
      });
      await flushWaitUntilForTest();

      const secondRun = await accept(
        workflowDetailApi.run({
          headers: asUser(admin),
          params: { workflowId },
          body: undefined,
        }),
        [200],
      );
      expect(secondRun.body).toStrictEqual({
        chatThreadId: threadId,
        runId: null,
      });
      await flushWaitUntilForTest();

      const events = await workflowsBdd.readThreadEvents(threadId);
      const launchedRuns = events.filter((event) => {
        return event.eventType === "input.prompt" && event.runId !== undefined;
      });
      expect(launchedRuns).toHaveLength(1);
      const firstRunId = launchedRuns[0]?.runId;
      if (!firstRunId) {
        throw new Error("Expected the first workflow run to launch a Run");
      }

      await runsApi.heartbeatRunner(runnerGroup);
      const execution = await runsApi.executionInput(firstRunId);
      expect(execution.cliAgentType).toBe("codex");
      expect(execution.environment?.OPENAI_MODEL).toBe("gpt-6-astra");
      expect(execution.environment?.ANTHROPIC_MODEL).toBeUndefined();

      const getStartedApi = appFor(getStartedContract);
      const before = await accept(
        getStartedApi.status({ headers: asUser(admin) }),
        [200],
      );
      expect(before.body.quests).toContainEqual(
        expect.objectContaining({
          key: "workflow",
          completedCount: 0,
          pendingCount: 2,
          claimedCount: 0,
        }),
      );
      const sandboxHeaders = {
        authorization: `Bearer ${execution.sandboxToken}`,
      };
      await webhooksApi.requestAgentEvents(
        {
          runId: firstRunId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 0,
              message: {
                content: [{ type: "text", text: "Workflow finished" }],
              },
            },
          ],
        },
        sandboxHeaders,
        [200],
      );
      await webhooksApi.requestAgentComplete(
        {
          runId: firstRunId,
          exitCode: 0,
          lastEventSequence: 0,
          completion: {
            cliAgentType: "codex",
            cliAgentSessionId: `wf-task-${firstRunId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        sandboxHeaders,
        [200],
      );
      await flushWaitUntilForTest();
      const after = await accept(
        getStartedApi.status({ headers: asUser(admin) }),
        [200],
      );
      expect(after.body.quests).toContainEqual(
        expect.objectContaining({
          key: "workflow",
          completedCount: 1,
          pendingCount: 1,
          claimedCount: 0,
          earnedCredits: 0,
        }),
      );
    },
  );

  it(
    "workflow-execution-distribution-005 re-evaluates private/public precedence without exposing another member's private Workflow",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor: admin } = await workflowsBdd.setupWorkflowOrg({
        tier: "pro",
      });
      if (!admin.orgId) {
        throw new Error("Expected org-scoped admin");
      }
      const peer = bdd.user({ orgId: admin.orgId, orgRole: "org:member" });
      await bdd.completeOnboarding(peer);
      const storage = installExecutionBoundaries();
      const runnerGroup = await runsApi.configureRunnerGroup();

      registerRunCleanup(
        () => {
          return [admin];
        },
        () => {
          return runnerGroup;
        },
      );

      const sharedName = slug("precedence");
      const peerPrivateName = slug("peer-private");
      await workflowsBdd.createWorkflow(admin, {
        name: sharedName,
        visibility: "public",
        instruction: "public body",
      });
      await workflowsBdd.createWorkflow(peer, {
        name: peerPrivateName,
        visibility: "private",
        instruction: "peer private body",
      });

      const firstRun = await runsApi.createThreadRun(admin, {
        prompt: "Hold the thread while the follow-up waits",
      });
      await runsApi.heartbeatRunner(runnerGroup);
      const firstExec = await runsApi.executionInput(firstRun.runId);

      await chatApi.requestSendEvent(
        admin,
        {
          threadId: firstRun.threadId,
          prompt: "Queued input for precedence re-evaluation",
          clientEventId: randomUUID(),
        },
        [201],
      );

      await workflowsBdd.createWorkflow(admin, {
        name: sharedName,
        visibility: "private",
        instruction: "private body",
      });

      const sandboxHeaders = {
        authorization: `Bearer ${firstExec.sandboxToken}`,
      };
      await webhooksApi.requestAgentEvents(
        {
          runId: firstRun.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 0,
              message: { content: [{ type: "text", text: "First done" }] },
            },
          ],
        },
        sandboxHeaders,
        [200],
      );
      await webhooksApi.requestAgentComplete(
        {
          runId: firstRun.runId,
          exitCode: 0,
          lastEventSequence: 0,
          completion: {
            cliAgentType: "claude-code",
            cliAgentSessionId: `wf-prec-${firstRun.runId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        sandboxHeaders,
        [200],
      );
      await flushWaitUntilForTest();

      const events = await workflowsBdd.readThreadEvents(firstRun.threadId);
      const secondRunId = events.find((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.runId !== undefined &&
          event.runId !== firstRun.runId
        );
      })?.runId;
      if (!secondRunId) {
        throw new Error("Expected queued chat input to launch a second Run");
      }

      await runsApi.heartbeatRunner(runnerGroup);
      const secondExec = await runsApi.executionInput(secondRunId);
      expect(skillNames(secondExec)).toStrictEqual([
        sharedName,
        ...BUILT_IN_SKILLS,
      ]);
      expect(readSkillMd(storage.objects, secondExec, sharedName)).toContain(
        "private body",
      );
    },
  );
});
