import { randomUUID } from "node:crypto";
import {
  RUNNER_CONTROL_MAX_BODY_BYTES,
  RUNNER_CONTROL_MAX_RUNS,
  runnerBrowserInvalidateSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { RUNNER_HEARTBEAT_GENERATION_HEADER } from "@okouai/api-contracts/contracts/runner-primitives";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { withNowScopeForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, joinAll } from "../../utils";
import { invalidateRunnerBrowsers } from "../runner-control";

const context = testContext();
function runner() {
  return {
    hostname: "runner-a.okou.app",
    runnerId: randomUUID(),
    heartbeatGeneration: 7,
  };
}
const path =
  "https://:host.okou.app/runners/:id/control/runs/browser/invalidate";

function recipients(count: number, owner = runner()) {
  return Array.from({ length: count }, () => {
    return { ...owner, runId: randomUUID() };
  });
}

test("batches concurrent 13/12 overlapping deliveries by process and splits a larger sweep without losing IDs", async () => {
  const owner = runner();
  const shared = recipients(1, owner);
  const first = randomUUID();
  const second = randomUUID();
  const large = randomUUID();
  const a = recipients(6, owner);
  const b = recipients(6);
  const c = recipients(11, { ...owner, heartbeatGeneration: 8 });
  const many = recipients(2 * RUNNER_CONTROL_MAX_RUNS + 1);
  const received: unknown[] = [];
  const both = createDeferredPromise<void>(context.signal);
  let inFlight = 0;
  let peak = 0;
  server.use(
    http.post(path, async ({ request }) => {
      const body = await request.text();
      const batch = runnerBrowserInvalidateSchema.parse(JSON.parse(body));
      received.push({
        url: request.url,
        generation: request.headers.get(RUNNER_HEARTBEAT_GENERATION_HEADER),
        withinLimit:
          new TextEncoder().encode(body).byteLength <=
          RUNNER_CONTROL_MAX_BODY_BYTES,
        ...batch,
      });
      if (batch.instanceId === large) {
        inFlight++;
        peak = Math.max(peak, inFlight);
        if (inFlight === 2) {
          both.resolve();
        }
        await both.promise;
        inFlight--;
      }
      return HttpResponse.json({ unresolvedRunIds: [] });
    }),
  );

  const results = await joinAll([
    invalidateRunnerBrowsers(
      [...shared, ...a, ...b, ...shared],
      { instanceId: first },
      context.signal,
    ),
    invalidateRunnerBrowsers(
      [...shared, ...c],
      { instanceId: second },
      context.signal,
    ),
    invalidateRunnerBrowsers(many, { instanceId: large }, context.signal),
  ]);
  expect(results).toMatchObject([
    { batches: 2, requests: 2, unresolved: 0 },
    { batches: 2, requests: 2, unresolved: 0 },
    { batches: 3, requests: 3, unresolved: 0 },
  ]);
  expect(peak).toBe(2);
  function expected(instanceId: string, runs: typeof many) {
    const [target] = runs;
    if (!target) {
      throw new Error("Expected recipients");
    }
    return {
      url: `https://${target.hostname}/runners/${target.runnerId}/control/runs/browser/invalidate`,
      generation: String(target.heartbeatGeneration),
      withinLimit: true,
      instanceId,
      runIds: runs.map((run) => {
        return run.runId;
      }),
    };
  }
  expect(received).toHaveLength(7);
  expect(received).toStrictEqual(
    expect.arrayContaining([
      expected(first, [...shared, ...a]),
      expected(first, b),
      expected(second, shared),
      expected(second, c),
      expected(large, many.slice(0, RUNNER_CONTROL_MAX_RUNS)),
      expected(
        large,
        many.slice(RUNNER_CONTROL_MAX_RUNS, 2 * RUNNER_CONTROL_MAX_RUNS),
      ),
      expected(large, many.slice(2 * RUNNER_CONTROL_MAX_RUNS)),
    ]),
  );
});

test("distinguishes missing and malformed destinations and never follows a redirect or retries foreign IDs", async () => {
  const owner = runner();
  const runs = recipients(2, owner);
  const scope = { instanceId: randomUUID() };
  const urls: string[] = [];
  server.use(
    http.post(path, ({ request }) => {
      urls.push(request.url);
      return urls.length === 1
        ? new HttpResponse(null, {
            status: 307,
            headers: { location: request.url.replace("runner-a", "runner-b") },
          })
        : HttpResponse.json({ unresolvedRunIds: [randomUUID()] });
    }),
  );
  const result = await invalidateRunnerBrowsers(
    [
      ...runs,
      { ...owner, runId: randomUUID(), hostname: "invalid/path" },
      { ...owner, runId: randomUUID(), heartbeatGeneration: null },
      {
        runId: randomUUID(),
        hostname: null,
        runnerId: null,
        heartbeatGeneration: null,
      },
    ],
    scope,
    context.signal,
  );
  expect(result).toStrictEqual({
    unassigned: 1,
    invalid: 2,
    batches: 1,
    requests: 1,
    unresolved: 4,
  });
  await expect(
    invalidateRunnerBrowsers(runs, scope, context.signal),
  ).resolves.toMatchObject({ requests: 1, unresolved: 2 });
  const original = `https://${owner.hostname}/runners/${owner.runnerId}/control/runs/browser/invalidate`;
  expect(urls).toStrictEqual([original, original]);
});

test("repeats an ambiguous idempotent delivery once and counts a persistent failure", async () => {
  const runs = recipients(2);
  const scope = { instanceId: randomUUID() };
  const bodies: unknown[] = [];
  server.use(
    http.post(path, async ({ request }) => {
      bodies.push(await request.json());
      return bodies.length === 1
        ? HttpResponse.error()
        : new HttpResponse(null, { status: 503 });
    }),
  );
  await expect(
    invalidateRunnerBrowsers(runs, scope, context.signal),
  ).resolves.toMatchObject({ requests: 2, unresolved: 2 });
  const expected = {
    ...scope,
    runIds: runs.map((run) => {
      return run.runId;
    }),
  };
  expect(bodies).toStrictEqual([expected, expected]);
});

test("a shared deadline leaves queued batches unresolved and caller cancellation still propagates", async () => {
  const deadline = new AbortController();
  const runs = recipients(2 * RUNNER_CONTROL_MAX_RUNS + 1);
  const scope = { instanceId: randomUUID() };
  let requests = 0;
  server.use(
    http.post(path, () => {
      requests++;
      deadline.abort();
      return new HttpResponse(null, { status: 503 });
    }),
  );
  const result = await withNowScopeForTest(
    async () => {
      return await invalidateRunnerBrowsers(runs, scope, context.signal);
    },
    {
      value: undefined,
      startDeadline: () => {
        return deadline.signal;
      },
    },
  );
  expect(result).toMatchObject({
    batches: 3,
    requests: 2,
    unresolved: runs.length,
  });
  expect(requests).toBeLessThanOrEqual(2);
  await expect(
    invalidateRunnerBrowsers(runs, scope, AbortSignal.abort()),
  ).rejects.toMatchObject({ name: "AbortError" });
});
