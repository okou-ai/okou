import {
  runContextContract,
  runRunnerContract,
} from "@okouai/api-contracts/contracts/run-routes";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { runDetailRoutes } from "../run-detail";
import { runsRoutes } from "../runs";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const reads = createRunReadsApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const freeCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
  preferences: false,
});

function sessionHeaders(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function readContext<TStatus extends 200 | 404>(
  actor: ApiTestUser,
  runId: string,
  statuses: readonly TStatus[],
) {
  return accept(
    setupApp({ context, routes: runDetailRoutes })(
      runContextContract,
    ).getContext({
      headers: sessionHeaders(actor),
      params: { id: runId },
    }),
    statuses,
  );
}

function readRunner<TStatus extends 200 | 404>(
  actor: ApiTestUser,
  runId: string,
  statuses: readonly TStatus[],
) {
  return accept(
    setupApp({ context, routes: runsRoutes })(runRunnerContract).getRunner({
      headers: sessionHeaders(actor),
      params: { id: runId },
    }),
    statuses,
  );
}

async function finish(
  input: RunnerExecutionInput,
  args: {
    readonly cancelled?: boolean;
    readonly lastEventSequence?: number;
  } = {},
) {
  const completion = args.cancelled
    ? { exitCode: 137, error: "Run cancelled" }
    : {
        exitCode: 0,
        ...(args.lastEventSequence === undefined
          ? {}
          : { lastEventSequence: args.lastEventSequence }),
        completion: {
          cliAgentType: input.cliAgentType,
          cliAgentSessionId: input.piSessionId ?? `activity-${input.runId}`,
          cliAgentSessionHistoryDisposition: "native_only" as const,
        },
      };
  await callbacks.requestAgentComplete(
    { runId: input.runId, ...completion },
    { authorization: `Bearer ${input.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

async function cancel(actor: ApiTestUser, input: RunnerExecutionInput) {
  await runs.requestCancelRun(actor, input.runId, [200]);
  await finish(input, { cancelled: true });
}

test(
  "run-reads.bdd-014 pages a completed Run's Activity and restricts it to its owner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Report both findings",
    });
    const input = await owner.executionInput(launched.runId);
    const assistantEvents = [
      {
        type: "assistant" as const,
        sequenceNumber: 0,
        message: { content: [{ type: "text" as const, text: "First event" }] },
      },
      {
        type: "assistant" as const,
        sequenceNumber: 1,
        message: { content: [{ type: "text" as const, text: "Second event" }] },
      },
    ];
    await callbacks.requestAgentEvents(
      { runId: launched.runId, events: assistantEvents },
      { authorization: `Bearer ${input.sandboxToken}` },
      [200],
    );
    await finish(input, { lastEventSequence: 1 });

    const available = assistantEvents.map((event, index) => {
      return {
        _time: `2029-12-31T11:00:0${index}.000Z`,
        sequenceNumber: event.sequenceNumber,
        eventType: event.type,
        eventData: { message: event.message },
      };
    });
    context.mocks.axiom.query.mockImplementation((apl: unknown) => {
      if (typeof apl !== "string" || !apl.includes(launched.runId)) {
        return Promise.resolve([]);
      }
      return Promise.resolve(
        apl.includes("sequenceNumber > 0") ? available.slice(1) : available,
      );
    });

    const first = await reads.requestAgentRunAgentEvents(
      owner.actor,
      launched.runId,
      { limit: 1, order: "asc" },
      [200],
    );
    expect(first.body).toMatchObject({
      events: [
        {
          sequenceNumber: 0,
          eventType: "assistant",
          eventData: { message: assistantEvents[0]?.message },
        },
      ],
      hasMore: true,
      nextCursor: "sequence:asc:0",
      status: "completed",
      lastEventSequence: 1,
    });
    const second = await reads.requestAgentRunAgentEvents(
      owner.actor,
      launched.runId,
      {
        limit: 1,
        order: "asc",
        cursor: first.body.nextCursor ?? undefined,
      },
      [200],
    );
    expect(second.body).toMatchObject({
      events: [
        {
          sequenceNumber: 1,
          eventType: "assistant",
          eventData: { message: assistantEvents[1]?.message },
        },
      ],
      hasMore: false,
      status: "completed",
    });
    expect(second.body).not.toHaveProperty("nextCursor");

    const peer = bdd.user({ orgId: owner.actor.orgId, orgRole: "org:member" });
    const forbidden = await reads.requestAgentRunAgentEvents(
      peer,
      launched.runId,
      { limit: 1, order: "asc" },
      [404],
    );
    expect(forbidden.body.error.message).toBe("Agent run not found");
  },
);

test(
  "run-reads.bdd-030 (1/2) reads the earlier cancelled Web Run using the current Agent credential",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const first = await owner.sendChatRun(owner.actor, {
      prompt: "Cancel the first web report",
    });
    await cancel(owner.actor, await owner.executionInput(first.runId));
    const live = await owner.sendChatRun(owner.actor, {
      prompt: "Find the earlier web report",
    });
    const execution = await owner.executionInput(live.runId);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const auth = `Bearer ${okouTokenFromExecution(execution)}`;
    const detail = await reads.requestReadLogByIdAs(auth, first.runId, [200]);
    expect(detail.body).toMatchObject({
      id: first.runId,
      status: "cancelled",
      triggerSource: "web",
    });
  },
);

test(
  "run-reads.bdd-024 (1/2) maps sanitized context, paged network logs, and runner metadata from Axiom snapshots and blocks peers",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Inspect telemetry snapshots",
    });
    const input = await owner.executionInput(launched.runId);
    await finish(input);

    const sinceTimestamp = Date.parse("2029-12-31T10:59:00.000Z");
    const contextSnapshot = {
      runId: launched.runId,
      userId: owner.actor.userId,
      prompt: "Inspect telemetry snapshots",
      appendSystemPrompt: "Follow strict diagnostics.",
      sessionId: "sess-telemetry-024",
      cliAgentType: input.cliAgentType,
      secretNames: ["API_KEY"],
      varEntries: [{ name: "REGION", value: "us-east-1" }],
      environmentEntries: [
        { name: "NODE_ENV", value: "production" },
        { name: "", value: "missing-name" },
        { name: "INVALID_TYPE", value: 42 },
      ],
      firewalls: [
        { kind: "builtin", name: "github" },
        {
          kind: "inline",
          name: "custom-inline",
          apis: [
            {
              base: "https://api.example.test",
              auth: {
                headerEntries: [
                  {
                    name: "Authorization",
                    value: `Bearer ${secretTemplate("API_KEY")}`,
                  },
                ],
                queryEntries: [
                  { name: "token", value: secretTemplate("API_KEY") },
                ],
              },
            },
          ],
        },
        {
          kind: "inline",
          name: "conflicting-fallback",
          apis: [
            {
              base: "https://fallback.example.test",
              auth: {
                headerEntries: [{ name: "X-Key", value: "1" }],
                awsSigv4: {
                  service: "s3",
                  region: "us-east-1",
                  accessKeyId: secretTemplate("ACCESS"),
                  secretAccessKey: secretTemplate("SECRET"),
                },
              },
            },
          ],
        },
        {
          name: "legacy-historical",
          apis: [
            {
              base: "https://legacy.example.test",
              permissions: [{ name: "read", rules: ["GET /**"] }],
            },
          ],
        },
      ],
      volumes: [
        {
          name: "workspace",
          mountPath: "/work",
          vasStorageName: "vol-storage",
          vasVersionId: "vol-v1",
        },
      ],
      artifact: {
        mountPath: "/out",
        vasStorageName: "art-storage",
        vasVersionId: "art-v2",
      },
      networkPolicyEntries: [
        {
          name: "github",
          policy: {
            allow: ["read"],
            deny: ["delete"],
            ask: [],
            unknownPolicy: "deny",
          },
        },
        { name: "broken", policy: { unknownPolicy: "invalid" } },
      ],
      featureFlagEntries: [
        { name: "manualMorningBrief", enabled: true },
        { name: "badFlag", enabled: "yes" },
      ],
    };
    const runnerStorageMountsRow = {
      _time: "2029-12-31T10:59:05.000Z",
      runId: launched.runId,
      recordType: "runner-storage-mounts",
      storageMounts: [
        {
          kind: "memory",
          name: "memory",
          mountPath: "/home/user/.gemini/memory",
          version: "mem-v2",
          writeback: true,
          outcome: "applied",
          archiveBytes: 2048,
        },
        {
          kind: "instructions",
          name: "instructions",
          mountPath: "/home/user/.gemini/GEMINI.md",
          version: "a".repeat(64),
          writeback: false,
          outcome: "applied",
          archiveBytes: null,
        },
        {
          kind: "skill",
          name: "github",
          mountPath: "/home/user/.gemini/skills/github",
          version: "b".repeat(64),
          writeback: false,
          outcome: "reused",
        },
        {
          kind: "template",
          name: "presentation-template/tpl-1",
          mountPath:
            "/home/user/workspace/generated/presentation-template/tpl-1",
          version: "c".repeat(64),
          writeback: false,
          outcome: "applied",
          archiveBytes: 4096,
        },
        {
          name: "malformed-entry-dropped",
          mountPath: "/bad",
          version: "v0",
          writeback: false,
        },
      ],
      cleanupPaths: ["/home/user/.gemini/skills/old-skill"],
    };

    const networkRows = [
      {
        _time: "2029-12-31T11:00:00.000Z",
        _timeCursor: "cursor-0000",
        type: "http",
        action: "ALLOW",
        host: "api.github.com",
        method: "GET",
        status: 200,
        junkField: "strip-me",
      },
      {
        _time: "2029-12-31T11:00:01.000Z",
        _timeCursor: "cursor-0001",
        type: "http",
        action: "ALLOW",
        host: "api.example.test",
        method: "POST",
        status: 201,
        extraNoise: { nested: true },
      },
      {
        _time: "2029-12-31T11:00:02.000Z",
        _timeCursor: "cursor-0002",
        type: "dns",
        action: "DENY",
        host: "blocked.example.test",
      },
      {
        _time: "2029-12-31T11:00:03.000Z",
        _timeCursor: "cursor-0003",
        type: "tcp",
        action: "MAYBE",
        host: "tcp.example.test",
        port: 443,
        junkTcp: "drop",
      },
    ];

    let capturedSinceQuery = false;
    let runContextRows: Record<string, unknown>[] = [
      runnerStorageMountsRow,
      contextSnapshot,
    ];
    context.mocks.axiom.query.mockImplementation((apl: unknown) => {
      if (typeof apl !== "string") {
        return Promise.resolve([]);
      }
      if (
        apl.includes("run-context") &&
        apl.includes(launched.runId.toLowerCase())
      ) {
        return Promise.resolve(runContextRows);
      }
      if (
        apl.includes("sandbox-telemetry-network") &&
        apl.includes(launched.runId)
      ) {
        if (apl.includes("2029-12-31T10:59:00.000Z")) {
          capturedSinceQuery = true;
          return Promise.resolve(networkRows.slice(0, 3));
        }
        return Promise.resolve(networkRows);
      }
      return Promise.resolve([]);
    });

    const ctx = await readContext(owner.actor, launched.runId, [200]);
    expect(ctx.body).toMatchObject({
      prompt: "Inspect telemetry snapshots",
      appendSystemPrompt: "Follow strict diagnostics.",
      runId: launched.runId,
      sessionId: "sess-telemetry-024",
      secretNames: ["API_KEY"],
      vars: { REGION: "us-east-1" },
      environment: { NODE_ENV: "production" },
      networkPolicies: {
        github: {
          allow: ["read"],
          deny: ["delete"],
          ask: [],
          unknownPolicy: "deny",
        },
      },
      featureFlags: { manualMorningBrief: true },
    });
    expect(ctx.body.storageMounts).toStrictEqual([
      {
        kind: "memory",
        name: "memory",
        mountPath: "/home/user/.gemini/memory",
        version: "mem-v2",
        writeback: true,
        outcome: "applied",
        archiveBytes: 2048,
      },
      {
        kind: "instructions",
        name: "instructions",
        mountPath: "/home/user/.gemini/GEMINI.md",
        version: "a".repeat(64),
        writeback: false,
        outcome: "applied",
      },
      {
        kind: "skill",
        name: "github",
        mountPath: "/home/user/.gemini/skills/github",
        version: "b".repeat(64),
        writeback: false,
        outcome: "reused",
      },
      {
        kind: "template",
        name: "presentation-template/tpl-1",
        mountPath: "/home/user/workspace/generated/presentation-template/tpl-1",
        version: "c".repeat(64),
        writeback: false,
        outcome: "applied",
        archiveBytes: 4096,
      },
    ]);
    expect(ctx.body.cleanupPaths).toStrictEqual([
      "/home/user/.gemini/skills/old-skill",
    ]);

    // Before Runner storage preparation settles, only the API row exists and
    // storageMounts defaults to an empty list.
    runContextRows = [contextSnapshot];
    const pendingMountsCtx = await readContext(
      owner.actor,
      launched.runId,
      [200],
    );
    expect(pendingMountsCtx.body.storageMounts).toStrictEqual([]);
    expect(pendingMountsCtx.body.cleanupPaths).toBeUndefined();

    // Across retries, descending `_time` order selects the latest Runner mounts row.
    runContextRows = [
      runnerStorageMountsRow,
      {
        _time: "2029-12-31T10:59:02.000Z",
        runId: launched.runId,
        recordType: "runner-storage-mounts",
        storageMounts: [
          {
            kind: "memory",
            name: "memory",
            mountPath: "/home/user/.gemini/memory",
            version: "mem-v2",
            writeback: true,
            outcome: "failed",
          },
        ],
      },
      contextSnapshot,
    ];
    const retriedCtx = await readContext(owner.actor, launched.runId, [200]);
    expect(retriedCtx.body.storageMounts[0]?.outcome).toBe("applied");
    expect(ctx.body.firewalls).toStrictEqual([
      { kind: "builtin", name: "github" },
      {
        kind: "inline",
        name: "custom-inline",
        apis: [
          {
            base: "https://api.example.test",
            auth: {
              headers: {
                Authorization: `Bearer ${secretTemplate("API_KEY")}`,
              },
              query: { token: secretTemplate("API_KEY") },
            },
          },
        ],
      },
      {
        name: "conflicting-fallback",
        apis: [{ base: "https://fallback.example.test" }],
      },
      {
        name: "legacy-historical",
        apis: [
          {
            base: "https://legacy.example.test",
            permissions: [{ name: "read", rules: ["GET /**"] }],
          },
        ],
      },
    ]);

    const allNet = await reads.requestAgentRunNetworkLogs(
      owner.actor,
      launched.runId,
      { order: "asc" },
      [200],
    );
    expect(allNet.body.hasMore).toBeFalsy();
    expect(allNet.body.networkLogs).toHaveLength(4);
    expect(allNet.body.networkLogs[0]).not.toHaveProperty("junkField");
    expect(allNet.body.networkLogs[3]).toStrictEqual({
      timestamp: "2029-12-31T11:00:03.000Z",
      type: "tcp",
      host: "tcp.example.test",
      port: 443,
    });

    const pagedNet = await reads.requestAgentRunNetworkLogs(
      owner.actor,
      launched.runId,
      { limit: 2, since: sinceTimestamp, order: "asc" },
      [200],
    );
    expect(capturedSinceQuery).toBeTruthy();
    expect(pagedNet.body.networkLogs).toHaveLength(2);
    expect(pagedNet.body.hasMore).toBeTruthy();
    expect(pagedNet.body.nextCursor).toBe(
      "time:asc:2029-12-31T11%3A00%3A01.000Z:cursor-0001",
    );

    await reads.requestAgentRunNetworkLogs(
      owner.actor,
      launched.runId,
      { cursor: "sequence:asc:1", order: "asc" },
      [400],
    );

    const runner = await readRunner(owner.actor, launched.runId, [200]);
    expect(runner.body).toMatchObject({
      sandboxStartupPath: null,
      runnerHostname: expect.stringMatching(/^runner-.*\.okou\.app$/),
      runnerId: expect.any(String),
      runnerHeartbeatGeneration: expect.any(Number),
    });

    const peer = bdd.user({ orgId: owner.actor.orgId, orgRole: "org:member" });
    expect(
      (await readContext(peer, launched.runId, [404])).body.error.message,
    ).toBe("Agent run not found");
    expect(
      (
        await reads.requestAgentRunNetworkLogs(
          peer,
          launched.runId,
          { order: "asc" },
          [404],
        )
      ).body.error.message,
    ).toBe("Agent run not found");
    expect(
      (await readRunner(peer, launched.runId, [404])).body.error.message,
    ).toBe("Agent run not found");
  },
);

test(
  "run-reads.bdd-024 (2/2) returns 404 context, empty network logs, and runner metadata for a dispatched Run without snapshots",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = bdd.user();
    const run = await freeCredentials.forActor(owner);
    context.mocks.axiom.query.mockResolvedValue([]);

    const missingCtx = await readContext(owner, run.runId, [404]);
    expect(missingCtx.body.error.message).toBe("Run context not available");

    const emptyNet = await reads.requestAgentRunNetworkLogs(
      owner,
      run.runId,
      { order: "asc" },
      [200],
    );
    expect(emptyNet.body).toStrictEqual({ networkLogs: [], hasMore: false });

    const runner = await readRunner(owner, run.runId, [200]);
    expect(runner.body).toMatchObject({
      sandboxStartupPath: null,
      runnerHostname: expect.stringMatching(/^runner-.*\.okou\.app$/),
      runnerId: expect.any(String),
      runnerHeartbeatGeneration: expect.any(Number),
    });
  },
);
