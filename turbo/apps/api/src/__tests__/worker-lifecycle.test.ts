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
import worker from "../worker";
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
  expect(created.status).toBe(201);
  expect(createdBody).toMatchObject({ title: "Worker foreground" });
  expect(denied.status).toBe(401);
  expect(metadata.status).toBe(200);
  expect(metadataBody).toMatchObject({
    id: createdBody.id,
    title: "Worker foreground",
  });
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
function captureTerminalSignals(onDelivery?: () => Promise<void>) {
  const signals: string[] = [];
  captureAblyPublications(context, {
    onPublish({ name }) {
      if (
        name === "chatIndicatorsChanged" ||
        name === "desktopShellAuthorizationChanged"
      ) {
        signals.push(name);
        if (name === "chatIndicatorsChanged") {
          return onDelivery?.();
        }
      }
    },
  });
  return signals;
}

test("a Web send reaches the Runner before responding and a retry cannot launch it twice", async () => {
  const fixture = createChatEventsFixture(context);
  const { actor } = await fixture.entitledNativeChatActor();
  const thread = await fixture.chat.createThread(actor, {
    title: "Direct Web launch",
    model: "claude-fable-5-1",
  });
  const clientEventId = randomUUID();
  const prompt = "Launch from the HTTP request";
  const body = JSON.stringify({
    threadId: thread.id,
    clientEventId,
    prompt,
    hasTextContent: true,
    userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
  });
  async function send() {
    const host = workerHost();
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
  }

  await send();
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
  await send();
  const repeated = await fixture.chat.listThreadEvents(actor, thread.id);
  expect(
    repeated.events.filter((event) => {
      return event.revokesEventId === clientEventId;
    }),
  ).toStrictEqual(claimed);
  await fixture.completeChatRunOk(runId, sandboxHeaders);
});

test("a failed cancellation publication fails the request without rolling back the cancellation", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Cancel this run" });
  const publications = captureAblyPublications(context, { reject: true });
  const response = await workerHost().request(`/api/runs/${run.runId}/cancel`, {
    method: "POST",
    headers: { authorization: "Bearer clerk-session" },
  });
  expect(response.status).toBe(500);
  await expect(response.json()).resolves.toStrictEqual({
    error: "Internal server error",
  });
  expect(
    publications.filter(({ name }) => {
      return name === "cancel";
    }),
  ).toHaveLength(1);
  await expect(
    member.readRunOutcome(run.threadId, run.runId),
  ).resolves.toMatchObject({ status: "cancelled" });
});

test("worker-lifecycle-009 holds the completion response until delivery and settlement finish", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish this turn" });
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  const signals = captureTerminalSignals(() => {
    started.resolve();
    return release.promise;
  });
  const host = workerHost();
  const response = host.request("/api/webhooks/run/complete", {
    method: "POST",
    headers: {
      authorization: `Bearer ${run.execution.sandboxToken}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
  });

  const first = await Promise.race([
    started.promise.then(() => {
      return "delivery";
    }),
    response.then(() => {
      return "response";
    }),
  ]);
  release.resolve();
  const receipt = await response;
  run.trackedEntry.done = true;
  expect(first).toBe("delivery");
  expect(receipt.status).toBe(200);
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

test("worker-lifecycle-010 concurrent completion retries return the same committed terminal event", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish exactly once" });
  const signals = captureTerminalSignals();
  const hosts = [workerHost(), workerHost()];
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
});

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

test("the minute Cron runs the chat queue monitor once and awaits its HTTP result", async () => {
  const calls: string[] = [];
  const monitor = "/api/cron/monitor-chat-event-queue";
  const tick = worker.scheduled(
    { cron: "* * * * *", scheduledTime: now(), noRetry() {} },
    { HYPERDRIVE: localHyperdrive() },
    {
      exports: {
        default: {
          fetch(input, init) {
            const path = new URL(new Request(input, init).url).pathname;
            calls.push(path);
            return Promise.resolve(
              new Response(null, { status: path === monitor ? 503 : 200 }),
            );
          },
        },
      },
    },
  );
  await expect(tick).rejects.toMatchObject({
    errors: [new Error(`Cron ${monitor} returned HTTP 503`)],
  });
  expect(
    calls.filter((path) => {
      return path === monitor;
    }),
  ).toStrictEqual([monitor]);
});
