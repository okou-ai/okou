import { randomUUID } from "node:crypto";
import {
  RUNNER_CONTROL_MAX_BODY_BYTES,
  RUNNER_CONTROL_MAX_RUNS,
  runnerBrowserInvalidateSchema,
  runnerConnectorRuntimeWakeSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { RUNNER_HEARTBEAT_GENERATION_HEADER } from "@okouai/api-contracts/contracts/runner-primitives";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { withNowScopeForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, joinAll } from "../../utils";
import { sendRunnerControl } from "../runner-control";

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
    sendRunnerControl(
      [...shared, ...a, ...b, ...shared],
      { path: "runs/browser/invalidate", instanceId: first },
      context.signal,
    ),
    sendRunnerControl(
      [...shared, ...c],
      { path: "runs/browser/invalidate", instanceId: second },
      context.signal,
    ),
    sendRunnerControl(
      many,
      { path: "runs/browser/invalidate", instanceId: large },
      context.signal,
    ),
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
  const scope = {
    path: "runs/browser/invalidate" as const,
    instanceId: randomUUID(),
  };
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
  const result = await sendRunnerControl(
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
    sendRunnerControl(runs, scope, context.signal),
  ).resolves.toMatchObject({ requests: 1, unresolved: 2 });
  const original = `https://${owner.hostname}/runners/${owner.runnerId}/control/runs/browser/invalidate`;
  expect(urls).toStrictEqual([original, original]);
});

test("splits authorized target pairs and retries only the missing Run within its original scope", async () => {
  const runs = recipients(5);
  const extra = recipients(1, runs[0]);
  const ids = runs.map(({ runId }) => {
    return runId;
  });
  const targets = Array.from({ length: 256 }, () => {
    return { kind: "custom" as const, customConnectorId: randomUUID() };
  });
  const builtin = { kind: "builtin" as const, connectorSlug: "notion" };
  const other = { kind: "builtin" as const, connectorSlug: "figma" };
  const received: unknown[] = [];
  server.use(
    http.post(
      "https://:host.okou.app/runners/:id/control/runs/connector-runtime/wake",
      async ({ request }) => {
        const batch = runnerConnectorRuntimeWakeSchema.parse(
          await request.json(),
        );
        received.push(batch);
        return HttpResponse.json({
          unresolvedRunIds:
            batch.runIds.length === 4 ? batch.runIds.slice(1, 2) : [],
        });
      },
    ),
  );

  const [primary, separate] = await joinAll([
    sendRunnerControl(
      [...runs, ...runs],
      { path: "runs/connector-runtime/wake", targets: [...targets, builtin] },
      context.signal,
    ),
    sendRunnerControl(
      extra,
      { path: "runs/connector-runtime/wake", targets: [other] },
      context.signal,
    ),
  ]);
  expect(primary).toMatchObject({ batches: 3, requests: 4, unresolved: 0 });
  expect(separate).toMatchObject({ batches: 1, requests: 1, unresolved: 0 });
  expect(received).toHaveLength(5);
  expect(received).toStrictEqual(
    expect.arrayContaining([
      { runIds: ids.slice(0, 4), targets },
      { runIds: ids.slice(4), targets },
      { runIds: ids.slice(1, 2), targets },
      { runIds: ids, targets: [builtin] },
      {
        runIds: extra.map(({ runId }) => {
          return runId;
        }),
        targets: [other],
      },
    ]),
  );
});

test("a stale process cannot redirect or retry a cancellation on its replacement", async () => {
  const original = runner();
  const runs = recipients(2, original);
  const attempts: unknown[] = [];
  server.use(
    http.post(
      "https://:host.okou.app/runners/:id/control/runs/cancel",
      async ({ request }) => {
        attempts.push([
          request.url,
          request.headers.get(RUNNER_HEARTBEAT_GENERATION_HEADER),
          await request.json(),
        ]);
        return new HttpResponse(null, { status: 409 });
      },
    ),
  );
  await expect(
    sendRunnerControl(
      runs,
      { path: "runs/cancel", mode: "hard" },
      context.signal,
    ),
  ).resolves.toMatchObject({ requests: 1, unresolved: 2 });
  expect(attempts).toStrictEqual([
    [
      `https://${original.hostname}/runners/${original.runnerId}/control/runs/cancel`,
      String(original.heartbeatGeneration),
      {
        mode: "hard",
        runIds: runs.map(({ runId }) => {
          return runId;
        }),
      },
    ],
  ]);
});

test("repeats an ambiguous idempotent delivery once and counts a persistent failure", async () => {
  const runs = recipients(2);
  const scope = {
    path: "runs/browser/invalidate" as const,
    instanceId: randomUUID(),
  };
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
    sendRunnerControl(runs, scope, context.signal),
  ).resolves.toMatchObject({ requests: 2, unresolved: 2 });
  const expected = {
    instanceId: scope.instanceId,
    runIds: runs.map((run) => {
      return run.runId;
    }),
  };
  expect(bodies).toStrictEqual([expected, expected]);
});

test("retries a transient rejection while another Runner is still handling its first request", async () => {
  const busy = runner();
  const retried = createDeferredPromise<void>(context.signal);
  let attempts = 0;
  server.use(
    http.post(path, async ({ params }) => {
      if (params.id === busy.runnerId) {
        await retried.promise;
      } else if (++attempts === 1) {
        return new HttpResponse(null, { status: 503 });
      } else {
        retried.resolve();
      }
      return HttpResponse.json({ unresolvedRunIds: [] });
    }),
  );

  const result = await sendRunnerControl(
    [...recipients(1), ...recipients(1, busy)],
    { path: "runs/browser/invalidate", instanceId: randomUUID() },
    context.signal,
  );
  expect(result).toMatchObject({ requests: 3, unresolved: 0 });
});

const inputPath =
  "https://:host.okou.app/runners/:id/control/runs/active-input";

function sweepInputs(
  runs: ReturnType<typeof recipients>,
  minute: number,
  deadline: AbortSignal,
) {
  return withNowScopeForTest(
    async () => {
      return await sendRunnerControl(
        runs,
        { path: "runs/active-input" },
        context.signal,
      );
    },
    {
      value: minute * 60_000,
      startDeadline: () => {
        return deadline;
      },
    },
  );
}

test("wakes a healthy Runner before retries exhaust the input sweep deadline", async () => {
  const deadline = new AbortController();
  const healthy = runner();
  const runs = [...recipients(1), ...recipients(1), ...recipients(1, healthy)];
  const attempted = new Set<string>();
  const bothRetrying = createDeferredPromise<void>(context.signal);
  let retries = 0;
  server.use(
    http.post(inputPath, async ({ params, request }) => {
      // One retry can overlap the healthy request. Expire the budget when
      // both slots are occupied by retries.
      if (attempted.has(request.url)) {
        if (++retries === 2) {
          deadline.abort();
          bothRetrying.resolve();
        }
        await bothRetrying.promise;
      }
      attempted.add(request.url);
      return params.id === healthy.runnerId
        ? HttpResponse.json({ unresolvedRunIds: [] })
        : HttpResponse.error();
    }),
  );

  const result = await sweepInputs(runs, 0, deadline.signal);
  expect(attempted.size).toBe(3);
  expect(result).toMatchObject({ batches: 3, requests: 5, unresolved: 2 });
});

test("the next minute reaches a healthy Runner skipped when initial requests consumed the entire budget", async () => {
  const healthy = runner();
  const runs = [runner(), runner(), runner(), runner(), healthy].flatMap(
    (owner) => {
      return recipients(1, owner);
    },
  );
  const results = [];
  for (const minute of [0, 1]) {
    const deadline = new AbortController();
    let timeouts = 0;
    server.use(
      http.post(inputPath, ({ params }) => {
        if (params.id === healthy.runnerId) {
          return HttpResponse.json({ unresolvedRunIds: [] });
        }
        timeouts++;
        if (timeouts === 4) {
          deadline.abort();
        }
        return HttpResponse.error();
      }),
    );
    results.push(await sweepInputs(runs, minute, deadline.signal));
  }
  expect(results).toMatchObject([{ unresolved: 5 }, { unresolved: 4 }]);
});

test("a shared deadline leaves queued batches unresolved and caller cancellation still propagates", async () => {
  const deadline = new AbortController();
  const runs = recipients(2 * RUNNER_CONTROL_MAX_RUNS + 1);
  const scope = {
    path: "runs/browser/invalidate" as const,
    instanceId: randomUUID(),
  };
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
      return await sendRunnerControl(runs, scope, context.signal);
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
    sendRunnerControl(runs, scope, AbortSignal.abort()),
  ).rejects.toMatchObject({ name: "AbortError" });
});
