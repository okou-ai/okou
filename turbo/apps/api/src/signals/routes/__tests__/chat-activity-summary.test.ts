import { threadActivityChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { countPublishedTo } from "./helpers/realtime-publications";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { sandboxNodeRoutes } from "../sandbox-node";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";

import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import {
  chatThreadsContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";

import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createAppWithRoutes } from "../../../app-factory-core";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadActivitySummaryRoutes } from "../chat-threads-activity-summary";
import { chatThreadFollowupRoutes } from "../chat-threads-followup";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";

describe("thread activity summary", () => {
  const context = testContext();
  const webhooks = createWebhookCallbackApi(context);
  const fixture = createChatEventsFixture(context);
  const sandbox = setupAppWithRoutes({ context, routes: sandboxNodeRoutes })(
    nodeTunnelContract,
  );
  const summaryClient = setupAppWithRoutes({
    context,
    routes: chatThreadActivitySummaryRoutes,
  })(chatThreadActivitySummaryContract);
  const followupClient = setupAppWithRoutes({
    context,
    routes: chatThreadFollowupRoutes,
  })(chatThreadFollowupContract);
  const threadsClient = setupAppWithRoutes({
    context,
    routes: chatThreadRoutes,
  })(chatThreadsContract);

  function mockSummaryModel(
    handler: (
      request: ReturnType<typeof openRouterTextRequest>,
    ) => Response | Promise<Response>,
  ) {
    const requests: ReturnType<typeof openRouterTextRequest>[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const parsed = openRouterTextRequest(await request.json());
        const userText =
          parsed.messages.find((entry) => {
            return entry.role === "user";
          })?.content ?? "";
        if (!userText.trimStart().startsWith("{")) {
          return openRouterTextResponse("Launch checklist");
        }
        requests.push(parsed);
        return await handler(parsed);
      }),
    );
    return requests;
  }

  async function startTrackedRun(
    prompt = "Prepare the launch checklist",
    userMessage?: (actor: ApiTestUser) => Promise<UserMessageInputDocument>,
  ) {
    const { actor } = await fixture.entitledNativeChatActor();
    const launched = await fixture.sendChatRun(actor, {
      prompt,
      ...(userMessage ? { userMessage: await userMessage(actor) } : {}),
    });
    const { execution, sandboxHeaders } = await fixture.runExecution(
      launched.runId,
    );
    let settled = false;
    onTestFinished(async () => {
      if (!settled) {
        await fixture.completeChatRunOk(launched.runId, sandboxHeaders);
        await flushWaitUntilForTest();
      }
    });
    return {
      actor,
      threadId: launched.threadId,
      runId: launched.runId,
      execution,
      sandboxHeaders,
      markSettled() {
        settled = true;
      },
    };
  }

  function returnRunnerActivity(
    runId: string,
    entry: {
      readonly name: string;
      readonly callId: string;
      readonly excerpt: string;
    },
  ) {
    server.use(
      http.get(
        `https://:runnerHost/runners/:runnerId/control/runs/${runId}/activity`,
        () => {
          return HttpResponse.json({
            revision: "runner-activity-fixture",
            entries: [{ sequence: 1, index: 0, kind: "tool", ...entry }],
          });
        },
      ),
    );
  }

  async function requestSummary(
    actor: ApiTestUser | null,
    threadId: string,
    runId: string,
    statuses: readonly (200 | 400 | 401 | 403 | 404 | 500)[] = [200],
  ) {
    const headers = actor
      ? fixture.sessionHeaders(actor)
      : (() => {
          context.mocks.clerk.authenticateRequest.mockResolvedValue({
            isAuthenticated: false,
          });
          return {};
        })();
    return await accept(
      summaryClient.summarize({
        headers,
        params: { id: threadId },
        body: { runId },
      }),
      statuses,
    );
  }

  const publisher = setupAppWithRoutes({
    context,
    routes: webhooksAgentCompleteRoutes,
  })(runWebhookContract);
  const entries = [
    {
      sequence: 1,
      index: 0,
      kind: "message" as const,
      callId: "",
      name: "",
      excerpt: "The launch checks passed.",
    },
  ];
  const finalTasks = [
    { id: "check", label: "Verify the launch", status: "completed" },
  ];

  function activityNotifications(run: {
    actor: ApiTestUser;
    threadId: string;
  }) {
    return countPublishedTo(context.mocks, {
      channel: `user-org:${run.actor.userId}:${run.actor.orgId}`,
      topic: threadActivityChangedEvent(run.threadId),
    });
  }

  const liveTasks = [{ id: "check", label: "Checking", status: "inProgress" }];
  async function finishActivityRun(watched = false) {
    const run = await startTrackedRun();
    await updateFeatureSwitchesForUser(
      context,
      { userId: run.actor.userId, orgId: run.actor.orgId! },
      { [FeatureSwitchKey.ChatRunActivity]: true },
    );
    if (watched) {
      let calls = 0;
      server.use(
        http.post(OPENROUTER_URL, () => {
          calls++;
          return openRouterTextResponse(JSON.stringify({ tasks: liveTasks }));
        }),
      );
      const result = await accept(
        publisher.activity({
          headers: {
            authorization: `Bearer ${run.execution.platformEnvironment.OKOU_TOKEN}`,
          },
          body: {
            runId: run.runId,
            entries,
            provisionalActivity: {
              panel: { tasks: [], connectors: ["github"], connections: [] },
            },
          },
        }),
        [200],
      );
      expect(result.body.activity?.panel.tasks).toStrictEqual(liveTasks);
      expect(calls).toBe(1);
      const read = await accept(
        summaryClient.readActivity({
          headers: fixture.sessionHeaders(run.actor),
          params: { id: run.threadId },
        }),
        [200],
      );
      expect(read.body).toStrictEqual({
        runId: run.runId,
        completedAt: null,
        activity: result.body.activity,
      });
      await flushWaitUntilForTest();
      expect(activityNotifications(run)).toBe(1);
    }
    const completed = await webhooks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        completion: {},
        finalActivityFollows: true,
      },
      run.sandboxHeaders,
      [200],
    );
    if (completed.status !== 200) {
      throw new Error("Completion failed");
    }
    const { provisionalActivity } = completed.body;
    run.markSettled();
    await flushWaitUntilForTest();
    return {
      ...run,
      provisionalActivity,
      submit: async () => {
        const response = await accept(
          publisher.activity({
            headers: run.sandboxHeaders,
            body: { runId: run.runId, entries, provisionalActivity },
          }),
          [200],
        );
        return response.body.activity;
      },
      read: async () => {
        const result = await accept(
          summaryClient.readActivity({
            headers: fixture.sessionHeaders(run.actor),
            params: { id: run.threadId },
          }),
          [200],
        );
        return result.body;
      },
    };
  }

  it("returns and stores the same final tasks without a viewer", async () => {
    const run = await finishActivityRun();
    const requests: string[] = [];
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        requests.push(await request.text());
        return openRouterTextResponse(JSON.stringify({ tasks: finalTasks }));
      }),
    );
    const saved = await run.submit();
    await flushWaitUntilForTest();
    expect(activityNotifications(run)).toBe(1);
    expect(saved?.panel.tasks).toStrictEqual(finalTasks);
    expect((await run.read())?.activity).toStrictEqual(saved);
    expect(requests).toHaveLength(1);
    expect(requests[0]).toContain("The launch checks passed.");
    expect(requests[0]).toContain("Prepare the launch checklist");
    await expect(run.read()).resolves.toMatchObject({
      activity: { panel: { tasks: finalTasks } },
    });
  });

  it("discards provisional activity on model failure without retrying or changing run identity", async () => {
    const run = await finishActivityRun(true);
    expect(run.provisionalActivity?.panel.tasks[0]?.status).toBe("inProgress");
    await expect(run.read()).resolves.toMatchObject({
      runId: run.runId,
      activity: null,
    });
    let attempts = 0;
    server.use(
      http.post(OPENROUTER_URL, () => {
        attempts++;
        return new HttpResponse(null, { status: 503 });
      }),
    );
    await run.submit();
    await flushWaitUntilForTest();
    expect(attempts).toBe(1);
    expect(activityNotifications(run)).toBe(2);
    await expect(run.read()).resolves.toMatchObject({
      runId: run.runId,
      activity: null,
    });
  });

  it("saves the live response before completion and replaces it with the final result", async () => {
    const run = await finishActivityRun(true);
    await expect(run.read()).resolves.toMatchObject({ activity: null });
    server.use(
      http.post(OPENROUTER_URL, () => {
        return openRouterTextResponse(JSON.stringify({ tasks: finalTasks }));
      }),
    );
    await run.submit();
    await flushWaitUntilForTest();
    expect((await run.read())?.activity).toStrictEqual({
      panel: { tasks: finalTasks, connectors: ["github"], connections: [] },
    });
  });

  it("does not attach a late summary to the next completed run", async () => {
    const run = await finishActivityRun();
    const next = await fixture.sendChatRun(run.actor, {
      threadId: run.threadId,
      prompt: "Continue the release",
    });
    const execution = await fixture.runExecution(next.runId);
    const started = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    server.use(
      http.post(OPENROUTER_URL, async () => {
        started.resolve();
        await release.promise;
        return openRouterTextResponse(JSON.stringify({ tasks: finalTasks }));
      }),
    );
    const submitted = run.submit();
    await started.promise;
    await fixture.completeChatRunOk(next.runId, execution.sandboxHeaders);
    release.resolve();
    await submitted;
    await flushWaitUntilForTest();
    expect(activityNotifications(run)).toBe(0);
    await expect(run.read()).resolves.toMatchObject({
      runId: next.runId,
      activity: null,
    });
  });

  it.each(["completed", "failed", "cancelled"])(
    "retains only the owner's last activity when a run is %s",
    async (outcome) => {
      const run = await startTrackedRun();
      const read = async (actor: ApiTestUser) => {
        const result = await accept(
          summaryClient.readActivity({
            headers: fixture.sessionHeaders(actor),
            params: { id: run.threadId },
          }),
          [200],
        );
        return result.body;
      };
      await updateFeatureSwitchesForUser(
        context,
        {
          userId: run.actor.userId,
          orgId: run.actor.orgId!,
        },
        { [FeatureSwitchKey.ChatRunActivity]: true },
      );
      const activity = {
        plan: {
          steps: [{ step: "Verify release", status: "inProgress" as const }],
          truncated: false,
        },
        panel: {
          connectors: ["github"],
          connections: [randomUUID()],
          tasks: [],
        },
      };
      const saved = await accept(
        sandbox.saveSandboxActivity({
          headers: {
            authorization: `Bearer ${run.execution.platformEnvironment.OKOU_TOKEN}`,
          },
          body: activity,
        }),
        [200],
      );
      expect(saved.body).toStrictEqual({ saved: true });
      await expect(read(run.actor)).resolves.toBeNull();
      if (outcome === "cancelled") {
        await fixture.cancelChatRun(run.actor, run.runId, run.sandboxHeaders);
      } else if (outcome === "failed") {
        await fixture.failChatRun(
          run.runId,
          run.sandboxHeaders,
          "Release unavailable",
        );
      } else {
        await fixture.completeChatRunOk(run.runId, run.sandboxHeaders);
      }
      run.markSettled();
      await flushWaitUntilForTest();
      await expect(read(run.actor)).resolves.toMatchObject({
        runId: run.runId,
        activity,
      });
      await expect(
        read(
          fixture.bdd.user({ orgId: run.actor.orgId, orgRole: "org:member" }),
        ),
      ).resolves.toBeNull();
      await expect(
        read({ ...run.actor, orgId: `org_${randomUUID()}` }),
      ).resolves.toBeNull();
      if (outcome === "completed") {
        const next = await fixture.sendChatRun(run.actor, {
          threadId: run.threadId,
          prompt: "Continue the release",
        });
        const execution = await fixture.runExecution(next.runId);
        await fixture.completeChatRunOk(next.runId, execution.sandboxHeaders);
        await expect(read(run.actor)).resolves.toMatchObject({
          runId: next.runId,
          activity: null,
        });
      }
    },
  );

  it("returns a scoped task snapshot for the wide chat Beta without forwarding command text", async () => {
    const run = await startTrackedRun();
    await updateFeatureSwitchesForUser(
      context,
      { userId: run.actor.userId, orgId: run.actor.orgId! },
      { [FeatureSwitchKey.ChatRunActivity]: true },
    );
    const tasks = [
      { id: "search", label: "Check release notes", status: "inProgress" },
    ];
    const requests: string[] = [];
    const connectionId = randomUUID();
    let ready = false;
    server.use(
      http.get(
        `https://:runnerHost/runners/:runnerId/control/runs/${run.runId}/activity`,
        () => {
          if (!ready) {
            return HttpResponse.json({ revision: "empty", entries: [] });
          }
          return HttpResponse.json({
            revision: "live-panel",
            entries: [
              {
                sequence: 1,
                index: 0,
                kind: "tool",
                name: "Bash",
                callId: "a",
                excerpt: JSON.stringify({
                  command: "okou slack search private-pattern",
                }),
              },
              {
                sequence: 2,
                index: 0,
                kind: "result",
                name: "",
                callId: "a",
                excerpt: "private-pattern okou discord list",
              },
              {
                sequence: 3,
                index: 0,
                kind: "tool",
                name: "command",
                callId: "codex",
                excerpt: "/bin/bash -lc 'gh pr list --json title'",
              },
              {
                sequence: 4,
                index: 0,
                kind: "tool",
                name: "exec_command",
                callId: "b",
                excerpt: JSON.stringify({
                  cmd: `okou remote exec --connection-id ${connectionId} ls`,
                }),
              },
            ],
          });
        },
      ),
      http.post(
        "https://openrouter.ai/api/v1/chat/completions",
        async ({ request }) => {
          requests.push(await request.text());
          return HttpResponse.json({
            choices: [{ message: { content: JSON.stringify({ tasks }) } }],
          });
        },
      ),
    );
    const headers = {
      authorization: `Bearer ${run.execution.platformEnvironment.OKOU_TOKEN}`,
    };
    const body = { nativePlan: false };
    const empty = await accept(
      sandbox.sandboxActivity({ headers, body }),
      [200],
    );
    expect(empty.body.current).toBeNull();
    expect(requests).toHaveLength(0);
    ready = true;
    const response = await accept(
      sandbox.sandboxActivity({ headers, body }),
      [200],
    );
    const current = response.body.current;
    expect(current?.panel).toStrictEqual({
      tasks,
      connectors: [],
      connections: [],
    });
    expect(requests[0]).toContain("deepseek/deepseek-v4.1-flash-1214");
    expect(requests[0]).not.toContain("private-pattern");
    const unchanged = await accept(
      sandbox.sandboxActivity({
        headers,
        body: { ...body, previous: current ?? undefined },
      }),
      [200],
    );
    expect(unchanged.body.current).toBeNull();
    const native = await accept(
      sandbox.sandboxActivity({ headers, body: { nativePlan: true } }),
      [200],
    );
    expect(native.body.current?.panel.tasks).toStrictEqual([]);
    await accept(
      sandbox.sandboxActivity({
        headers: fixture.sessionHeaders(run.actor),
        body,
      }),
      [403, 401],
    );
    expect(requests).toHaveLength(1);
  });

  it("spends one inference per revision after a native plan clears and respects disabling the Beta", async () => {
    const run = await startTrackedRun();
    const actor = { userId: run.actor.userId, orgId: run.actor.orgId! };
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.ChatRunActivity]: true,
    });
    const headers = {
      authorization: `Bearer ${run.execution.platformEnvironment.OKOU_TOKEN}`,
    };
    let revision = 1;
    let attempts = 0;
    const tasks = [
      { id: "verify", label: "Verify the release", status: "inProgress" },
    ];
    server.use(
      http.get(
        `https://:runnerHost/runners/:runnerId/control/runs/${run.runId}/activity`,
        () => {
          return HttpResponse.json({
            revision: String(revision),
            entries: [
              {
                sequence: revision,
                index: 0,
                kind: "message",
                name: "",
                callId: "",
                excerpt:
                  revision === 1
                    ? "Inspecting the release"
                    : "Checking release notes",
              },
            ],
          });
        },
      ),
      http.post("https://openrouter.ai/api/v1/chat/completions", () => {
        attempts++;
        return HttpResponse.json({
          choices: [
            {
              message: {
                content: attempts === 1 ? "invalid" : JSON.stringify({ tasks }),
              },
            },
          ],
        });
      }),
    );
    const plan = await accept(
      sandbox.sandboxActivity({ headers, body: { nativePlan: true } }),
      [200],
    );
    expect(plan.body.current?.panel.tasks).toStrictEqual([]);
    const failed = await accept(
      sandbox.sandboxActivity({
        headers,
        body: { nativePlan: false, previous: plan.body.current ?? undefined },
      }),
      [200],
    );
    expect(failed.body.current?.panel.tasks).toStrictEqual([]);
    const body = {
      nativePlan: false,
      previous: failed.body.current ?? undefined,
    };
    const unchanged = await accept(
      sandbox.sandboxActivity({ headers, body }),
      [200],
    );
    expect(unchanged.body.current).toBeNull();
    expect(attempts).toBe(1);
    revision++;
    const updated = await accept(
      sandbox.sandboxActivity({ headers, body }),
      [200],
    );
    expect(updated.body.current?.panel.tasks).toStrictEqual(tasks);
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.ChatRunActivity]: false,
    });
    await accept(sandbox.sandboxActivity({ headers, body }), [404]);
    expect(attempts).toBe(2);
  });

  it(
    "chat-activity-summary-004 rejects a superseded run identity before cached or model output",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Preparing the launch checklist");
      });
      const first = await startTrackedRun("Start launch checklist");

      const firstSummary = await requestSummary(
        first.actor,
        first.threadId,
        first.runId,
        [200],
      );
      expect(firstSummary.status).toBe(200);
      if (firstSummary.status !== 200) {
        throw new Error("Expected first summary");
      }
      expect(firstSummary.body.status).toBe("available");

      await fixture.cancelChatRun(
        first.actor,
        first.runId,
        first.sandboxHeaders,
      );
      first.markSettled();

      const second = await fixture.sendChatRun(first.actor, {
        threadId: first.threadId,
        prompt: "Continue the launch checklist",
      });
      const secondExec = await fixture.runExecution(second.runId);
      onTestFinished(async () => {
        await fixture.completeChatRunOk(
          second.runId,
          secondExec.sandboxHeaders,
        );
        await flushWaitUntilForTest();
      });

      const oldSummary = await requestSummary(
        first.actor,
        first.threadId,
        first.runId,
        [200],
      );
      expect(oldSummary.status).toBe(200);
      if (oldSummary.status !== 200) {
        throw new Error("Expected ineligible response for superseded run");
      }
      expect(oldSummary.body).toStrictEqual({
        runId: first.runId,
        status: "ineligible",
        messages: [],
      });

      const newSummary = await requestSummary(
        first.actor,
        first.threadId,
        second.runId,
        [200],
      );
      expect(newSummary.status).toBe(200);
      if (newSummary.status !== 200) {
        throw new Error("Expected available response for new run");
      }
      expect(newSummary.body.runId).toBe(second.runId);
      expect(newSummary.body.status).toBe("available");
      expect(requests).toHaveLength(2);
    },
  );

  it(
    "chat-activity-summary-001 enforces run ownership before cache or model exposure",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Preparing the launch checklist");
      });
      const run = await startTrackedRun();
      const teammate = fixture.bdd.user({
        orgId: run.actor.orgId,
        orgRole: "org:member",
      });
      const ownerInOtherOrg: ApiTestUser = {
        ...run.actor,
        orgId: `org_${randomUUID()}`,
      };

      await requestSummary(teammate, run.threadId, run.runId, [404]);
      await requestSummary(ownerInOtherOrg, run.threadId, run.runId, [404]);
      const unknownRun = await requestSummary(
        run.actor,
        run.threadId,
        randomUUID(),
        [200],
      );
      expect(unknownRun.body).toMatchObject({ status: "ineligible" });
      expect(requests).toHaveLength(0);

      const ownerSummary = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      expect(ownerSummary.status).toBe(200);
      if (ownerSummary.status !== 200) {
        throw new Error("Expected owner summary");
      }
      expect(ownerSummary.body.status).toBe("available");
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-002 returns and caches the complete message batch",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const lines = [
        "Preparing the launch checklist",
        "Reviewing the release evidence",
        "Checking the remaining tasks",
      ];
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse(lines.join("\n"));
      });
      const run = await startTrackedRun();

      const first = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      const second = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );

      expect(first.status).toBe(200);
      expect(second.status).toBe(200);
      if (first.status !== 200 || second.status !== 200) {
        throw new Error("Expected cached summaries");
      }
      expect(first.body).toStrictEqual({
        runId: run.runId,
        status: "available",
        messages: lines.map((text) => {
          return { id: text, text };
        }),
      });
      expect(second.body).toStrictEqual(first.body);
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-003 summarizes live Runner tool activity containing non-PostgreSQL characters",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Preparing the launch checklist");
      });
      const run = await startTrackedRun();
      returnRunnerActivity(run.runId, {
        name: `${"a".repeat(99)}🚀`,
        callId: "call-emoji-🚀",
        excerpt: "echo \u0000 \uD800 release-check",
      });

      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [
                  {
                    type: "tool_use",
                    id: "call-emoji-🚀",
                    name: `${"a".repeat(99)}🚀`,
                    input: {
                      command: "echo \u0000 \uD800 release-check",
                    },
                  },
                ],
              },
            },
          ],
        },
        run.sandboxHeaders,
        [200],
      );

      const summary = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      expect(summary.status).toBe(200);
      if (summary.status !== 200) {
        throw new Error("Expected available summary");
      }
      expect(summary.body).toStrictEqual({
        runId: run.runId,
        status: "available",
        messages: [
          {
            id: "Preparing the launch checklist",
            text: "Preparing the launch checklist",
          },
        ],
      });
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-005 summarizes live Runner tools on demand without writing to thread history",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Preparing the launch checklist");
      });
      const run = await startTrackedRun();
      returnRunnerActivity(run.runId, {
        name: "search",
        callId: "call-search-1",
        excerpt: '{"query":"launch checklist"}',
      });

      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [
                  { type: "text", text: "Checking release artifacts now." },
                  {
                    type: "thinking",
                    thinking: "private-internal-thinking-token",
                  },
                  {
                    type: "tool_use",
                    id: "call-search-1",
                    name: "search",
                    input: {
                      query: "launch checklist",
                      api_key: "secret-api-key-value",
                    },
                  },
                ],
              },
            },
          ],
        },
        run.sandboxHeaders,
        [200],
      );

      // Settle the accepted Chat output before comparing public history.
      await flushWaitUntilForTest();

      const beforeEvents = await fixture.chat.listThreadEvents(
        run.actor,
        run.threadId,
      );
      expect(requests).toHaveLength(0);

      const first = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      const second = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      const afterEvents = await fixture.chat.listThreadEvents(
        run.actor,
        run.threadId,
      );

      expect(first.status).toBe(200);
      expect(second.status).toBe(200);
      if (first.status !== 200 || second.status !== 200) {
        throw new Error("Expected available summaries");
      }
      expect(first.body.status).toBe("available");
      expect(first.body.messages).toStrictEqual([
        {
          id: "Preparing the launch checklist",
          text: "Preparing the launch checklist",
        },
      ]);
      expect(second.body).toStrictEqual(first.body);
      expect(requests).toHaveLength(1);

      const serializedInput = JSON.stringify(requests[0]?.messages);
      expect(serializedInput).toContain("launch checklist");
      expect(serializedInput).toContain("search");
      expect(serializedInput).not.toContain("private-internal-thinking-token");
      expect(serializedInput).not.toContain("secret-api-key-value");
      expect(afterEvents.events).toStrictEqual(beforeEvents.events);
    },
  );

  it(
    "chat-activity-summary-008 shares one claim across concurrent callers",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const modelEntered = createDeferredPromise<void>(context.signal);
      const releaseModel = createDeferredPromise<void>(context.signal);
      onTestFinished(() => {
        if (!releaseModel.settled()) {
          releaseModel.resolve();
        }
      });
      const requests = mockSummaryModel(async () => {
        modelEntered.resolve();
        await releaseModel.promise;
        return openRouterTextResponse("Preparing the requested checklist");
      });
      const run = await startTrackedRun();

      const firstPromise = requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      await modelEntered.promise;

      const [second, third] = await Promise.all([
        requestSummary(run.actor, run.threadId, run.runId, [200]),
        requestSummary(run.actor, run.threadId, run.runId, [200]),
      ]);
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [
                  {
                    type: "tool_use",
                    id: "call-midflight",
                    name: "search",
                    input: { query: "checklist items" },
                  },
                ],
              },
            },
          ],
        },
        run.sandboxHeaders,
        [200],
      );

      releaseModel.resolve();
      const first = await firstPromise;

      expect(second.status).toBe(200);
      expect(third.status).toBe(200);
      expect(first.status).toBe(200);
      if (
        first.status !== 200 ||
        second.status !== 200 ||
        third.status !== 200
      ) {
        throw new Error("Expected summary responses");
      }
      expect(second.body.messages).toStrictEqual([]);
      expect(third.body.messages).toStrictEqual([]);
      expect(first.body.messages[0]?.text).toBe(
        "Preparing the requested checklist",
      );
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-009 discards a completion after cancel and never exposes terminal cache",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const modelEntered = createDeferredPromise<void>(context.signal);
      const releaseModel = createDeferredPromise<void>(context.signal);
      onTestFinished(() => {
        if (!releaseModel.settled()) {
          releaseModel.resolve();
        }
      });
      const requests = mockSummaryModel(async () => {
        modelEntered.resolve();
        await releaseModel.promise;
        return openRouterTextResponse("This phrase must not revive the run");
      });
      const run = await startTrackedRun();

      const inflightPromise = requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      await modelEntered.promise;

      await fixture.api.requestCancelRun(run.actor, run.runId, [200]);
      await fixture.waitForRunStatus(run.actor, run.runId, "cancelled");
      releaseModel.resolve();

      const inflight = await inflightPromise;
      const followup = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );

      expect(inflight.status).toBe(200);
      expect(followup.status).toBe(200);
      if (inflight.status !== 200 || followup.status !== 200) {
        throw new Error("Expected ineligible responses");
      }
      expect(inflight.body).toStrictEqual({
        runId: run.runId,
        status: "ineligible",
        messages: [],
      });
      expect(followup.body).toStrictEqual({
        runId: run.runId,
        status: "ineligible",
        messages: [],
      });
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-010 discards a completion after complete and never exposes terminal cache",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const modelEntered = createDeferredPromise<void>(context.signal);
      const releaseModel = createDeferredPromise<void>(context.signal);
      onTestFinished(() => {
        if (!releaseModel.settled()) {
          releaseModel.resolve();
        }
      });
      const requests = mockSummaryModel(async () => {
        modelEntered.resolve();
        await releaseModel.promise;
        return openRouterTextResponse("This phrase must not revive the run");
      });
      const run = await startTrackedRun();

      const inflightPromise = requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      await modelEntered.promise;

      await fixture.completeChatRunOk(run.runId, run.sandboxHeaders);
      run.markSettled();
      releaseModel.resolve();

      const inflight = await inflightPromise;
      const followup = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );

      expect(inflight.status).toBe(200);
      expect(followup.status).toBe(200);
      if (inflight.status !== 200 || followup.status !== 200) {
        throw new Error("Expected ineligible responses");
      }
      expect(inflight.body).toStrictEqual({
        runId: run.runId,
        status: "ineligible",
        messages: [],
      });
      expect(followup.body).toStrictEqual({
        runId: run.runId,
        status: "ineligible",
        messages: [],
      });
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-011 discards a completion after delete and never exposes terminal cache",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const modelEntered = createDeferredPromise<void>(context.signal);
      const releaseModel = createDeferredPromise<void>(context.signal);
      onTestFinished(() => {
        if (!releaseModel.settled()) {
          releaseModel.resolve();
        }
      });
      const requests = mockSummaryModel(async () => {
        modelEntered.resolve();
        await releaseModel.promise;
        return openRouterTextResponse("This phrase must not revive the run");
      });
      const run = await startTrackedRun();

      const inflightPromise = requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      await modelEntered.promise;

      await fixture.chat.requestDeleteThread(run.actor, run.threadId, [204]);
      run.markSettled();
      releaseModel.resolve();

      const inflight = await inflightPromise;
      expect(inflight.status).toBe(200);
      if (inflight.status !== 200) {
        throw new Error("Expected ineligible response");
      }
      expect(inflight.body).toStrictEqual({
        runId: run.runId,
        status: "ineligible",
        messages: [],
      });

      await requestSummary(run.actor, run.threadId, run.runId, [404]);
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-013 cools down a malformed five-item summary without retrying",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("one\ntwo\nthree\nfour\nfive");
      });
      const run = await startTrackedRun();

      const first = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      const second = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );

      expect(first.status).toBe(200);
      expect(second.status).toBe(200);
      if (first.status !== 200) {
        throw new Error("Expected first summary");
      }
      expect(first.body).toStrictEqual({
        runId: run.runId,
        status: "available",
        messages: [],
      });
      expect(requests).toHaveLength(1);
    },
  );

  it(
    "chat-activity-summary-024 rejects unauthenticated requests and client-supplied evidence",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Should not run");
      });
      await requestSummary(null, randomUUID(), randomUUID(), [401]);

      const run = await startTrackedRun();
      const app = createAppWithRoutes({
        signal: context.signal,
        routes: chatThreadActivitySummaryRoutes,
      });
      const rawResponse = await app.request(
        `/api/chat-threads/${run.threadId}/activity-summary`,
        {
          method: "POST",
          headers: {
            ...fixture.sessionHeaders(run.actor),
            "content-type": "application/json",
          },
          body: JSON.stringify({
            runId: run.runId,
            prompt: "Client supplied evidence",
          }),
        },
      );
      expect(rawResponse.status).toBe(400);
      expect(requests).toHaveLength(0);
    },
  );

  it(
    "pf-326 tells the member activity is unavailable when the Runner no longer has a snapshot",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const modelInputs = mockSummaryModel(() => {
        return openRouterTextResponse("Unexpected summary text");
      });
      const run = await startTrackedRun("Review the deployment checklist");
      server.use(
        http.get(
          `https://:runnerHost/runners/:runnerId/control/runs/${run.runId}/activity`,
          () => {
            return new HttpResponse(null, { status: 404 });
          },
        ),
      );
      const summary = await requestSummary(run.actor, run.threadId, run.runId);
      expect(summary.body).toStrictEqual({
        runId: run.runId,
        messages: [],
        status: "unavailable",
      });
      expect(modelInputs).toHaveLength(0);
    },
  );

  it(
    "chat-activity-summary-028 absorbs a rate limit before any summary exists",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const requests = mockSummaryModel(() => {
        return new HttpResponse("private-rate-limit-detail", { status: 429 });
      });
      const run = await startTrackedRun();

      const first = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );
      const second = await requestSummary(
        run.actor,
        run.threadId,
        run.runId,
        [200],
      );

      expect(first.status).toBe(200);
      expect(second.status).toBe(200);
      if (first.status !== 200) {
        throw new Error("Expected available empty response");
      }
      expect(first.body).toStrictEqual({
        runId: run.runId,
        status: "available",
        messages: [],
      });
      expect(requests).toHaveLength(1);
    },
  );
  it(
    "chat-activity-summary-023 summarizes visible Codex commands and tool results within 60 graphemes",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const family = "👨‍👩‍👧‍👦";
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse(family.repeat(80));
      });
      const owner = await publicChatActor(context);
      const { actor } = owner;
      if (!actor.orgId) {
        throw new Error("Expected the member's active workspace");
      }
      const member = { ...actor, orgId: actor.orgId };
      await owner.run(async () => {
        mockCodexDeviceAuthProvider();
        const auth = createAuthDeviceApiActions(context);
        const start = await auth.requestCodexStart(member, "personal", [200], {
          mode: "add",
        });
        if (start.status !== 200) {
          throw new Error("Expected a supported personal Codex device flow");
        }
        await auth.requestCodexComplete(member, start.body.sessionToken, [200]);
      });
      const run = await owner.sendChatRun(member, {
        prompt: "Find the owners for the launch checklist",
        model: "gpt-6-luna",
      });
      const execution = await owner.executionInput(run.runId);
      expect(execution.cliAgentType).toBe("codex");

      const command = "cat release-notes.txt";
      const result = "Found launch owners";
      const privateReasoning = "private-codex-reasoning-fixture";
      const privateImage = "cHJpdmF0ZS1jb2RleC1pbWFnZQ==";
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            {
              type: "item.started",
              sequenceNumber: 0,
              item: {
                id: "command",
                type: "command_execution",
                command,
                aggregated_output: "",
                status: "in_progress",
              },
            },
            {
              type: "item.completed",
              sequenceNumber: 1,
              item: {
                id: "reasoning",
                type: "reasoning",
                text: privateReasoning,
              },
            },
            {
              type: "item.started",
              sequenceNumber: 2,
              item: {
                id: "search",
                type: "mcp_tool_call",
                server: "workspace",
                tool: "search",
                arguments: { query: "launch owners" },
                status: "in_progress",
              },
            },
            {
              type: "item.completed",
              sequenceNumber: 3,
              item: {
                id: "search",
                type: "mcp_tool_call",
                server: "workspace",
                tool: "search",
                arguments: { query: "launch owners" },
                status: "completed",
                result: {
                  content: [
                    { type: "text", text: result },
                    {
                      type: "image",
                      data: privateImage,
                      mimeType: "image/png",
                    },
                  ],
                },
              },
            },
          ],
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      server.use(
        http.get(
          `https://:runnerHost/runners/:runnerId/control/runs/${run.runId}/activity`,
          () => {
            return HttpResponse.json({
              revision: "visible-codex-activity",
              entries: [
                {
                  sequence: 0,
                  index: 0,
                  kind: "tool",
                  name: "command_execution",
                  callId: "command",
                  excerpt: command,
                },
                {
                  sequence: 2,
                  index: 0,
                  kind: "tool",
                  name: "search",
                  callId: "search",
                  excerpt: "launch owners",
                },
                {
                  sequence: 3,
                  index: 0,
                  kind: "result",
                  name: "search",
                  callId: "search",
                  excerpt: result,
                  attachment: privateImage,
                },
              ],
            });
          },
        ),
      );
      const receipt = await requestSummary(member, run.threadId, run.runId);
      if (receipt.status !== 200) {
        throw new Error("Expected the member's summary response");
      }
      expect(receipt.body.messages[0]?.text).toBe(family.repeat(60));
      expect(requests).toHaveLength(1);
      const input =
        requests[0]?.messages.find(({ role }) => {
          return role === "user";
        })?.content ?? "";
      expect(JSON.parse(input) as unknown).toMatchObject({
        activity: [
          { sequence: 0, excerpt: command },
          { sequence: 2, name: "search" },
          { sequence: 3, excerpt: result },
        ],
      });
      expect(input).not.toContain(privateReasoning);
      expect(input).not.toContain(privateImage);
    },
  );

  it(
    "chat-activity-summary-007 (1/2) passes a bounded 16-entry Runner snapshot ending at the latest sequence and trims task excerpts to 700 characters",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const longPrompt = "P".repeat(800);
      const run = await startTrackedRun(longPrompt);
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Reviewing recent tool output");
      });

      const entries = Array.from({ length: 16 }, (_, offset) => {
        const sequence = 44 + offset;
        return {
          sequence,
          index: 0,
          kind: "tool" as const,
          name: "search",
          callId: `call-${sequence}`,
          excerpt: `bounded-${offset}`,
        };
      });
      server.use(
        http.get(
          `https://:runnerHost/runners/:runnerId/control/runs/${run.runId}/activity`,
          () => {
            return HttpResponse.json({ revision: "rev-valid-16", entries });
          },
        ),
      );

      const valid = await requestSummary(run.actor, run.threadId, run.runId);
      expect(valid.body).toMatchObject({
        runId: run.runId,
        status: "available",
        messages: [{ text: "Reviewing recent tool output" }],
      });
      expect(requests).toHaveLength(1);
      const rawUserContent =
        requests[0]?.messages.find(({ role }) => {
          return role === "user";
        })?.content ?? "";
      const payload = JSON.parse(rawUserContent) as {
        messages: { role: string; content: string }[];
        activity: { sequence: number; excerpt: string }[];
      };
      expect(payload.messages).toStrictEqual([
        { role: "user", content: "P".repeat(700) },
      ]);
      expect(payload.activity).toHaveLength(16);
      expect(payload.activity[0]?.sequence).toBe(44);
      expect(payload.activity.at(-1)?.sequence).toBe(59);
      expect(
        Buffer.byteLength(JSON.stringify(payload.activity), "utf8"),
      ).toBeLessThanOrEqual(16 * 1024);
    },
  );

  it(
    "chat-activity-summary-029 asks the model about the member's own request, not the injected Run context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const request = "Compare the launch numbers with ";
      let linkedId = "";
      const run = await startTrackedRun(request, async (actor) => {
        const linked = await fixture.chat.createThread(actor, {
          title: "Q3 plan",
        });
        linkedId = linked.id;
        return {
          version: 1,
          parts: [
            { type: "text", text: request },
            {
              type: "chat_thread",
              threadId: linked.id,
              titleSnapshot: "Q3 plan",
            },
          ],
        };
      });
      // The Runner prompt leads with context the member did not type.
      expect(run.execution.prompt).toMatch(/^# Referenced conversations/);
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Comparing launch numbers");
      });
      returnRunnerActivity(run.runId, {
        name: "search",
        callId: "call-own-request",
        excerpt: "launch metrics",
      });

      const summary = await requestSummary(run.actor, run.threadId, run.runId);
      expect(summary.body).toMatchObject({ status: "available" });
      expect(requests).toHaveLength(1);
      const payload = JSON.parse(
        requests[0]?.messages.find(({ role }) => {
          return role === "user";
        })?.content ?? "",
      ) as { messages: { role: string; content: string }[] };
      expect(payload.messages).toStrictEqual([
        { role: "user", content: `${request}[Q3 plan](/chats/${linkedId})` },
      ]);
    },
  );

  it(
    "chat-activity-summary-007 (2/2) rejects Runner snapshots exceeding 16 entries or 16 KiB before calling the summary model",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const requests = mockSummaryModel(() => {
        return openRouterTextResponse("Should not be called");
      });

      const makeEntry = (sequence: number, excerpt: string) => {
        return {
          sequence,
          index: 0,
          kind: "tool" as const,
          name: "search",
          callId: `call-${sequence}`,
          excerpt,
        };
      };

      const firstLaunch = await fixture.sendChatRun(actor, {
        prompt: "Check 17-entry snapshot rejection",
      });
      const firstExec = await fixture.runExecution(firstLaunch.runId);
      server.use(
        http.get(
          `https://:runnerHost/runners/:runnerId/control/runs/${firstLaunch.runId}/activity`,
          () => {
            return HttpResponse.json({
              revision: "rev-too-many",
              entries: Array.from({ length: 17 }, (_, offset) => {
                return makeEntry(43 + offset, `step-${offset}`);
              }),
            });
          },
        ),
      );
      const tooMany = await requestSummary(
        actor,
        firstLaunch.threadId,
        firstLaunch.runId,
      );
      expect(tooMany.body).toMatchObject({
        runId: firstLaunch.runId,
        status: "unavailable",
      });
      await fixture.completeChatRunOk(
        firstLaunch.runId,
        firstExec.sandboxHeaders,
      );
      await flushWaitUntilForTest();

      const secondLaunch = await fixture.sendChatRun(actor, {
        prompt: "Check 16 KiB snapshot rejection",
      });
      const secondExec = await fixture.runExecution(secondLaunch.runId);
      server.use(
        http.get(
          `https://:runnerHost/runners/:runnerId/control/runs/${secondLaunch.runId}/activity`,
          () => {
            return HttpResponse.json({
              revision: "rev-too-large",
              entries: Array.from({ length: 16 }, (_, offset) => {
                return makeEntry(44 + offset, "x".repeat(1100));
              }),
            });
          },
        ),
      );
      const tooLarge = await requestSummary(
        actor,
        secondLaunch.threadId,
        secondLaunch.runId,
      );
      expect(tooLarge.body).toMatchObject({
        runId: secondLaunch.runId,
        status: "unavailable",
      });
      await fixture.completeChatRunOk(
        secondLaunch.runId,
        secondExec.sandboxHeaders,
      );
      await flushWaitUntilForTest();

      expect(requests).toHaveLength(0);
    },
  );

  it("pf-350 hides another member's, another workspace's, or a missing thread's follow-up before asking the model", async () => {
    const modelCalls: string[] = [];
    server.use(
      http.post(OPENROUTER_URL, ({ request }) => {
        modelCalls.push(request.url);
        return openRouterTextResponse(
          JSON.stringify({ prompt: "Should never be requested", kind: "talk" }),
        );
      }),
    );

    const orgId = `org_${randomUUID()}`;
    const owner: ApiTestUser = {
      userId: `user_${randomUUID()}`,
      email: `owner-${randomUUID()}@example.test`,
      orgId,
      orgRole: "org:member",
    };
    const colleague: ApiTestUser = {
      userId: `user_${randomUUID()}`,
      email: `colleague-${randomUUID()}@example.test`,
      orgId,
      orgRole: "org:member",
    };
    const sameUserOtherOrg: ApiTestUser = {
      userId: owner.userId,
      email: owner.email,
      orgId: `org_${randomUUID()}`,
      orgRole: "org:member",
    };

    const created = await accept(
      threadsClient.create({
        headers: fixture.sessionHeaders(owner),
        body: { title: "Owner private thread" },
      }),
      [201],
    );
    const threadId = created.body.id;
    const userEventId = randomUUID();

    const peerRes = await accept(
      followupClient.suggest({
        headers: fixture.sessionHeaders(colleague),
        params: { id: threadId },
        body: { userEventId },
      }),
      [404],
    );
    const otherOrgRes = await accept(
      followupClient.suggest({
        headers: fixture.sessionHeaders(sameUserOtherOrg),
        params: { id: threadId },
        body: { userEventId },
      }),
      [404],
    );
    const missingRes = await accept(
      followupClient.suggest({
        headers: fixture.sessionHeaders(owner),
        params: { id: randomUUID() },
        body: { userEventId },
      }),
      [404],
    );

    expect(peerRes.body).toMatchObject({
      error: { message: "Chat thread not found" },
    });
    expect(otherOrgRes.body).toMatchObject({
      error: { message: "Chat thread not found" },
    });
    expect(missingRes.body).toMatchObject({
      error: { message: "Chat thread not found" },
    });
    expect(modelCalls).toStrictEqual([]);
  });
});
