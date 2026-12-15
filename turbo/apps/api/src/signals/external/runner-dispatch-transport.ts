import { AsyncLocalStorage } from "node:async_hooks";
import { singleton } from "../../lib/singleton";

export function runnerDispatchPath(runnerId: string, runId: string): string {
  return `/runners/${runnerId}/control/runs/${runId}/dispatch`;
}

interface RunnerDispatchPoolStats {
  readonly connected: number;
  readonly free: number;
  readonly pending: number;
}

export interface RunnerDispatchWarmOrigin {
  readonly origin: string;
  readonly state:
    | "connecting"
    | "ready"
    | "claimed"
    | "skipped_free"
    | "skipped_cap"
    | "expired"
    | "peer_closed"
    | "unusable"
    | "connect_error";
}

export type RunnerDispatchWarmSocketOutcome =
  | "ready_hit"
  | "connecting_hit"
  | "miss_no_entry"
  | "miss_incompatible"
  | "miss_unusable";

// A connection can serve a different request from the one that opened it.
export const runnerDispatchWarmSocketOutcomes = singleton(() => {
  return new WeakMap<object, RunnerDispatchWarmSocketOutcome>();
});

export interface RunnerDispatchTiming {
  poolAtStart?: RunnerDispatchPoolStats;
  sendCount: number;
  connection?: "first_use" | "reused";
  sentHeadersAt?: number;
  warmOriginOutcome?: RunnerDispatchWarmSocketOutcome;
  warmCandidateState?: RunnerDispatchWarmOrigin["state"] | "origin_mismatch";
}

export function runnerDispatchHeaderTimings(
  timing: RunnerDispatchTiming,
  dispatchStartedAt: number,
) {
  const { sentHeadersAt } = timing;
  if (
    timing.sendCount !== 1 ||
    sentHeadersAt === undefined ||
    sentHeadersAt < dispatchStartedAt
  ) {
    return {};
  }
  return { api_send_headers_ms: sentHeadersAt - dispatchStartedAt };
}

export type RunnerDispatchEncoding = "identity" | "gzip";

export interface RunnerDispatchTransport {
  readonly request: (url: string, options: RequestInit) => Promise<Response>;
  readonly poolStats?: (origin: string) => RunnerDispatchPoolStats;
  readonly warmOrigin?: (
    origin: string,
  ) => RunnerDispatchWarmOrigin | undefined;
}

// Only Vercel installs this context.
const transportContext = singleton(() => {
  return new AsyncLocalStorage<RunnerDispatchTransport>();
});

export function withRunnerDispatchTransport<T>(
  dispatchTransport: RunnerDispatchTransport,
  work: () => T,
): T {
  return transportContext().run(dispatchTransport, work);
}

export function currentRunnerDispatchTransport():
  RunnerDispatchTransport | undefined {
  return transportContext.peek()?.getStore();
}
