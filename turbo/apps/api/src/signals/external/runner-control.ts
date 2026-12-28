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
import { mapConcurrent } from "../../lib/map-concurrent";
import { deadlineAfter } from "../../lib/time";
import { safeJsonParse, settleIncludingAbort } from "../utils";

const L = logger("RunnerControl");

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
  // Leave room for the Worker's other outbound connections.
  const residuals = await mapConcurrent(
    batches,
    2,
    async ({ target, runIds, action: part }) => {
      let pending = runIds;
      for (let attempt = 0; attempt < 2 && !deadline.aborted; attempt++) {
        requests++;
        const sent = await settleIncludingAbort(
          sendBatch(target, pending, part, deadline),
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
  const result = {
    batches: batches.length,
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
