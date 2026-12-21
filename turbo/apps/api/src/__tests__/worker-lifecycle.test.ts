import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";

import { now } from "../lib/time";
import { createChatFilesBddApi } from "../signals/routes/__tests__/helpers/api-bdd-chat-files";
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
  const settled = await Promise.allSettled([
    ...host.background,
    ...anonymous.background,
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

test("worker-lifecycle-009 persists the terminal chat event when the Guest disconnects during completion", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish this turn" });
  const client = new AbortController();
  const started = createDeferredPromise<void>(context.signal);
  const host = workerHost({ onFirstTask: started.resolve });
  const response = host.request("/api/webhooks/run/complete", {
    method: "POST",
    signal: client.signal,
    headers: {
      authorization: `Bearer ${run.execution.sandboxToken}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
  });

  // A disconnected caller leaves only the work retained by the Worker host.
  await started.promise;
  client.abort();
  await Promise.all(host.background);
  const rows = await createChatFilesBddApi(context).listThreadEventRows(
    member.actor,
    run.threadId,
  );
  await response;
  run.trackedEntry.done = true;
  expect(
    rows.filter((row) => {
      return row.runId === run.runId && row.eventType === "run.completed";
    }),
  ).toHaveLength(1);
});

test("worker-lifecycle-008 dispatches only due jobs and reports a failure without retrying its sibling", async () => {
  const host = workerHost();
  const paths: string[] = [];
  const work: Promise<unknown>[] = [];
  let retry = true;
  worker.scheduled(
    {
      cron: "*/5 * * * *",
      scheduledTime: now(),
      noRetry() {
        retry = false;
      },
    },
    { HYPERDRIVE: localHyperdrive() },
    {
      waitUntil(task) {
        work.push(task);
      },
      exports: {
        default: {
          async fetch(input, init) {
            const request = new Request(input, init);
            const path = new URL(request.url).pathname;
            paths.push(path);
            if (path === "/api/cron/process-get-started-tasks") {
              return new Response(null, { status: 503 });
            }
            return await host.request(path, {
              method: request.method,
              headers: request.headers,
            });
          },
        },
      },
    },
  );
  const results = await Promise.allSettled(work);
  expect(paths.sort()).toStrictEqual([
    "/api/cron/process-get-started-tasks",
    "/api/cron/prune-memory-versions",
  ]);
  expect(results).toContainEqual({ status: "fulfilled", value: undefined });
  expect(results).toContainEqual({
    status: "rejected",
    reason: new Error(
      "Cron /api/cron/process-get-started-tasks returned HTTP 503",
    ),
  });
  expect(retry).toBeFalsy();
});
