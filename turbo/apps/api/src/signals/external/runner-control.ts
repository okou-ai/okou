import {
  RUNNER_CONTROL_MAX_BODY_BYTES,
  RUNNER_CONTROL_MAX_RUNS,
  runnerBrowserInvalidateSchema,
  runnerControlResultSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { isCanonicalRunnerHostname } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  runnerHeartbeatGenerationSchema,
  RUNNER_HEARTBEAT_GENERATION_HEADER,
} from "@okouai/api-contracts/contracts/runner-primitives";

import { env } from "../../lib/env";
import { mapConcurrent } from "../../lib/map-concurrent";
import { deadlineAfter } from "../../lib/time";
import { safeJsonParse, settleIncludingAbort } from "../utils";

export interface RunnerControlTarget {
  readonly hostname: string;
  readonly runnerPath: string;
  readonly heartbeatGeneration: number;
}

interface RunnerAssignment {
  readonly hostname: string | null;
  readonly runnerId: string | null;
  readonly heartbeatGeneration: number | null;
}

export function resolveRunnerControlTarget(
  assignment: RunnerAssignment,
): RunnerControlTarget | null {
  const { hostname, runnerId, heartbeatGeneration } = assignment;
  if (
    !hostname ||
    !runnerId ||
    heartbeatGeneration === null ||
    !runnerHeartbeatGenerationSchema.safeParse(heartbeatGeneration).success ||
    !isCanonicalRunnerHostname(hostname)
  ) {
    return null;
  }
  return { hostname, runnerPath: `/runners/${runnerId}`, heartbeatGeneration };
}

interface RunnerControlRequest {
  readonly path:
    | "memory-warm"
    | "runs/browser/invalidate"
    | `runs/${string}/${"activity" | "wss-ticket"}`;
  readonly method: "GET" | "POST";
  readonly secret: string;
  readonly timeoutMs: number;
  readonly body?: string;
}

export function fetchRunnerControl(
  target: RunnerControlTarget,
  request: RunnerControlRequest,
  signal: AbortSignal,
): Promise<Response> {
  const { path, method, secret, timeoutMs, body } = request;
  return fetch(
    `https://${target.hostname}${target.runnerPath}/control/${path}`,
    {
      method,
      headers: {
        authorization: `Bearer ${OFFICIAL_RUNNER_TOKEN_PREFIX}${secret}`,
        [RUNNER_HEARTBEAT_GENERATION_HEADER]: String(
          target.heartbeatGeneration,
        ),
        ...(body === undefined ? {} : { "content-type": "application/json" }),
      },
      body,
      cache: "no-store",
      redirect: path === "runs/browser/invalidate" ? "manual" : "follow",
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
    },
  );
}

interface ControlBatch {
  readonly target: RunnerControlTarget;
  readonly runIds: string[];
}

function groupControlRuns(
  runs: readonly (RunnerAssignment & { readonly runId: string })[],
) {
  const owners = new Map<
    string,
    { target: RunnerControlTarget; ids: Set<string> }
  >();
  let unassigned = 0;
  let invalid = 0;
  for (const run of runs) {
    if (
      run.runnerId === null &&
      run.hostname === null &&
      run.heartbeatGeneration === null
    ) {
      unassigned++;
      continue;
    }
    const target = resolveRunnerControlTarget(run);
    if (!target) {
      invalid++;
      continue;
    }
    const key = `${target.hostname}${target.runnerPath}/${target.heartbeatGeneration}`;
    const owner = owners.get(key);
    if (owner) {
      owner.ids.add(run.runId);
    } else {
      owners.set(key, { target, ids: new Set([run.runId]) });
    }
  }
  const batches: ControlBatch[] = [];
  for (const { target, ids } of owners.values()) {
    const runIds = [...ids];
    for (let i = 0; i < runIds.length; i += RUNNER_CONTROL_MAX_RUNS) {
      batches.push({
        target,
        runIds: runIds.slice(i, i + RUNNER_CONTROL_MAX_RUNS),
      });
    }
  }
  return { batches, unassigned, invalid };
}

interface BrowserScope {
  readonly instanceId: string;
  readonly primaryWindowId?: number;
}

async function invalidateBatch(
  target: RunnerControlTarget,
  runIds: string[],
  scope: BrowserScope,
  signal: AbortSignal,
) {
  const batch = runnerBrowserInvalidateSchema.safeParse({ ...scope, runIds });
  if (!batch.success) {
    return { unresolved: runIds, retry: false };
  }
  // Even 128 UUIDs plus the instance and window fit comfortably in 64 KiB.
  const body = JSON.stringify(batch.data);
  if (
    new TextEncoder().encode(body).byteLength > RUNNER_CONTROL_MAX_BODY_BYTES
  ) {
    return { unresolved: runIds, retry: false };
  }
  const response = await fetchRunnerControl(
    target,
    {
      path: "runs/browser/invalidate",
      method: "POST",
      secret: env("OFFICIAL_RUNNER_SECRET"),
      timeoutMs: 1000,
      body,
    },
    signal,
  );
  if (response.status !== 200) {
    await response.body?.cancel();
    const retry =
      response.status === 408 ||
      response.status === 429 ||
      response.status >= 500;
    return { unresolved: runIds, retry };
  }
  const result = runnerControlResultSchema.safeParse(
    safeJsonParse(await response.text()),
  );
  if (
    !result.success ||
    result.data.unresolvedRunIds.some((id) => {
      return !runIds.includes(id);
    })
  ) {
    return { unresolved: runIds, retry: false };
  }
  return { unresolved: result.data.unresolvedRunIds, retry: true };
}

/** Each call has one action and one immutable scope. Never pool across sweeps. */
export async function invalidateRunnerBrowsers(
  runs: readonly (RunnerAssignment & { readonly runId: string })[],
  scope: BrowserScope,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const { batches, unassigned, invalid } = groupControlRuns(runs);
  const deadline = AbortSignal.any([signal, deadlineAfter(2000)]);
  let requests = 0;
  // Leave room for the Worker's other outbound connections.
  const residuals = await mapConcurrent(
    batches,
    2,
    async ({ target, runIds }) => {
      let pending = runIds;
      for (let attempt = 0; attempt < 2 && !deadline.aborted; attempt++) {
        requests++;
        const sent = await settleIncludingAbort(
          invalidateBatch(target, pending, scope, deadline),
        );
        signal.throwIfAborted();
        // A lost reply is safe to repeat only for the identical, idempotent scope.
        if (sent.ok) {
          pending = sent.value.unresolved;
          if (!sent.value.retry || pending.length === 0) {
            break;
          }
        }
      }
      return pending.length;
    },
  );
  signal.throwIfAborted();
  const unresolved = residuals.reduce((total, count) => {
    return total + count;
  }, invalid);
  return { batches: batches.length, requests, unassigned, invalid, unresolved };
}
