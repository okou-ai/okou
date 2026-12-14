import { isCanonicalRunnerHostname } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  RUNNER_HEARTBEAT_GENERATION_HEADER,
} from "@okouai/api-contracts/contracts/runner-primitives";

export interface RunnerControlTarget {
  readonly hostname: string;
  readonly runnerPath: string;
  readonly heartbeatGeneration: number;
}

export function resolveRunnerControlTarget(assignment: {
  readonly hostname: string | null;
  readonly runnerId: string | null;
  readonly heartbeatGeneration: number | null;
}): RunnerControlTarget | null {
  const { hostname, runnerId, heartbeatGeneration } = assignment;
  if (
    !hostname ||
    !runnerId ||
    heartbeatGeneration === null ||
    !isCanonicalRunnerHostname(hostname)
  ) {
    return null;
  }
  return { hostname, runnerPath: `/runners/${runnerId}`, heartbeatGeneration };
}

interface RunnerControlRequest {
  readonly path:
    | "ephemeral-tasks"
    | "memory-warm"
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
      redirect: "error",
      cache: "no-store",
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMs)]),
    },
  );
}
