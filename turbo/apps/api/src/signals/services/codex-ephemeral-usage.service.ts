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
import {
  boolean,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { env, optionalEnv } from "../../lib/env";
import { now, nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  fetchRunnerControl,
  resolveRunnerControlTarget,
  type RunnerControlTarget,
} from "../external/runner-control";
import {
  safeJsonParse,
  settle,
  startUntrackedBestEffortCleanup,
  throwIfAbort,
} from "../utils";
import { extractCodexAccountEmailFromIdToken } from "./codex-auth-json-parser";
import type { prepareCodexEphemeralResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import { createCodexUsageRequestError } from "./codex-usage.service";
import type {
  SubscriptionCreditsMetadata,
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import { runSubscriptionQuery$ } from "./personal-subscription-refresh-persistence.service";
import {
  isOfficialRunnerGroup,
  runnerReuseStateFreshAfter,
} from "./runner-reuse-preference";
import {
  codexResetWindow,
  codexWindowPeriod,
} from "./subscription-usage-windows";

const CHATGPT_HOST = "chatgpt.com";
const CHATGPT_USAGE_PATH = "/backend-api/wham/usage";
const CHATGPT_RESET_CREDITS_PATH = "/backend-api/wham/rate-limit-reset-credits";
const GUEST_AGENT_BINARY = "/usr/local/bin/guest-agent";

const MAX_CANDIDATE_HOSTS = 64;
const MAX_ATTEMPTS = 2;
const OVERALL_DEADLINE_MS = 25_000;
const DEFAULT_TASK_TIMEOUT_MS = 18_000;
const DEFAULT_GUEST_TIMEOUT_MS = 14_000;
const TASK_OVERHEAD_MARGIN_MS = 4000;
const GUEST_OVERHEAD_MARGIN_MS = 3000;
const MIN_RETRY_REMAINING_MS = 5000;
const MIN_TIMEOUT_MS = 1000;
const CAPTURE_STDOUT_MAX_BYTES = 64 * 1024;
const CAPTURE_STDERR_MAX_BYTES = 4 * 1024;
const MAX_ACCOUNT_ID_BYTES = 256;
const BEARER_HEADER_PREFIX = "Bearer ";
const MAX_ACCESS_TOKEN_BYTES =
  RUNNER_EPHEMERAL_TASK_HEADER_VALUE_MAX_BYTES -
  Buffer.byteLength(BEARER_HEADER_PREFIX, "utf8");

function isRetryablePreAdmissionStatus(status: number): boolean {
  return status === 409 || status === 429 || status === 503;
}

const rfc3339UtcSchema = string().regex(
  /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/u,
);

const guestUsageWindowSchema = object({
  usedPercent: number().min(0).max(100).nullable(),
  remainingPercent: number().min(0).max(100).nullable(),
  resetAt: rfc3339UtcSchema.nullable(),
  windowSeconds: number().int().positive().nullable(),
}).strict();

const guestUsageWindowsSchema = object({
  fiveHour: guestUsageWindowSchema.nullable(),
  weekly: guestUsageWindowSchema.nullable(),
}).strict();

const guestUsageCreditsSchema = object({
  balance: number().nonnegative().nullable(),
  unlimited: boolean(),
}).strict();

const guestResetCreditsSchema = object({
  availableCount: number().int().nonnegative().nullable(),
  nextExpiresAt: rfc3339UtcSchema.nullable(),
  detailsStatus: zEnum(["fetched", "excluded", "unavailable"]),
}).strict();

const guestUsageSnapshotSchema = object({
  planType: string().min(1).max(64).nullable(),
  usage: guestUsageWindowsSchema.nullable(),
  credits: guestUsageCreditsSchema.nullable(),
  resetCredits: guestResetCreditsSchema.nullable(),
}).strict();

const guestUsageFailureCodeSchema = zEnum([
  "invalid_request",
  "setup_failed",
  "spawn_failed",
  "timeout",
  "cancelled",
  "output_limit_exceeded",
  "protocol_error",
  "child_exited",
  "upstream_auth",
  "upstream_rate_limited",
  "upstream_unavailable",
  "upstream_error",
  "rpc_error",
]);

const guestUsageFailureSchema = object({
  code: guestUsageFailureCodeSchema,
  upstreamStatus: number().int().min(100).max(599).nullable(),
}).strict();

const guestUsageResultSchema = object({
  provider: literal("codex"),
  status: zEnum(["ok", "error"]),
  snapshot: guestUsageSnapshotSchema.nullable(),
  failure: guestUsageFailureSchema.nullable(),
}).strict();

type EphemeralEgressObservation = zInfer<
  typeof ephemeralEgressObservationSchema
>;
type EphemeralEgressRule = zInfer<typeof ephemeralEgressRuleSchema>;
type EphemeralTaskRequest = zInfer<typeof ephemeralTaskRequestSchema>;
type GuestUsageWindow = zInfer<typeof guestUsageWindowSchema>;

export interface CodexEphemeralUsageMetrics {
  isolatedLaunches: number;
  providerCalls: number;
}

export interface CodexEphemeralUsageMetadata {
  readonly accountEmail: string | null;
  readonly workspaceName: null;
  readonly planType: string | null;
  readonly subscriptionResetPeriod: string | null;
  readonly subscriptionNextResetAt: Date | null;
  readonly subscriptionUsage: SubscriptionUsageMetadata | null;
  readonly subscriptionCredits: SubscriptionCreditsMetadata | null;
  readonly subscriptionResetCredits: number | null;
  readonly subscriptionResetCreditsNextExpiresAt: Date | null;
}

function isValidAccountId(value: string): boolean {
  if (
    value.length === 0 ||
    Buffer.byteLength(value, "utf8") > MAX_ACCOUNT_ID_BYTES
  ) {
    return false;
  }
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code < 0x21 || code > 0x7e) {
      return false;
    }
  }
  return true;
}

function isValidAccessToken(value: string): boolean {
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

function shuffleTargets(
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

function parseIsoDate(value: string | null): Date | null {
  if (value === null) {
    return null;
  }
  const parsed = new Date(value);
  return Number.isNaN(parsed.getTime()) ? null : parsed;
}

function mapGuestWindow(
  window: GuestUsageWindow | null,
): SubscriptionUsageWindowMetadata | null {
  if (!window) {
    return null;
  }
  const resetAt = parseIsoDate(window.resetAt);
  if (window.resetAt !== null && resetAt === null) {
    throw new Error("Codex ephemeral usage window resetAt is invalid");
  }
  return {
    usedPercent: window.usedPercent,
    remainingPercent: window.remainingPercent,
    resetAt,
    windowSeconds: window.windowSeconds,
  };
}

function lastObservationForPath(
  requests: readonly EphemeralEgressObservation[],
  path: string,
): EphemeralEgressObservation | null {
  for (let i = requests.length - 1; i >= 0; i -= 1) {
    const entry = requests[i];
    if (
      entry &&
      entry.host === CHATGPT_HOST &&
      entry.method === "GET" &&
      entry.path === path
    ) {
      return entry;
    }
  }
  return null;
}

function buildEphemeralTaskRequest(args: {
  readonly taskId: string;
  readonly accountId: string;
  readonly accessToken: string;
  readonly excludeDetails: boolean;
  readonly taskTimeoutMs: number;
  readonly guestTimeoutMs: number;
}): EphemeralTaskRequest {
  const injectHeaders = {
    authorization: `${BEARER_HEADER_PREFIX}${args.accessToken}`,
    "chatgpt-account-id": args.accountId,
  };
  const baseRule = (exactPath: string): EphemeralEgressRule => {
    return {
      scheme: "https",
      host: CHATGPT_HOST,
      methods: ["GET"],
      exactPaths: [exactPath],
      injectHeaders,
      stripHeaders: ["cookie"],
    };
  };
  const rules: EphemeralEgressRule[] = [baseRule(CHATGPT_USAGE_PATH)];
  if (!args.excludeDetails) {
    rules.push(baseRule(CHATGPT_RESET_CREDITS_PATH));
  }
  const argv = [
    GUEST_AGENT_BINARY,
    "subscription-usage",
    "codex",
    "--account-id",
    args.accountId,
    ...(args.excludeDetails ? ["--exclude-reset-credit-details"] : []),
    "--timeout-ms",
    String(args.guestTimeoutMs),
  ];
  return {
    taskId: args.taskId,
    limits: {
      timeoutMs: args.taskTimeoutMs,
    },
    workload: {
      argv,
    },
    egress: {
      rules,
    },
    capture: {
      stdoutMaxBytes: CAPTURE_STDOUT_MAX_BYTES,
      stderrMaxBytes: CAPTURE_STDERR_MAX_BYTES,
    },
  };
}

/** Select healthy official Runner hosts for ephemeral Codex usage tasks.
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

type EphemeralTaskResponse = zInfer<typeof ephemeralTaskResponseSchema>;
type GuestUsageSnapshot = zInfer<typeof guestUsageSnapshotSchema>;
type CodexEphemeralExpiry = ReturnType<
  typeof prepareCodexEphemeralResetCreditExpiry
>;

async function dispatchEphemeralTaskAttempt(
  args: {
    readonly targets: readonly RunnerControlTarget[];
    readonly secret: string;
    readonly accountId: string;
    readonly accessToken: string;
    readonly excludeDetails: boolean;
  },
  signal: AbortSignal,
): Promise<{ readonly taskId: string; readonly response: Response }> {
  const { targets, secret, accountId, accessToken, excludeDetails } = args;
  const deadlineMs = now() + OVERALL_DEADLINE_MS;
  const maxAttempts = Math.min(MAX_ATTEMPTS, targets.length);
  let lastPreAdmissionError: Error | undefined;

  for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
    signal.throwIfAborted();
    const target = targets[attempt];
    if (!target) {
      break;
    }
    const remainingMs = deadlineMs - now();
    if (attempt > 0 && remainingMs < MIN_RETRY_REMAINING_MS) {
      break;
    }
    if (remainingMs < MIN_TIMEOUT_MS) {
      throw new Error(
        "Codex ephemeral usage task exceeded overall time budget",
      );
    }

    const taskTimeoutMs = Math.min(
      DEFAULT_TASK_TIMEOUT_MS,
      Math.max(MIN_TIMEOUT_MS, remainingMs - TASK_OVERHEAD_MARGIN_MS),
    );
    const guestTimeoutMs = Math.min(
      DEFAULT_GUEST_TIMEOUT_MS,
      Math.max(MIN_TIMEOUT_MS, taskTimeoutMs - GUEST_OVERHEAD_MARGIN_MS),
    );
    const taskId = randomUUID();
    const requestBody = JSON.stringify(
      buildEphemeralTaskRequest({
        taskId,
        accountId,
        accessToken,
        excludeDetails,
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
        "Codex ephemeral usage runner request failed before response",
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
    new Error("Codex ephemeral usage task could not be admitted")
  );
}

async function parseAndValidateTaskResponse(
  args: {
    readonly taskId: string;
    readonly response: Response;
    readonly excludeDetails: boolean;
    readonly metrics?: CodexEphemeralUsageMetrics;
  },
  signal: AbortSignal,
): Promise<{
  readonly task: EphemeralTaskResponse;
  readonly usageObservation: EphemeralEgressObservation | null;
  readonly detailsObservation: EphemeralEgressObservation | null;
}> {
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

  const usageObservation = lastObservationForPath(
    task.egress.requests,
    CHATGPT_USAGE_PATH,
  );
  const detailsObservation = lastObservationForPath(
    task.egress.requests,
    CHATGPT_RESET_CREDITS_PATH,
  );
  if (args.excludeDetails && detailsObservation !== null) {
    throw new Error(
      "Codex ephemeral usage task contacted excluded reset-credit details endpoint",
    );
  }
  return { task, usageObservation, detailsObservation };
}

function recordFailedDetailsObservation(
  expiry: CodexEphemeralExpiry,
  excludeDetails: boolean,
  detailsObservation: EphemeralEgressObservation | null,
): void {
  if (!excludeDetails && detailsObservation) {
    expiry.afterDispatch({
      excludeDetails: false,
      egressObservation: detailsObservation,
    });
  }
}

function hasValidExitEnvelope(
  exitCode: number | null,
  guest: zInfer<typeof guestUsageResultSchema>,
): boolean {
  return (
    (exitCode === 0 &&
      guest.status === "ok" &&
      guest.snapshot !== null &&
      guest.failure === null) ||
    (exitCode === 1 &&
      guest.status === "error" &&
      guest.snapshot === null &&
      guest.failure !== null)
  );
}

// Trust only the Runner host proxy observation for upstream HTTP status so
// untrusted guest stdout cannot spoof 401 token invalidation or backoff.
function resolveErrorUpstreamStatus(
  usageObservation: EphemeralEgressObservation | null,
): number | null {
  if (
    usageObservation?.status !== null &&
    usageObservation?.status !== undefined &&
    usageObservation.status >= 400
  ) {
    return usageObservation.status;
  }
  return null;
}

function decodeGuestUsageSnapshot(args: {
  readonly task: EphemeralTaskResponse;
  readonly usageObservation: EphemeralEgressObservation | null;
  readonly detailsObservation: EphemeralEgressObservation | null;
  readonly excludeDetails: boolean;
  readonly expiry: CodexEphemeralExpiry;
}): GuestUsageSnapshot {
  const { task, usageObservation, detailsObservation, excludeDetails, expiry } =
    args;
  const recordDetailsFailure = () => {
    recordFailedDetailsObservation(expiry, excludeDetails, detailsObservation);
  };

  if (
    task.status !== "completed" ||
    task.stdoutTruncated ||
    task.stderrTruncated ||
    (task.exitCode !== 0 && task.exitCode !== 1)
  ) {
    recordDetailsFailure();
    throw new Error(
      `Codex ephemeral usage task did not complete cleanly (status=${task.status}, exitCode=${String(task.exitCode)})`,
    );
  }

  const parsedGuest = guestUsageResultSchema.safeParse(
    safeJsonParse(task.stdout),
  );
  if (!parsedGuest.success) {
    recordDetailsFailure();
    throw new Error("Codex ephemeral usage guest stdout shape is unrecognized");
  }
  const guest = parsedGuest.data;

  if (!hasValidExitEnvelope(task.exitCode, guest)) {
    recordDetailsFailure();
    throw new Error(
      "Codex ephemeral usage guest exit code and JSON envelope disagree",
    );
  }

  if (guest.status === "error") {
    recordDetailsFailure();
    const upstreamStatus = resolveErrorUpstreamStatus(usageObservation);
    if (upstreamStatus !== null) {
      throw createCodexUsageRequestError(upstreamStatus);
    }
    throw new Error(
      `Codex ephemeral usage probe failed (${guest.failure?.code ?? "unknown"})`,
    );
  }

  if (usageObservation?.status !== 200) {
    recordDetailsFailure();
    throw new Error(
      "Codex ephemeral usage response missing corroborated upstream 200",
    );
  }

  if (!guest.snapshot) {
    throw new Error("Codex ephemeral usage ok response missing snapshot");
  }
  return guest.snapshot;
}

function mapSnapshotToMetadata(args: {
  readonly snapshot: GuestUsageSnapshot;
  readonly idToken?: string | null;
  readonly excludeDetails: boolean;
  readonly detailsObservation: EphemeralEgressObservation | null;
  readonly expiry: CodexEphemeralExpiry;
}): CodexEphemeralUsageMetadata {
  const { snapshot, idToken, excludeDetails, detailsObservation, expiry } =
    args;
  const fiveHour = mapGuestWindow(snapshot.usage?.fiveHour ?? null);
  const weekly = mapGuestWindow(snapshot.usage?.weekly ?? null);
  const subscriptionUsage: SubscriptionUsageMetadata | null =
    fiveHour || weekly ? { fiveHour, weekly } : null;
  const resetWindow = codexResetWindow(fiveHour, weekly);
  const nextExpiresAt = expiry.afterDispatch({
    excludeDetails,
    detailsStatus: snapshot.resetCredits?.detailsStatus,
    nextExpiresAt: snapshot.resetCredits?.nextExpiresAt,
    availableCount: snapshot.resetCredits?.availableCount,
    egressObservation: detailsObservation,
  });

  return {
    accountEmail: extractCodexAccountEmailFromIdToken(idToken),
    workspaceName: null,
    planType: snapshot.planType,
    subscriptionResetPeriod: codexWindowPeriod(resetWindow?.windowSeconds),
    subscriptionNextResetAt: resetWindow?.resetAt ?? null,
    subscriptionUsage,
    subscriptionCredits: snapshot.credits
      ? {
          balance: snapshot.credits.balance,
          unlimited: snapshot.credits.unlimited,
        }
      : null,
    subscriptionResetCredits: snapshot.resetCredits?.availableCount ?? null,
    subscriptionResetCreditsNextExpiresAt: nextExpiresAt,
  };
}

export const readCodexEphemeralUsage$ = command(
  async (
    { set },
    args: {
      readonly accessToken: string;
      readonly accountId: string;
      readonly idToken?: string | null;
      readonly expiry: CodexEphemeralExpiry;
      readonly runnerTargets?: readonly RunnerControlTarget[];
      readonly metrics?: CodexEphemeralUsageMetrics;
    },
    signal: AbortSignal,
  ): Promise<CodexEphemeralUsageMetadata> => {
    signal.throwIfAborted();
    if (!isValidAccountId(args.accountId)) {
      throw new Error("Codex accountId is invalid for ephemeral usage task");
    }
    if (!isValidAccessToken(args.accessToken)) {
      throw new Error("Codex accessToken is invalid for ephemeral usage task");
    }

    const candidateTargets =
      args.runnerTargets ??
      (await set(selectOfficialEphemeralRunnerTargets$, signal));
    if (candidateTargets.length === 0) {
      throw new Error(
        "No healthy official runner available for ephemeral Codex usage task",
      );
    }
    const targets = shuffleTargets(candidateTargets);

    const secret = env("OFFICIAL_RUNNER_SECRET");
    const { excludeDetails } = args.expiry.beforeDispatch({
      accountId: args.accountId,
      accessToken: args.accessToken,
    });

    const settledResponse = await dispatchEphemeralTaskAttempt(
      {
        targets,
        secret,
        accountId: args.accountId,
        accessToken: args.accessToken,
        excludeDetails,
      },
      signal,
    );
    if (args.metrics) {
      args.metrics.isolatedLaunches += 1;
    }

    const { task, usageObservation, detailsObservation } =
      await parseAndValidateTaskResponse(
        {
          taskId: settledResponse.taskId,
          response: settledResponse.response,
          excludeDetails,
          metrics: args.metrics,
        },
        signal,
      );

    const snapshot = decodeGuestUsageSnapshot({
      task,
      usageObservation,
      detailsObservation,
      excludeDetails,
      expiry: args.expiry,
    });

    return mapSnapshotToMetadata({
      snapshot,
      idToken: args.idToken,
      excludeDetails,
      detailsObservation,
      expiry: args.expiry,
    });
  },
);
