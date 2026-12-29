import {
  RUNNER_CONTROL_MAX_BODY_BYTES,
  RUNNER_CONTROL_MAX_RUNS,
  RUNNER_CONTROL_MAX_TARGET_PAIRS,
  runnerActiveInputSchema,
  runnerBrowserInvalidateSchema,
  runnerCancelSchema,
  runnerConnectorRuntimeWakeSchema,
  runnerControlResultSchema,
} from "@okouai/api-contracts/contracts/runner-control";
import { isCanonicalRunnerHostname } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  runnerHeartbeatGenerationSchema,
  RUNNER_HEARTBEAT_GENERATION_HEADER,
} from "@okouai/api-contracts/contracts/runner-primitives";

import {
  CONNECTOR_RUNTIME_SYNC_TARGETS_MAX,
  type ConnectorRuntimeTarget,
  type RunnerCancellationMode,
} from "@okouai/api-contracts/contracts/runners";
import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { deadlineAfter, now } from "../../lib/time";
import { joinAll, safeJsonParse, settleIncludingAbort } from "../utils";

const L = logger("RunnerControl");
// Leave room for the Worker's other outbound connections.
const MAX_CONCURRENT_BATCHES = 2;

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

export interface RunnerControlRun extends RunnerAssignment {
  readonly runId: string;
}

type ControlAction =
  | { readonly path: "runs/cancel"; readonly mode: RunnerCancellationMode }
  | { readonly path: "runs/active-input" }
  | {
      readonly path: "runs/browser/invalidate";
      readonly instanceId: string | null;
      readonly primaryWindowId?: number;
    }
  | {
      readonly path: "runs/connector-runtime/wake";
      readonly targets: readonly ConnectorRuntimeTarget[];
    };

interface RunnerControlRequest {
  readonly path:
    | "memory-warm"
    | ControlAction["path"]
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
      redirect: body === undefined ? "follow" : "manual",
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
    },
  );
}

interface ControlBatch {
  readonly target: RunnerControlTarget;
  readonly runIds: string[];
  readonly action: ControlAction;
}

function controlActions(action: ControlAction): ControlAction[] {
  if (action.path !== "runs/connector-runtime/wake") {
    return [action];
  }
  const actions: ControlAction[] = [];
  for (
    let i = 0;
    i < action.targets.length;
    i += CONNECTOR_RUNTIME_SYNC_TARGETS_MAX
  ) {
    actions.push({
      path: action.path,
      targets: action.targets.slice(i, i + CONNECTOR_RUNTIME_SYNC_TARGETS_MAX),
    });
  }
  return actions;
}

function groupControlRuns(
  runs: readonly RunnerControlRun[],
  action: ControlAction,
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
  for (const part of controlActions(action)) {
    const limit =
      part.path === "runs/connector-runtime/wake"
        ? Math.min(
            RUNNER_CONTROL_MAX_RUNS,
            Math.floor(RUNNER_CONTROL_MAX_TARGET_PAIRS / part.targets.length),
          )
        : RUNNER_CONTROL_MAX_RUNS;
    for (const { target, ids } of owners.values()) {
      const runIds = [...ids];
      for (let i = 0; i < runIds.length; i += limit) {
        batches.push({
          target,
          action: part,
          runIds: runIds.slice(i, i + limit),
        });
      }
    }
  }
  return { batches, unassigned, invalid };
}

const actionSchemas = Object.freeze({
  "runs/cancel": runnerCancelSchema,
  "runs/active-input": runnerActiveInputSchema,
  "runs/browser/invalidate": runnerBrowserInvalidateSchema,
  "runs/connector-runtime/wake": runnerConnectorRuntimeWakeSchema,
});

async function sendBatch(
  target: RunnerControlTarget,
  runIds: string[],
  action: ControlAction,
  signal: AbortSignal,
) {
  const { path, ...params } = action;
  const batch = actionSchemas[path].safeParse({ ...params, runIds });
  if (!batch.success) {
    return { unresolved: runIds, retry: false };
  }
  // Target slugs are bounded, but the wire limit applies to the encoded body.
  const body = JSON.stringify(batch.data);
  if (
    new TextEncoder().encode(body).byteLength > RUNNER_CONTROL_MAX_BODY_BYTES
  ) {
    return { unresolved: runIds, retry: false };
  }
  const response = await fetchRunnerControl(
    target,
    {
      path,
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
export async function sendRunnerControl(
  runs: readonly RunnerControlRun[],
  action: ControlAction,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const { batches, unassigned, invalid } = groupControlRuns(runs, action);
  const deadline = AbortSignal.any([signal, deadlineAfter(2000)]);
  let requests = 0;
  let unresolved = invalid;
  const batchCount = batches.length;
  let queue = batches;
  // A stable page of pending inputs can outlast a partial outage. Rotate the
  // first pair each minute so the same slow owners cannot block every sweep.
  if (
    action.path === "runs/active-input" &&
    batchCount > MAX_CONCURRENT_BATCHES
  ) {
    const minute = Math.floor(now() / 60_000);
    const start = (minute * MAX_CONCURRENT_BATCHES) % batchCount;
    queue = batches.slice(start).concat(batches.slice(0, start));
  }

  // Append retries behind all first attempts. A free worker can start a retry
  // as soon as every original batch has started, even if a peer is still busy.
  async function drainQueue() {
    while (requests < queue.length && !deadline.aborted) {
      const index = requests++;
      const batch = queue[index]!;
      const sent = await settleIncludingAbort(
        sendBatch(batch.target, batch.runIds, batch.action, deadline),
      );
      signal.throwIfAborted();
      const remaining = sent.ok ? sent.value.unresolved : batch.runIds;
      if (
        index < batchCount &&
        remaining.length > 0 &&
        (!sent.ok || sent.value.retry)
      ) {
        queue.push({ ...batch, runIds: remaining });
      } else {
        unresolved += remaining.length;
      }
    }
  }
  await joinAll(
    Array.from(
      { length: Math.min(batchCount, MAX_CONCURRENT_BATCHES) },
      drainQueue,
    ),
  );
  signal.throwIfAborted();
  for (let i = requests; i < queue.length; i++) {
    unresolved += queue[i]!.runIds.length;
  }
  const result = {
    batches: batchCount,
    requests,
    unassigned,
    invalid,
    unresolved,
  };
  if (unresolved > 0) {
    L.warn("Runner control delivery incomplete", {
      action: action.path,
      ...result,
    });
  }
  return result;
}

/** Preserve required post-commit publication errors for the calling operation. */
export async function requireRunnerControl(
  runs: readonly RunnerControlRun[],
  action: ControlAction,
  signal: AbortSignal,
): Promise<void> {
  const { unresolved } = await sendRunnerControl(runs, action, signal);
  if (unresolved > 0) {
    throw new Error(
      `Runner control ${action.path} failed for ${unresolved} recipients`,
    );
  }
}
