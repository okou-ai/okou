import { randomInt, randomUUID } from "node:crypto";
import {
  ephemeralEgressObservationSchema,
  ephemeralEgressRuleSchema,
  ephemeralTaskRequestSchema,
  ephemeralTaskResponseSchema,
  RUNNER_EPHEMERAL_TASK_HEADER_VALUE_MAX_BYTES,
} from "@okouai/api-contracts/contracts/runner-ephemeral-task";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { command } from "ccstate";
import { and, asc, desc, eq, gt } from "drizzle-orm";
import type { infer as zInfer } from "zod";

import { optionalEnv } from "../../lib/env";
import { now, nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  fetchRunnerControl,
  resolveRunnerControlTarget,
  type RunnerControlTarget,
} from "../external/runner-control";
import {
  settle,
  startUntrackedBestEffortCleanup,
  throwIfAbort,
} from "../utils";
import { runSubscriptionQuery$ } from "./personal-subscription-refresh-persistence.service";
import {
  isOfficialRunnerGroup,
  runnerReuseStateFreshAfter,
} from "./runner-reuse-preference";

export const GUEST_AGENT_BINARY = "/usr/local/bin/guest-agent";
export const BEARER_HEADER_PREFIX = "Bearer ";

const MAX_CANDIDATE_HOSTS = 64;
const MAX_ATTEMPTS = 2;
const DEFAULT_OVERALL_DEADLINE_MS = 25_000;
const DEFAULT_TASK_TIMEOUT_MS = 18_000;
const DEFAULT_GUEST_TIMEOUT_MS = 14_000;
const TASK_OVERHEAD_MARGIN_MS = 4000;
const GUEST_OVERHEAD_MARGIN_MS = 3000;
const MIN_RETRY_REMAINING_MS = 5000;
const TIGHT_BUDGET_THRESHOLD_MS = 10_000;
const TIGHT_TASK_OVERHEAD_MARGIN_MS = 200;
const TIGHT_GUEST_OVERHEAD_MARGIN_MS = 250;
const MIN_TIMEOUT_MS = 1000;
const MAX_ACCESS_TOKEN_BYTES =
  RUNNER_EPHEMERAL_TASK_HEADER_VALUE_MAX_BYTES -
  Buffer.byteLength(BEARER_HEADER_PREFIX, "utf8");

export type EphemeralEgressObservation = zInfer<
  typeof ephemeralEgressObservationSchema
>;
export type EphemeralEgressRule = zInfer<typeof ephemeralEgressRuleSchema>;
export type EphemeralTaskRequest = zInfer<typeof ephemeralTaskRequestSchema>;
export type EphemeralTaskResponse = zInfer<typeof ephemeralTaskResponseSchema>;
export type EphemeralTaskResponseWithEgress = EphemeralTaskResponse & {
  readonly egress: NonNullable<EphemeralTaskResponse["egress"]>;
};

export interface EphemeralUsageMetrics {
  isolatedLaunches: number;
  providerCalls: number;
}

function isRetryablePreAdmissionStatus(status: number): boolean {
  return status === 409 || status === 429 || status === 503;
}

export function isValidEphemeralAccessToken(value: string): boolean {
  if (
    value.length === 0 ||
    Buffer.byteLength(value, "utf8") > MAX_ACCESS_TOKEN_BYTES
  ) {
    return false;
  }
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code !== 0x09 && (code < 0x20 || code > 0x7e)) {
      return false;
    }
  }
  return true;
}

export function shuffleRunnerTargets(
  targets: readonly RunnerControlTarget[],
): RunnerControlTarget[] {
  const result = [...targets];
  for (let i = result.length - 1; i > 0; i -= 1) {
    const swapIndex = randomInt(0, i + 1);
    const current = result[i];
    const picked = result[swapIndex];
    if (current && picked) {
      result[i] = picked;
      result[swapIndex] = current;
    }
  }
  return result;
}

/** Select healthy official Runner hosts for ephemeral subscription-usage tasks.
 * Intentionally ignores ordinary-Run capacity columns because ephemeral tasks
 * use a dedicated host budget and run outside Run admission. */
export const selectOfficialEphemeralRunnerTargets$ = command(
  async (
    { get },
    signal: AbortSignal,
  ): Promise<readonly RunnerControlTarget[]> => {
    const runnerGroup = optionalEnv("RUNNER_DEFAULT_GROUP")?.trim();
    if (!runnerGroup || !isOfficialRunnerGroup(runnerGroup)) {
      return [];
    }
    const query = get(db$)
      .selectDistinctOn([runnerState.runnerHostname], {
        hostname: runnerState.runnerHostname,
        runnerId: runnerState.runnerId,
        heartbeatGeneration: runnerState.heartbeatGeneration,
      })
      .from(runnerState)
      .where(
        and(
          eq(runnerState.runnerGroup, runnerGroup),
          eq(runnerState.mode, "running"),
          eq(runnerState.ingressServiceActive, true),
          gt(runnerState.heartbeatGeneration, 0),
          gt(runnerState.lastSeenAt, runnerReuseStateFreshAfter(nowDate())),
        ),
      )
      .orderBy(
        asc(runnerState.runnerHostname),
        desc(runnerState.lastSeenAt),
        asc(runnerState.runnerId),
      )
      .limit(MAX_CANDIDATE_HOSTS);
    const rows = await get(runSubscriptionQuery$)(query, signal);
    signal.throwIfAborted();
    return rows.flatMap((row) => {
      const target = resolveRunnerControlTarget(row);
      return target ? [target] : [];
    });
  },
);

export async function dispatchEphemeralUsageTaskAttempt(
  args: {
    readonly providerLabel: string;
    readonly targets: readonly RunnerControlTarget[];
    readonly secret: string;
    readonly overallDeadlineMs?: number;
    readonly buildRequest: (params: {
      readonly taskId: string;
      readonly taskTimeoutMs: number;
      readonly guestTimeoutMs: number;
    }) => EphemeralTaskRequest;
  },
  signal: AbortSignal,
): Promise<{ readonly taskId: string; readonly response: Response }> {
  const { providerLabel, targets, secret, buildRequest } = args;
  const overallDeadlineMs =
    args.overallDeadlineMs ?? DEFAULT_OVERALL_DEADLINE_MS;
  const isTightBudget = overallDeadlineMs < TIGHT_BUDGET_THRESHOLD_MS;
  const taskOverheadMarginMs = isTightBudget
    ? TIGHT_TASK_OVERHEAD_MARGIN_MS
    : TASK_OVERHEAD_MARGIN_MS;
  const guestOverheadMarginMs = isTightBudget
    ? TIGHT_GUEST_OVERHEAD_MARGIN_MS
    : GUEST_OVERHEAD_MARGIN_MS;
  const minRetryRemainingMs = isTightBudget
    ? MIN_TIMEOUT_MS + TIGHT_TASK_OVERHEAD_MARGIN_MS
    : MIN_RETRY_REMAINING_MS;

  const deadlineMs = now() + overallDeadlineMs;
  const maxAttempts = Math.min(MAX_ATTEMPTS, targets.length);
  let lastPreAdmissionError: Error | undefined;

  for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
    signal.throwIfAborted();
    const target = targets[attempt];
    if (!target) {
      break;
    }
    const remainingMs = deadlineMs - now();
    if (attempt > 0 && remainingMs < minRetryRemainingMs) {
      break;
    }
    if (remainingMs < MIN_TIMEOUT_MS) {
      throw new Error(
        `${providerLabel} ephemeral usage task exceeded overall time budget`,
      );
    }

    const taskTimeoutMs = Math.min(
      DEFAULT_TASK_TIMEOUT_MS,
      Math.max(MIN_TIMEOUT_MS, remainingMs - taskOverheadMarginMs),
    );
    const guestTimeoutMs = Math.min(
      DEFAULT_GUEST_TIMEOUT_MS,
      Math.max(MIN_TIMEOUT_MS, taskTimeoutMs - guestOverheadMarginMs),
    );
    const taskId = randomUUID();
    const requestBody = JSON.stringify(
      buildRequest({
        taskId,
        taskTimeoutMs,
        guestTimeoutMs,
      }),
    );

    const delivered = await settle(
      fetchRunnerControl(
        target,
        {
          path: "ephemeral-tasks",
          method: "POST",
          secret,
          timeoutMs: remainingMs,
          body: requestBody,
        },
        signal,
      ),
      signal,
    );
    if (!delivered.ok) {
      throwIfAbort(delivered.error);
      // Transport errors or timeouts may have already admitted the task on
      // the Runner; never replay an ambiguous submission.
      throw new Error(
        `${providerLabel} ephemeral usage runner request failed before response`,
      );
    }

    const response = delivered.value;
    if (response.status === 200) {
      return { taskId, response };
    }

    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    const statusError = new Error(
      `Runner ephemeral task rejected with status ${response.status}`,
    );
    if (isRetryablePreAdmissionStatus(response.status)) {
      lastPreAdmissionError = statusError;
      continue;
    }
    throw statusError;
  }

  throw (
    lastPreAdmissionError ??
    new Error(`${providerLabel} ephemeral usage task could not be admitted`)
  );
}

export async function parseAndValidateEphemeralTaskResponse(
  args: {
    readonly taskId: string;
    readonly response: Response;
    readonly metrics?: EphemeralUsageMetrics;
  },
  signal: AbortSignal,
): Promise<EphemeralTaskResponseWithEgress> {
  const rawBody = await settle(
    args.response.json() as Promise<unknown>,
    signal,
  );
  if (!rawBody.ok) {
    throwIfAbort(rawBody.error);
    throw new Error("Runner ephemeral task response body is not valid JSON");
  }

  const parsedTask = ephemeralTaskResponseSchema.safeParse(rawBody.value);
  if (!parsedTask.success) {
    throw new Error("Runner ephemeral task response shape unrecognized");
  }
  const task = parsedTask.data;
  if (task.taskId !== args.taskId) {
    throw new Error("Runner ephemeral task response taskId mismatch");
  }
  if (!task.egress) {
    throw new Error("Runner ephemeral task response missing egress summary");
  }
  if (task.egress.requestsTruncated) {
    throw new Error("Runner ephemeral task egress summary was truncated");
  }
  if (args.metrics) {
    args.metrics.providerCalls += task.egress.requests.length;
  }

  return {
    ...task,
    egress: task.egress,
  };
}
