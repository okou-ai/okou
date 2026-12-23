import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { jwtVerify } from "jose";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { mockEnv } from "../lib/env";
import { now } from "../lib/time";
import { server } from "../mocks/server";
import { captureAblyPublications } from "../signals/routes/__tests__/helpers/ably-publications";
import { createBddApi } from "../signals/routes/__tests__/helpers/api-bdd";
import { createChatFilesBddApi } from "../signals/routes/__tests__/helpers/api-bdd-chat-files";
import { createChatEventsFixture } from "../signals/routes/__tests__/helpers/chat-events-fixture";
import {
  createApnsProvider,
  registerIosPush,
} from "../signals/routes/__tests__/helpers/ios-push";
import { createRouteMocks } from "../signals/routes/__tests__/helpers/route-test";
import { createRunCompletionFixture } from "../signals/routes/__tests__/helpers/run-completion-fixture";
import { createDeferredPromise } from "../signals/utils";
import { createUniqueStaffOrgIdFixture } from "../test-fixtures/staff-org";
import worker from "../worker";
import { flushApiTasksForTest } from "./api-task-host";
import { localHyperdrive, workerHost } from "./worker-host";
import { testContext } from "./test-context";

const context = testContext();

test("worker-lifecycle-001 serves DB-backed foreground writes through response EOF and a subsequent Worker request", async () => {
  const member = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  const headers = {
    authorization: "Bearer clerk-session",
    "content-type": "application/json",
  };
  const host = workerHost();

  const created = await host.request("/api/chat-threads", {
    method: "POST",
    headers,
    body: JSON.stringify({ title: "Worker foreground", model: null }),
  });
  const createdBody: unknown = await created.json();
  if (
    typeof createdBody !== "object" ||
    createdBody === null ||
    !("id" in createdBody) ||
    typeof createdBody.id !== "string"
  ) {
    throw new Error("Expected the created thread");
  }
  const path = `/api/chat-threads/${createdBody.id}/metadata`;
  const anonymous = workerHost();
  const [metadata, denied] = await Promise.all([
    host.request(path, { headers }),
    anonymous.request(path, {}),
  ]);
  const metadataBody: unknown = await metadata.json();
  await denied.arrayBuffer();
  const settled = await Promise.allSettled([
    ...host.workflows,
    ...anonymous.workflows,
  ]);

  expect(created.status).toBe(201);
  expect(createdBody).toMatchObject({ title: "Worker foreground" });
  expect(denied.status).toBe(401);
  expect(metadata.status).toBe(200);
  expect(metadataBody).toMatchObject({
    id: createdBody.id,
    title: "Worker foreground",
  });
  expect(
    settled.filter((result) => {
      return result.status === "rejected";
    }),
  ).toStrictEqual([]);
});

test("worker-lifecycle-011 keeps database checkout failures private on reads and receiver bootstrap", async () => {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
  );
  const secret = randomBytes(32).toString("hex");
  mockEnv("WECHAT_GATEWAY_SECRET", secret);
  // Use the local PostgreSQL server with a missing database. The Worker still
  // runs the real pg pool and HTTP handler with an untraced local binding.
  const missing = new URL(localHyperdrive().connectionString);
  missing.pathname = `/missing_${randomUUID()}`;
  mockEnv("DATABASE_URL", missing.toString());
  const host = workerHost();
  const headers = {
    authorization: "Bearer clerk-session",
    "content-type": "application/json",
  };
  const body = JSON.stringify({ connectionId: randomUUID() });
  const timestamp = String(Math.floor(now() / 1000));
  const signature = createHmac("sha256", secret)
    .update(`${timestamp}.${body}`)
    .digest("hex");
  const responses = await Promise.all([
    host.request("/api/auth/me", { headers }),
    host.request(`/api/chat-threads/${randomUUID()}/activity-summary`, {
      method: "POST",
      headers,
      body: JSON.stringify({ runId: randomUUID() }),
    }),
    host.request("/api/internal/wechat/receiver", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-wechat-timestamp": timestamp,
        "x-wechat-signature": signature,
      },
      body,
    }),
  ]);

  for (const response of responses) {
    expect(response.status).toBe(500);
    await expect(response.json()).resolves.toStrictEqual({
      error: "Internal server error",
    });
  }
  expect(host.workflowKeys).toStrictEqual([]);
});

test("the API Worker signs badge pushes through its private APNs binding and retains the device after unverified failures", async () => {
  const apns = createApnsProvider(context);
  const directRequests: string[] = [];
  server.use(
    http.all("https://api.push.apple.com/*", ({ request }) => {
      directRequests.push(request.method);
      return HttpResponse.error();
    }),
  );
  captureAblyPublications(context);
  const orgId = `org_${randomUUID()}`;
  const actor = createBddApi(context).user({ orgId });
  const thread = await createChatFilesBddApi(context).createThread(actor, {
    title: "Worker badge delivery",
    model: null,
  });
  const deviceToken = randomBytes(32).toString("hex");
  await registerIosPush(
    context,
    { userId: actor.userId, orgId },
    { deviceToken },
  );

  const bound = workerHost({ apnsProvider: apns.handler });
  async function changeArchive(action: "archive" | "unarchive", host = bound) {
    const response = await host.request(
      `/api/chat-threads/${thread.id}/${action}`,
      {
        method: "POST",
        headers: { authorization: "Bearer clerk-session" },
      },
    );
    expect(response.status).toBe(204);
    // The badge attempt is observable at response time, before any host drain.
  }

  // A missing binding must never fall back to a device URL in the API Worker.
  await changeArchive("archive", workerHost());
  expect(directRequests).toStrictEqual([]);
  expect(apns.requests).toHaveLength(0);

  // The same rejection is authoritative only inside Apple's response budget.
  apns.responses.push(
    {
      status: 410,
      body: JSON.stringify({ reason: "Unregistered" }).padEnd(4097),
    },
    {
      status: 307,
      location: `https://api.push.apple.com/3/device/${"00".repeat(32)}`,
    },
    { status: 200 },
    { status: 410, reason: "Unregistered" },
  );
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(1);
  await changeArchive("archive");
  expect(apns.requests).toHaveLength(2);
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(3);
  await changeArchive("archive");
  expect(apns.requests).toHaveLength(4);
  for (const { path, headers, payload } of apns.requests) {
    expect(path).toBe(`/3/device/${deviceToken}`);
    expect(JSON.stringify(headers)).not.toContain(deviceToken);
    expect(headers["apns-topic"]).toBe("ai.okou.ios");
    expect(payload).toStrictEqual({ aps: { badge: 0 } });
    expect(headers.authorization).toMatch(/^bearer /u);
    const token = headers.authorization?.replace(/^bearer /u, "") ?? "";
    const { protectedHeader } = await jwtVerify(token, apns.publicKey, {
      algorithms: ["ES256"],
      issuer: "TESTTEAM01",
    });
    expect(protectedHeader.kid).toBe(apns.keyId);
  }
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(4);
  expect(directRequests).toStrictEqual([]);
});

// Chat delivery invalidates indicators. Settlement refreshes authorization cards.
function captureTerminalSignals() {
  const signals: string[] = [];
  captureAblyPublications(context, {
    onPublish({ name }) {
      if (
        name === "chatIndicatorsChanged" ||
        name === "desktopShellAuthorizationChanged"
      ) {
        signals.push(name);
      }
    },
  });
  return signals;
}

async function recoverWebTasks(keys: readonly string[]) {
  const recovery = workerHost();
  for (const key of keys) {
    await expect(recovery.tasks.consumeContinuation(key)).resolves.toBe(
      "completed",
    );
    await expect(recovery.tasks.consumeContinuation(key)).resolves.toBe("idle");
  }
}

test("a Web send reaches the Runner once across retries when Workflow wakes fail", async () => {
  const fixture = createChatEventsFixture(context);
  const { actor } = await fixture.entitledNativeChatActor();
  const thread = await fixture.chat.createThread(actor, {
    title: "Direct Web launch",
    model: "claude-fable-5-1",
  });
  const clientEventId = randomUUID();
  const prompt = "Launch before a Workflow can claim the send";
  const body = JSON.stringify({
    threadId: thread.id,
    clientEventId,
    prompt,
    hasTextContent: true,
    userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
  });
  async function send() {
    const host = workerHost({ taskBinding: "reject" });
    const response = await host.request("/api/chat/events", {
      method: "POST",
      headers: {
        authorization: "Bearer clerk-session",
        "content-type": "application/json",
      },
      body,
    });
    expect(response.status).toBe(201);
    await expect(response.json()).resolves.toMatchObject({
      threadId: thread.id,
    });
    return host;
  }

  await flushApiTasksForTest();
  const publications = captureAblyPublications(context);
  const first = await send();
  expect(publications).toStrictEqual([]);
  const { events } = await fixture.chat.listThreadEvents(actor, thread.id);
  const claimed = events.filter((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.revokesEventId === clientEventId
    );
  });
  expect(claimed).toHaveLength(1);
  const runId = claimed[0]?.runId;
  if (!runId) {
    throw new Error("Expected the committed Web input to launch");
  }
  const { execution, sandboxHeaders } = await fixture.runExecution(runId);
  expect(execution.prompt).toContain(prompt);
  const retry = await send();
  expect(retry.workflowKeys).toHaveLength(0);
  const repeated = await fixture.chat.listThreadEvents(actor, thread.id);
  expect(
    repeated.events.filter((event) => {
      return event.revokesEventId === clientEventId;
    }),
  ).toStrictEqual(claimed);
  // A fresh Worker can deliver every follow-up without repeating the pick.
  expect(first.workflowKeys).toHaveLength(3);
  expect(new Set(first.workflowKeys).size).toBe(3);
  await recoverWebTasks(first.workflowKeys);
  expect(publications).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({ name: "chatIndicatorsChanged" }),
      expect.objectContaining({ name: "desktopShellAuthorizationChanged" }),
      expect.objectContaining({ name: "threadListChanged" }),
      expect.objectContaining({
        name: `chatThreadMessageCreated:${thread.id}`,
        data: { syncThroughSeqId: expect.any(Number) },
      }),
    ]),
  );
  await fixture.completeChatRunOk(runId, sandboxHeaders);
});

test("a Web send returns 201 while pending indicators, list updates and template analytics are blocked", async () => {
  const fixture = createChatEventsFixture(context);
  const { actor } = await fixture.entitledNativeChatActor({
    orgId: createUniqueStaffOrgIdFixture(),
  });
  const thread = await fixture.chat.createThread(actor, {
    title: "Template usage",
    model: "claude-fable-5-1",
  });
  await flushApiTasksForTest();
  const captures: unknown[] = [];
  const release = createDeferredPromise<void>(context.signal);
  const pending = createDeferredPromise<void>(context.signal);
  const list = createDeferredPromise<void>(context.signal);
  const analytics = createDeferredPromise<void>(context.signal);
  context.mocks.ably.publish.mockImplementation((topic) => {
    if (topic === "chatIndicatorsChanged" && !pending.settled()) {
      pending.resolve();
    }
    if (topic === "threadListChanged" && !list.settled()) {
      list.resolve();
    }
    return release.promise;
  });
  mockEnv("ENV", "production");
  mockEnv("POSTHOG_HOST", "https://analytics.example.com");
  mockEnv("POSTHOG_KEY", "test-analytics-key");
  server.use(
    http.post("https://analytics.example.com/batch/", async ({ request }) => {
      captures.push(await request.json());
      analytics.resolve();
      await release.promise;
      return HttpResponse.json({ status: 1 });
    }),
  );
  const host = workerHost();
  const clientEventId = randomUUID();
  const prompt = "Make a deck";
  const templateId = "template:html-ppt-schoolhouse";
  const response = await host.request("/api/chat/events", {
    method: "POST",
    headers: {
      authorization: "Bearer clerk-session",
      "content-type": "application/json",
    },
    body: JSON.stringify({
      threadId: thread.id,
      clientEventId,
      prompt,
      hasTextContent: true,
      userMessage: {
        version: 1,
        parts: [
          { type: "text", text: prompt },
          {
            type: "template",
            titleSnapshot: "Private title",
            template: { type: "presentation", selection: { templateId } },
          },
        ],
      },
    }),
  });
  expect(response.status).toBe(201);
  await response.arrayBuffer();
  await Promise.all([pending.promise, list.promise, analytics.promise]);
  release.resolve();
  await flushApiTasksForTest();
  expect(captures).toMatchObject([
    {
      batch: [
        {
          event: "template_used",
          distinct_id: actor.userId,
          properties: {
            thread_id: thread.id,
            source_event_id: clientEventId,
            template_category: "presentation",
            template_id: templateId,
            dispatch_path: "queued-claim",
          },
        },
      ],
    },
  ]);
  expect(JSON.stringify(captures)).not.toContain("Private title");
  expect(JSON.stringify(captures)).not.toContain(prompt);
  const { events } = await fixture.chat.listThreadEvents(actor, thread.id);
  const runId = events.find((event) => {
    return event.revokesEventId === clientEventId;
  })?.runId;
  if (!runId) {
    throw new Error("Expected the selected template to launch");
  }
  const { sandboxHeaders } = await fixture.runExecution(runId);
  await fixture.completeChatRunOk(runId, sandboxHeaders);
});

test("worker-lifecycle-009 leaves delivery and settlement for fresh Workers when the Guest disconnects and wakes fail", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish this turn" });
  const signals = captureTerminalSignals();
  const client = new AbortController();
  const started = createDeferredPromise<void>(context.signal);
  const host = workerHost({
    onFirstTask: started.resolve,
    taskBinding: "reject",
  });
  const response = host.request("/api/webhooks/run/complete", {
    method: "POST",
    signal: client.signal,
    headers: {
      authorization: `Bearer ${run.execution.sandboxToken}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
  });

  // An unsuccessful handoff must leave both effects unclaimed.
  await started.promise;
  client.abort();
  await response;
  run.trackedEntry.done = true;
  expect(host.workflows).toHaveLength(0);
  expect(signals).toStrictEqual([]);
  expect(host.workflowKeys).toHaveLength(1);
  const delivery = workerHost({ taskBinding: "reject" });
  const [id] = host.workflowKeys;
  await expect(delivery.tasks.consumeContinuation(id)).resolves.toBe(
    "completed",
  );
  await expect(delivery.tasks.consumeContinuation(id)).resolves.toBe("idle");
  expect(signals).toStrictEqual(["chatIndicatorsChanged"]);

  // Delivery also wakes the released-slot pick and push. Recover each key once.
  const recovery = workerHost();
  for (const key of delivery.workflowKeys) {
    await expect(recovery.tasks.consumeContinuation(key)).resolves.toBe(
      "completed",
    );
    await expect(recovery.tasks.consumeContinuation(key)).resolves.toBe("idle");
  }
  expect(signals).toStrictEqual([
    "chatIndicatorsChanged",
    "desktopShellAuthorizationChanged",
  ]);
  const rows = await createChatFilesBddApi(context).listThreadEventRows(
    member.actor,
    run.threadId,
  );
  expect(
    rows.filter((row) => {
      return row.runId === run.runId && row.eventType === "run.completed";
    }),
  ).toHaveLength(1);
});

test.each(["bound", "unbound"] as const)(
  "worker-lifecycle-010 concurrent completion retries return the same committed terminal event (%s)",
  checkConcurrentCompletion,
);

async function checkConcurrentCompletion(taskBinding: "bound" | "unbound") {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish exactly once" });
  const signals = captureTerminalSignals();
  const hosts = [workerHost({ taskBinding }), workerHost({ taskBinding })];
  const responses = await Promise.all(
    hosts.map(async (host) => {
      const response = await host.request("/api/webhooks/run/complete", {
        method: "POST",
        headers: {
          authorization: `Bearer ${run.execution.sandboxToken}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
      });
      expect(response.status).toBe(200);
      return await response.json();
    }),
  );
  if (taskBinding === "bound") {
    await flushApiTasksForTest();
  }
  run.trackedEntry.done = true;
  expect(signals).toStrictEqual([
    "chatIndicatorsChanged",
    "desktopShellAuthorizationChanged",
  ]);
  const rows = await createChatFilesBddApi(context).listThreadEventRows(
    member.actor,
    run.threadId,
  );
  expect(responses).toStrictEqual([
    { success: true, status: "completed" },
    { success: true, status: "completed" },
  ]);
  expect(
    rows.filter((row) => {
      return row.runId === run.runId && row.eventType === "run.completed";
    }),
  ).toHaveLength(1);
}

test("worker-lifecycle-008 dispatches only due jobs and reports a failure without retrying its sibling", async () => {
  const host = workerHost();
  const paths: string[] = [];
  const successes: string[] = [];
  let retry = true;
  const tick = worker.scheduled(
    {
      cron: "*/5 * * * *",
      scheduledTime: now(),
      noRetry() {
        retry = false;
      },
    },
    { HYPERDRIVE: localHyperdrive() },
    {
      exports: {
        default: {
          async fetch(input, init) {
            const request = new Request(input, init);
            const path = new URL(request.url).pathname;
            paths.push(path);
            if (path === "/api/cron/process-get-started-tasks") {
              return new Response(null, { status: 503 });
            }
            const response = await host.request(path, {
              method: request.method,
              headers: request.headers,
            });
            if (response.ok) {
              successes.push(path);
            }
            return response;
          },
        },
      },
    },
  );
  await expect(tick).rejects.toMatchObject({
    errors: [
      new Error("Cron /api/cron/process-get-started-tasks returned HTTP 503"),
    ],
  });
  expect(paths.sort()).toStrictEqual([
    "/api/cron/process-get-started-tasks",
    "/api/cron/prune-memory-versions",
  ]);
  expect(successes).toStrictEqual(["/api/cron/prune-memory-versions"]);
  expect(retry).toBeFalsy();
});

test("the task RPC survives a lost wakeup and admits one monitor per UTC occurrence", async () => {
  const scheduledTime = now();
  const producer = workerHost();
  await expect(producer.tasks.admitMonitor(scheduledTime)).resolves.toBe(
    "admitted",
  );

  // Drop the first host before consumption. A later Workflow can recover a
  // pending occurrence even when delivery of the original tick is replayed.
  const next = workerHost();
  await expect(
    next.tasks.admitMonitor(scheduledTime, true),
  ).resolves.toStrictEqual({
    outcome: "duplicate",
    workflowProgress: true,
    continuations: true,
  });
  await expect(next.tasks.admitMonitor(scheduledTime)).resolves.toBe(
    "duplicate",
  );
  const consumers = await Promise.all([
    next.tasks.consumeMonitor(scheduledTime),
    workerHost().tasks.consumeMonitor(scheduledTime),
  ]);
  expect(consumers.sort()).toStrictEqual(["completed", "idle"]);
  const replay = workerHost();
  await expect(replay.tasks.admitMonitor(scheduledTime)).resolves.toBe(
    "duplicate",
  );
  await expect(replay.tasks.consumeMonitor(scheduledTime)).resolves.toBe(
    "idle",
  );
  await expect(replay.tasks.admitMonitor(scheduledTime + 60_000)).resolves.toBe(
    "admitted",
  );
  await expect(
    replay.tasks.consumeMonitor(scheduledTime + 60_000),
  ).resolves.toBe("completed");
  expect(producer.workflows).toHaveLength(0);
  expect(next.workflows).toHaveLength(0);
  expect(replay.workflows).toHaveLength(0);
});
