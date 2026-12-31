import { setupRawAppRequestWithRoutes } from "../../../__tests__/test-app";
import { runsCancelRoutes } from "../runs-cancel";
import { randomBytes, randomUUID } from "node:crypto";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import {
  RUNNER_JOB_TERMINAL_GRACE_MS,
  runnersCancellationContract,
} from "@okouai/api-contracts/contracts/runners";
import {
  runnerBrowserInvalidateSchema,
  runnerCancelSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { webhookClerkContract } from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { Webhook } from "svix";
import { expect, test, vi } from "vitest";
import { object, string } from "zod";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { chatThreadActivitySummaryRoutes } from "../chat-threads-activity-summary";
import { runnerCancellationRoutes } from "../runner-cancellation";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  executionEnvironment,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chat = createChatEventsFixture(context);
const callbacks = createWebhookCallbackApi(context);
const cancellation = setupApp({ context, routes: runnerCancellationRoutes })(
  runnersCancellationContract,
);
const clerk = setupApp({ context, routes: webhooksClerkRoutes })(
  webhookClerkContract,
);

async function scene(tier: "pro" | "team" = "pro") {
  chat.chatCallbacks.acceptChatObjectStorage();
  chat.chatCallbacks.disableVapid();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  const identity = { runnerId: randomUUID(), heartbeatGeneration: 1 };
  const runnerGroup = await runs.configureRunnerGroup({
    runnerIdentity: identity,
    maxConcurrent: 4,
  });
  const subscriptions = new Map<string, string>();
  async function launch(actor: ApiTestUser, model?: "claude-sonnet-5-5") {
    if (!actor.orgId) {
      throw new Error("Expected a workspace-scoped caller");
    }
    const owner = publicRunOwner(context, actor);
    if (!subscriptions.has(actor.orgId)) {
      const { subscriptionId } = await runs.grantProEntitlement(actor, {
        tier,
        stripeTransport: "http",
      });
      subscriptions.set(actor.orgId, subscriptionId);
    }
    await runs.ensurePersonalSubscriptionModel(actor, { model });
    const sent = await chat.sendChatRun(actor, {
      prompt: "Review the deployment plan",
      model,
    });
    const execution = await runs.nextReceivedExecution(runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    expect(execution.runId).toBe(sent.runId);
    return execution;
  }
  function read(
    execution: RunnerExecutionInput,
    options: {
      group?: string;
      token?: string;
      runnerId?: string;
      heartbeatGeneration?: number;
    } = {},
  ) {
    return cancellation.get({
      headers: {
        authorization: `Bearer ${options.token ?? execution.sandboxToken}`,
      },
      params: { runId: execution.runId },
      query: {
        runnerGroup: options.group ?? runnerGroup,
        runnerId: options.runnerId ?? identity.runnerId,
        heartbeatGeneration:
          options.heartbeatGeneration ?? identity.heartbeatGeneration,
      },
    });
  }
  function captureBillingCleanup(actor: ApiTestUser) {
    const { orgId } = actor;
    if (!orgId) {
      throw new Error("Expected a workspace for billing cleanup");
    }
    const customer = apiTestStripeCustomerId(orgId);
    const subscription = subscriptions.get(orgId);
    const changes: { method: string; form: Record<string, string> }[] = [];
    const api = "https://api.stripe.com/v1";
    // An empty listing still requires cleanup of the subscription on the invoice.
    server.use(
      http.get(`${api}/subscriptions`, ({ request }) => {
        const query = new URL(request.url).searchParams;
        if (
          query.get("customer") !== customer ||
          query.get("status") !== "all"
        ) {
          return HttpResponse.json(
            { error: { message: "Unexpected subscription lookup" } },
            { status: 400 },
          );
        }
        return HttpResponse.json({
          object: "list",
          data: [],
          has_more: false,
          url: "/v1/subscriptions",
        });
      }),
    );
    if (subscription) {
      const path = `${api}/subscriptions/${subscription}`;
      const recordChange = async ({ request }: { request: Request }) => {
        const form = Object.fromEntries(
          new URLSearchParams(await request.text()),
        );
        changes.push({ method: request.method, form });
        return HttpResponse.json({
          id: subscription,
          object: "subscription",
          customer,
          status: request.method === "DELETE" ? "canceled" : "active",
          cancel_at_period_end: form.cancel_at_period_end === "true",
        });
      };
      server.use(
        http.post(path, recordChange),
        http.delete(path, recordChange),
        http.get(`${api}/invoices`, ({ request }) => {
          const query = new URL(request.url).searchParams;
          if (
            query.get("subscription") !== subscription ||
            query.get("status") !== "paid"
          ) {
            return HttpResponse.json(
              { error: { message: "Unexpected invoice lookup" } },
              { status: 400 },
            );
          }
          return HttpResponse.json({
            object: "list",
            data: [],
            has_more: false,
            url: "/v1/invoices",
          });
        }),
      );
    }
    return changes;
  }
  return { launch, read, runnerGroup, captureBillingCleanup };
}

type Scene = Awaited<ReturnType<typeof scene>>;

function expectRevocations(...executions: RunnerExecutionInput[]) {
  const calls = context.mocks.runnerControl.mock.calls;
  const browsers = calls.filter(([action]) => {
    return action === "browser/invalidate";
  });
  const cancellations = calls.filter(([action]) => {
    return action === "cancel";
  });
  if (executions.length === 0) {
    expect(browsers).toStrictEqual([]);
    expect(cancellations).toStrictEqual([]);
    return;
  }
  const runIds = executions
    .map(({ runId }) => {
      return runId;
    })
    .sort();
  expect(browsers).toHaveLength(1);
  expect(cancellations).toHaveLength(1);
  const browser = runnerBrowserInvalidateSchema.parse(browsers[0]?.[1]);
  const cancel = runnerCancelSchema.parse(cancellations[0]?.[1]);
  expect(browser.instanceId).toBeNull();
  expect(browser.runIds.sort()).toStrictEqual(runIds);
  expect(cancel.mode).toBe("hard");
  expect(cancel.runIds.sort()).toStrictEqual(runIds);
}

async function readMode(owned: Scene, execution: RunnerExecutionInput) {
  const result = await accept(owned.read(execution), [200]);
  expect(result.headers.get("cache-control")).toBe("no-store");
  return result.body;
}

function present(
  execution: RunnerExecutionInput,
  mode: "hard" | "cooperative" | null,
) {
  return { protocolVersion: 1, runId: execution.runId, state: "present", mode };
}

function gone(execution: RunnerExecutionInput) {
  return { protocolVersion: 1, runId: execution.runId, state: "gone" };
}

async function acknowledge(execution: RunnerExecutionInput) {
  await callbacks.requestAgentComplete(
    { runId: execution.runId, exitCode: 1, error: "Run cancelled" },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
}

async function assertActiveRuns(actor: ApiTestUser, expected: number) {
  const { body } = await runs.readRunQueue(actor);
  expect(body.concurrency.active).toBe(expected);
}

test(
  "chat-activity-summary-032 rejects heartbeats for a cancelled Run that still holds a compute slot",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    const body = { runId: execution.runId };
    const headers = { authorization: `Bearer ${execution.sandboxToken}` };
    await callbacks.requestAgentHeartbeat(body, headers, [200]);
    await runs.requestCancelRun(actor, execution.runId, [200]);
    await callbacks.requestAgentHeartbeat(body, headers, [404]);
    await expect(runs.readRunQueue(actor)).resolves.toMatchObject({
      body: { concurrency: { active: 1 } },
    });
    await acknowledge(execution);
    await assertActiveRuns(actor, 0);
  },
);

test(
  "chat-activity-summary-033 keeps cancelled compute until exit and suppresses summaries of late activity",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    await assertActiveRuns(actor, 1);
    await runs.requestCancelRun(actor, execution.runId, [200]);
    await assertActiveRuns(actor, 1);
    await callbacks.requestAgentEvents(
      {
        runId: execution.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: {
              content: [
                {
                  type: "tool_use",
                  id: "late-discovery",
                  name: "bash",
                  input: { command: "ls" },
                },
              ],
            },
          },
        ],
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await assertActiveRuns(actor, 1);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected a thread-linked Run");
    }
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const summary = await accept(
      setupApp({ context, routes: chatThreadActivitySummaryRoutes })(
        chatThreadActivitySummaryContract,
      ).summarize({
        headers: { authorization: "Bearer clerk-session" },
        params: { id: threadId },
        body: { runId: execution.runId },
      }),
      [200],
    );
    expect(summary.body).toMatchObject({ status: "ineligible", messages: [] });
    await acknowledge(execution);
    await assertActiveRuns(actor, 0);
  },
);

async function clerkDelivery() {
  const secret = `whsec_${randomBytes(32).toString("base64")}`;
  mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", secret);
  const actual = await vi.importActual<
    typeof import("@clerk/backend/webhooks")
  >("@clerk/backend/webhooks");
  context.mocks.clerk.verifyWebhook.mockImplementation((request, options) => {
    if (!(request instanceof Request)) {
      throw new Error("Expected a signed Clerk request");
    }
    return actual.verifyWebhook(
      request,
      object({ signingSecret: string() }).parse(options),
    );
  });
  return async (
    type:
      | "organizationMembership.deleted"
      | "user.deleted"
      | "user.banned"
      | "organization.deleted",
    data: object,
  ) => {
    const body = JSON.stringify({ object: "event", type, data });
    const id = `msg_${randomUUID()}`;
    const timestamp = new Date(now());
    const receipt = await accept(
      clerk.post({
        body,
        extraHeaders: {
          "svix-id": id,
          "svix-timestamp": String(Math.floor(timestamp.getTime() / 1000)),
          "svix-signature": new Webhook(secret).sign(id, timestamp, body),
        },
      }),
      [200],
    );
    return receipt.body;
  };
}

test(
  "runner-cancellation-004 keeps the Runner's cooperative cancellation after both HTTP attempts fail",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, null),
    );

    context.mocks.runnerControl.mockImplementation((action) => {
      return action === "cancel"
        ? new HttpResponse(null, { status: 503 })
        : undefined;
    });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const cancel = setupRawAppRequestWithRoutes({
      context,
      routes: runsCancelRoutes,
    });
    const failed = await cancel(`/api/runs/${execution.runId}/cancel`, {
      method: "POST",
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(failed.status).toBe(500);
    expect(failed.body).toStrictEqual({ error: "Internal server error" });
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "cooperative"),
    );
    await runs.requestCancelRun(actor, execution.runId, [200]);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "cooperative"),
    );
    const notice = [
      "cancel",
      { runIds: [execution.runId], mode: "cooperative" },
    ];
    expect(context.mocks.runnerControl.mock.calls).toStrictEqual([
      notice,
      notice,
    ]);
    await acknowledge(execution);
  },
);

test(
  "webhooks-callbacks.bdd-061 stops a banned owner's Run and leaves the paid term set to expire",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user({ orgRole: "org:admin" });
    const owned = await scene();
    const execution = await owned.launch(actor);
    const changes = owned.captureBillingCleanup(actor);
    const deliver = await clerkDelivery();
    await expect(deliver("user.banned", { id: actor.userId })).resolves.toBe(
      "OK",
    );
    expectRevocations(execution);

    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "hard"),
    );
    await assertActiveRuns(actor, 1);
    expect(changes).toStrictEqual([
      { method: "POST", form: { cancel_at_period_end: "true" } },
    ]);
    await callbacks.requestAgentComplete(
      { runId: execution.runId, exitCode: 137 },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await assertActiveRuns(actor, 0);
    await runs.requestCancelRun(actor, execution.runId, [404]);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      gone(execution),
    );
  },
);

test("allows only the original Runner to finish a successful Run after its slot is released", async () => {
  const actor = bdd.user();
  const owned = await scene();
  const execution = await owned.launch(actor);
  const completedAt = now();
  mockNow(completedAt);
  await chat.completeChatRunOk(execution.runId, {
    authorization: `Bearer ${execution.sandboxToken}`,
  });
  await assertActiveRuns(actor, 0);

  for (const other of [
    { group: `vm0/foreign-${randomUUID().slice(0, 8)}` },
    { runnerId: randomUUID() },
    { heartbeatGeneration: 2 },
  ]) {
    const response = await accept(owned.read(execution, other), [200]);
    expect(response.body).toStrictEqual(gone(execution));
  }

  mockNow(completedAt + RUNNER_JOB_TERMINAL_GRACE_MS - 1);
  await expect(readMode(owned, execution)).resolves.toStrictEqual(
    present(execution, null),
  );
  mockNow(completedAt + RUNNER_JOB_TERMINAL_GRACE_MS);
  await expect(readMode(owned, execution)).resolves.toStrictEqual(
    gone(execution),
  );
});

test("protects the completing Runner during a queued launch and retires it when the next Run completes", async () => {
  const actor = bdd.user();
  const owned = await scene();
  const first = await owned.launch(actor);
  const threadId = executionEnvironment(first).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected a thread-linked Run");
  }
  const waiting = await chat.sendWaitingChatInput(actor, {
    threadId,
    prompt: "Check the deployment result",
  });
  mockNow(now());
  await chat.completeChatRunOk(first.runId, {
    authorization: `Bearer ${first.sandboxToken}`,
  });
  const next = await runs.nextReceivedExecution(owned.runnerGroup);
  expect(next.runId).toBe((await waiting.launchedRun()).runId);
  await expect(readMode(owned, first)).resolves.toStrictEqual(
    present(first, null),
  );

  await chat.completeChatRunOk(next.runId, {
    authorization: `Bearer ${next.sandboxToken}`,
  });
  await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
  await expect(readMode(owned, next)).resolves.toStrictEqual(
    present(next, null),
  );

  await chat.chat.requestDeleteThread(actor, threadId, [204]);
  await expect(readMode(owned, next)).resolves.toStrictEqual(gone(next));
});

test("allows only the original Runner to finish a failed Run and retires it on newer completion or thread deletion", async () => {
  const actor = bdd.user();
  const owned = await scene();
  const first = await owned.launch(actor);
  const threadId = executionEnvironment(first).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected a thread-linked Run");
  }
  const waiting = await chat.sendWaitingChatInput(actor, {
    threadId,
    prompt: "Retry after usage limit",
  });
  const failedAt = now();
  mockNow(failedAt);
  await callbacks.requestAgentComplete(
    {
      runId: first.runId,
      exitCode: 1,
      error: "You've hit your usage limit.",
      failureReason: "usage_limit",
    },
    { authorization: `Bearer ${first.sandboxToken}` },
    [200],
  );
  const next = await runs.nextReceivedExecution(owned.runnerGroup);
  expect(next.runId).toBe((await waiting.launchedRun()).runId);

  for (const other of [
    { group: `vm0/foreign-${randomUUID().slice(0, 8)}` },
    { runnerId: randomUUID() },
    { heartbeatGeneration: 2 },
  ]) {
    const response = await accept(owned.read(first, other), [200]);
    expect(response.body).toStrictEqual(gone(first));
  }

  mockNow(failedAt + RUNNER_JOB_TERMINAL_GRACE_MS - 1);
  await expect(readMode(owned, first)).resolves.toStrictEqual(
    present(first, null),
  );

  await callbacks.requestAgentComplete(
    {
      runId: next.runId,
      exitCode: 1,
      error: "You've hit your usage limit.",
      failureReason: "usage_limit",
    },
    { authorization: `Bearer ${next.sandboxToken}` },
    [200],
  );
  await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
  await expect(readMode(owned, next)).resolves.toStrictEqual(
    present(next, null),
  );

  await chat.chat.requestDeleteThread(actor, threadId, [204]);
  await expect(readMode(owned, next)).resolves.toStrictEqual(gone(next));
});

test(
  "runner-cancellation-001 reconciles cooperative intent through completion for the original Runner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, null),
    );
    const other = await accept(
      owned.read(execution, {
        group: `vm0/foreign-${randomUUID().slice(0, 8)}`,
      }),
      [200],
    );
    expect(other.body).toMatchObject({
      runId: execution.runId,
      state: "unavailable",
    });
    await runs.requestCancelRun(actor, execution.runId, [200]);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "cooperative"),
    );
    await acknowledge(execution);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected a thread-linked Run");
    }
    await expect(
      runs.readThreadRunOutcome(actor, threadId, execution.runId),
    ).resolves.toMatchObject({
      status: "cancelled",
    });
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      gone(execution),
    );
  },
);

test(
  "runner-cancellation-003 keeps cancellation and original Runner credentials scoped to distinct workspaces",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const peer = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    const other = await owned.launch(peer);
    const denied = await accept(
      owned.read(execution, { token: other.sandboxToken }),
      [401],
    );
    expect(denied.body).toStrictEqual({
      error: {
        code: "UNAUTHORIZED",
        message: "Not authenticated or runId mismatch",
      },
    });
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, null),
    );
    await runs.requestCancelRun(actor, execution.runId, [200]);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "cooperative"),
    );
    await acknowledge(execution);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      gone(execution),
    );
    const executionThreadId =
      executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    const otherThreadId = executionEnvironment(other).OKOU_CHAT_THREAD_ID;
    if (!executionThreadId || !otherThreadId) {
      throw new Error("Expected thread-linked Runs");
    }
    await expect(
      runs.readThreadRunOutcome(actor, executionThreadId, execution.runId),
    ).resolves.toMatchObject({
      status: "cancelled",
    });
    const failedAt = now();
    mockNow(failedAt);
    await callbacks.requestAgentComplete(
      {
        runId: other.runId,
        exitCode: 1,
        error: "test execution failed",
        failureReason: "provider_overloaded",
      },
      { authorization: `Bearer ${other.sandboxToken}` },
      [200],
    );
    await expect(
      runs.readThreadRunOutcome(peer, otherThreadId, other.runId),
    ).resolves.toMatchObject({
      status: "failed",
    });
    await expect(readMode(owned, other)).resolves.toStrictEqual(
      present(other, null),
    );
    mockNow(failedAt + RUNNER_JOB_TERMINAL_GRACE_MS);
    await expect(readMode(owned, other)).resolves.toStrictEqual(gone(other));
  },
);

test(
  "runner-cancellation-010 retains hard cancellation on the original credential after membership deletion",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const owned = await scene();
    const execution = await owned.launch(actor);
    const deliver = await clerkDelivery();
    context.mocks.runnerControl.mockImplementation((action) => {
      return action === "browser/invalidate"
        ? new HttpResponse(null, { status: 409 })
        : undefined;
    });
    await expect(
      deliver("organizationMembership.deleted", {
        organization: { id: actor.orgId },
        public_user_data: { user_id: actor.userId },
      }),
    ).resolves.toBe("OK");
    expectRevocations(execution);
    await expect(readMode(owned, execution)).resolves.toStrictEqual(
      present(execution, "hard"),
    );
  },
);

test(
  "runner-cancellation-011 (1/2) retains hard cancellation in both workspaces of a deleted user",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const alternate = bdd.user({ userId: actor.userId });
    const owned = await scene();
    const first = await owned.launch(actor);
    const other = await owned.launch(alternate);
    const deliver = await clerkDelivery();
    await deliver("user.deleted", { id: actor.userId });
    expectRevocations(first, other);
    await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
    await expect(readMode(owned, other)).resolves.toStrictEqual(gone(other));
    await deliver("user.deleted", { id: actor.userId });
    await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
    await expect(readMode(owned, other)).resolves.toStrictEqual(gone(other));
  },
);

test(
  "runner-cancellation-011 (2/2) leaves workspace peers and unrelated Runs healthy after a user is deleted",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const target = bdd.user();
    const peer = bdd.user({ orgId: target.orgId });
    const foreign = bdd.user();
    const owned = await scene("team");
    const first = await owned.launch(peer);
    await bdd.completeOnboarding(target);
    const other = await owned.launch(foreign);
    const deliver = await clerkDelivery();
    await deliver("user.deleted", { id: target.userId });
    expectRevocations();
    await expect(readMode(owned, first)).resolves.toStrictEqual(
      present(first, null),
    );
    await expect(readMode(owned, other)).resolves.toStrictEqual(
      present(other, null),
    );
  },
);

test(
  "runner-cancellation-012 (1/2) retains hard cancellation for members of a deleted workspace",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const peer = bdd.user({ orgId: actor.orgId });
    const owned = await scene("team");
    const first = await owned.launch(actor);
    const second = await owned.launch(peer);
    const changes = owned.captureBillingCleanup(actor);
    const deliver = await clerkDelivery();
    await deliver("organization.deleted", { id: actor.orgId });
    expect(changes).toMatchObject([{ method: "POST" }, { method: "DELETE" }]);
    expectRevocations(first, second);
    await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
    await expect(readMode(owned, second)).resolves.toStrictEqual(gone(second));
    await deliver("organization.deleted", { id: actor.orgId });
    await expect(readMode(owned, first)).resolves.toStrictEqual(gone(first));
    await expect(readMode(owned, second)).resolves.toStrictEqual(gone(second));
  },
);

test(
  "webhooks-callbacks.bdd-059 cancels a deleted admin's Run while the peer keeps their Chat, Run and Pro plan",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const admin = bdd.user({ orgRole: "org:admin" });
    if (!admin.orgId) {
      throw new Error("Expected the admin's Pro workspace");
    }
    const peer = bdd.user({ orgId: admin.orgId, orgRole: "org:member" });
    const owned = await scene("pro");
    const adminRun = await owned.launch(admin);
    await bdd.completeOnboarding(peer);
    const peerRun = await owned.launch(peer, "claude-sonnet-5-5");
    const threadId = executionEnvironment(peerRun).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the peer's Chat");
    }
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [],
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [
          {
            role: "org:member",
            organization: { id: admin.orgId },
            publicUserData: { userId: peer.userId },
          },
        ],
      },
    );
    const changes = owned.captureBillingCleanup(admin);
    const deliver = await clerkDelivery();
    await expect(deliver("user.deleted", { id: admin.userId })).resolves.toBe(
      "OK",
    );
    expectRevocations(adminRun);

    expect(changes).toStrictEqual([]);
    await expect(runs.readBillingStatus(peer)).resolves.toMatchObject({
      tier: "pro",
      hasSubscription: true,
    });
    const metadata = await chat.chat.readThreadMetadata(peer, threadId);
    expect(metadata).toMatchObject({
      id: threadId,
      selectedModel: "claude-sonnet-5-5",
    });
    await expect(
      runs.readThreadRunOutcome(peer, threadId, peerRun.runId),
    ).resolves.toMatchObject({
      status: "running",
    });
    await expect(readMode(owned, peerRun)).resolves.toStrictEqual(
      present(peerRun, null),
    );
    await expect(readMode(owned, adminRun)).resolves.toStrictEqual(
      gone(adminRun),
    );
  },
);

test(
  "runner-cancellation-012 (2/2) preserves the same member's and another user's Runs in a surviving workspace",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const target = bdd.user();
    const alternate = bdd.user({ userId: target.userId });
    const foreign = bdd.user({ orgId: alternate.orgId });
    const owned = await scene("team");
    await bdd.provisionWorkspace(target);
    const first = await owned.launch(alternate);
    const second = await owned.launch(foreign);
    owned.captureBillingCleanup(target);
    const deliver = await clerkDelivery();
    await deliver("organization.deleted", { id: target.orgId });
    expectRevocations();
    await expect(readMode(owned, first)).resolves.toStrictEqual(
      present(first, null),
    );
    await expect(readMode(owned, second)).resolves.toStrictEqual(
      present(second, null),
    );
  },
);
