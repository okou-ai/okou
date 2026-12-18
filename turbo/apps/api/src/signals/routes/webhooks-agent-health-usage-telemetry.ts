import { command } from "ccstate";
import { delay } from "signal-timers";
import type { HomeReuseResult } from "@okouai/api-contracts/contracts/runner-primitives";
import {
  runWebhookContract,
  webhookHeartbeatContract,
  webhookTelemetryContract,
  type ArchiveConnectionAttempt,
  type ArchiveSizeMismatch,
  type RunnerPreSpawnConcurrencyBucket,
  type RunnerResourceBudgetLeaseCountBucket,
  type RunnerResourceBudgetUtilizationBucket,
  type RunnerStartupPath,
  type SandboxReuseResult,
  type StorageStageWrite,
} from "@okouai/api-contracts/contracts/webhooks";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, sql } from "drizzle-orm";
import type { infer as zInfer } from "zod";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import {
  sandboxOperationSourceDimensions,
  type SandboxOperationAttribution,
} from "../../lib/sandbox-operation-attribution";
import { nowDate } from "../../lib/time";
import { authorization$, request$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import { db$, writeDb$ } from "../external/db";
import {
  DirectAxiomIngestError,
  getDatasetName,
  ingestAxiomDirect,
} from "../external/axiom";
import {
  recordSandboxOperation,
  recordSandboxOperations,
  type SandboxOperationAttrs,
} from "../external/sandbox-op-log";
import { isOfficialRunnerAuthorization } from "../auth/runner-auth";
import type { RouteEntry } from "../route-entry";
import {
  RUN_TIME_BUDGET_STEER_AT_MS,
  steerRunNearTimeBudget$,
} from "../services/cron-steer-run-time-budget.service";
import { onRejection, settle, tapError } from "../utils";
import { recordRunnerUsageBatch$ } from "../services/provider-usage-publication.service";
import {
  getSandboxAuthForRun,
  resolveSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";
import { readUsageEventBody } from "./webhooks-usage-body";
import { ingestXResourceUsage$ } from "../services/x-resource-usage.service";
import { XResourceUsageError } from "../services/x-resource-usage-values";

const SANDBOX_TELEMETRY_SYSTEM_DATASET = "sandbox-telemetry-system";
const SANDBOX_TELEMETRY_METRICS_DATASET = "sandbox-telemetry-metrics";
const SANDBOX_TELEMETRY_NETWORK_DATASET = "sandbox-telemetry-network";
const MODEL_PROVIDER_FIREWALL_PREFIX = "model-provider:";
const TELEMETRY_AXIOM_MAX_ATTEMPTS = 3;
const TELEMETRY_AXIOM_RETRY_BASE_DELAY_MS = 250;
const TELEMETRY_AXIOM_RETRY_WAIT_BUDGET_MS = 1000;

const L = logger("webhooks:agent");

interface SandboxOperationDimensionInput {
  readonly error?: string;
  readonly outcome?: string;
  readonly reason?: string;
  readonly archive_size_mismatch?: ArchiveSizeMismatch;
  readonly archive_connection_attempt?: ArchiveConnectionAttempt;
  readonly storage_stage_write?: StorageStageWrite;
  readonly dns_readiness_attempt?: number;
  readonly dns_readiness_final_attempt?: boolean;
  readonly dns_readiness_guest_duration_ms?: number;
  readonly dns_readiness_host_residual_ms?: number;
  readonly dns_readiness_timing?: string;
  readonly storage_batch_guest_duration_ms?: number;
  readonly storage_batch_outer_residual_ms?: number;
  readonly storage_batch_admission_ms?: number;
  readonly storage_batch_request_setup_ms?: number;
  readonly storage_batch_frame_builder_wait_ms?: number;
  readonly storage_batch_frame_encode_ms?: number;
  readonly storage_batch_writer_wait_ms?: number;
  readonly storage_batch_frame_write_ms?: number;
  readonly storage_batch_response_wait_ms?: number;
  readonly storage_batch_result_decode_ms?: number;
  readonly storage_batch_resource_log_ms?: number;
  readonly storage_batch_host_timing?: string;
  readonly storage_batch_guest_timing?: string;
  readonly storage_batch_resources?: string;
  readonly storage_batch_guest_request_ownership_us?: number;
  readonly storage_batch_guest_worker_wait_us?: number;
  readonly storage_batch_guest_response_prepare_us?: number;
  readonly storage_batch_containment_wall_us?: number;
  readonly storage_batch_resource_collection_us?: number;
  readonly storage_batch_cpu_usage_us?: number;
  readonly storage_batch_cpu_throttled_us?: number;
  readonly storage_batch_memory_peak_bytes?: number;
  readonly storage_batch_memory_events_oom?: number;
  readonly storage_batch_memory_events_oom_kill?: number;
  readonly storage_batch_memory_events_oom_group_kill?: number;
  readonly storage_batch_pids_events_max?: number;
  readonly storage_batch_payload_size_bucket?: string;
  readonly storage_batch_timing?: string;
  readonly runner_startup_path?: RunnerStartupPath;
  readonly is_first_run?: boolean;
  readonly reuse_key?: string;
  readonly run_id?: string;
  readonly cache_key?: string;
  readonly profile_name?: string;
  readonly image_generation?: string;
  readonly allocated_bytes?: number;
  readonly handoff_path?: string;
  readonly runner_id?: string;
  readonly runner_heartbeat_generation?: number;
  readonly inventory_loaded?: boolean;
  readonly inventory_observed_states?: number;
  readonly inventory_output_states?: number;
  readonly inventory_omitted_states?: number;
  readonly home_reuse_result?: HomeReuseResult;
  readonly sandbox_reuse_result?: SandboxReuseResult;
  readonly runner_pre_spawn_concurrency_bucket?: RunnerPreSpawnConcurrencyBucket;
  readonly runner_resource_budget_vcpu_utilization_bucket?: RunnerResourceBudgetUtilizationBucket;
  readonly runner_resource_budget_memory_utilization_bucket?: RunnerResourceBudgetUtilizationBucket;
  readonly runner_resource_budget_lease_count_bucket?: RunnerResourceBudgetLeaseCountBucket;
}

interface SandboxRunnerDimensionInput {
  readonly runnerHostname?: string;
  readonly runnerVersion?: string;
}

type TelemetryDimensionValue = string | number | boolean;

function assignDefinedEntries<T extends object>(
  target: Record<string, TelemetryDimensionValue>,
  source: T | undefined,
  keys: readonly (keyof T & string)[],
  prefix = "",
): void {
  if (!source) {
    return;
  }
  for (const key of keys) {
    const value = source[key];
    if (
      typeof value === "string" ||
      typeof value === "number" ||
      typeof value === "boolean"
    ) {
      target[`${prefix}${key}`] = value;
    }
  }
}

function assignTruthyStringEntries<T extends object>(
  target: Record<string, TelemetryDimensionValue>,
  source: T,
  keys: readonly (keyof T & string)[],
): void {
  for (const key of keys) {
    const value = source[key];
    if (typeof value === "string" && value.length > 0) {
      target[key] = value;
    }
  }
}

const SANDBOX_OP_TRUTHY_KEYS = [
  "error",
  "outcome",
  "reason",
  "dns_readiness_timing",
  "storage_batch_timing",
  "runner_startup_path",
  "home_reuse_result",
  "sandbox_reuse_result",
  "runner_pre_spawn_concurrency_bucket",
  "runner_resource_budget_vcpu_utilization_bucket",
  "runner_resource_budget_memory_utilization_bucket",
  "runner_resource_budget_lease_count_bucket",
] as const;

const SANDBOX_OP_DEFINED_KEYS = [
  "cache_key",
  "profile_name",
  "image_generation",
  "allocated_bytes",
  "handoff_path",
  "runner_id",
  "inventory_loaded",
  "inventory_observed_states",
  "inventory_output_states",
  "inventory_omitted_states",
  "dns_readiness_attempt",
  "dns_readiness_final_attempt",
  "dns_readiness_guest_duration_ms",
  "dns_readiness_host_residual_ms",
  "storage_batch_guest_timing",
  "storage_batch_resources",
  "storage_batch_guest_request_ownership_us",
  "storage_batch_guest_worker_wait_us",
  "storage_batch_guest_response_prepare_us",
  "storage_batch_containment_wall_us",
  "storage_batch_resource_collection_us",
  "storage_batch_cpu_usage_us",
  "storage_batch_cpu_throttled_us",
  "storage_batch_memory_peak_bytes",
  "storage_batch_memory_events_oom",
  "storage_batch_memory_events_oom_kill",
  "storage_batch_memory_events_oom_group_kill",
  "storage_batch_pids_events_max",
  "storage_batch_admission_ms",
  "storage_batch_request_setup_ms",
  "storage_batch_frame_builder_wait_ms",
  "storage_batch_frame_encode_ms",
  "storage_batch_writer_wait_ms",
  "storage_batch_frame_write_ms",
  "storage_batch_response_wait_ms",
  "storage_batch_result_decode_ms",
  "storage_batch_resource_log_ms",
  "storage_batch_host_timing",
  "storage_batch_payload_size_bucket",
  "storage_batch_guest_duration_ms",
  "storage_batch_outer_residual_ms",
  "is_first_run",
  "reuse_key",
] as const;

const ARCHIVE_SIZE_MISMATCH_KEYS = [
  "expected_bytes",
  "response_bytes",
  "source_kind",
  "source_index",
  "content_encoding",
] as const;

const ARCHIVE_CONNECTION_ATTEMPT_KEYS = [
  "started",
  "succeeded",
  "failed",
  "dropped",
  "active_at_headers",
  "terminal_duration_ms",
  "saturated",
] as const;

const STORAGE_STAGE_WRITE_KEYS = [
  "file_count",
  "content_bytes",
  "host_timing",
  "lock_wait_us",
  "admission_us",
  "validation_us",
  "path_lock_wait_us",
  "file_gate_wait_us",
  "request_setup_us",
  "frame_builder_wait_us",
  "frame_encode_us",
  "writer_wait_us",
  "frame_write_us",
  "response_wait_us",
  "result_decode_us",
] as const;

function sandboxOperationDimensions(
  op: SandboxOperationDimensionInput,
  runner: SandboxRunnerDimensionInput,
  sourceDimensions: Readonly<Record<string, string>>,
): Record<string, TelemetryDimensionValue> {
  const dimensions: Record<string, TelemetryDimensionValue> = {
    ...sourceDimensions,
    ...(runner.runnerHostname
      ? { runner_hostname: runner.runnerHostname }
      : {}),
    ...(runner.runnerVersion ? { runner_version: runner.runnerVersion } : {}),
  };
  assignTruthyStringEntries(dimensions, op, SANDBOX_OP_TRUTHY_KEYS);
  assignDefinedEntries(dimensions, op, SANDBOX_OP_DEFINED_KEYS);
  if (op.runner_heartbeat_generation !== undefined) {
    dimensions.runner_heartbeat_generation = String(
      op.runner_heartbeat_generation,
    );
  }
  assignDefinedEntries(
    dimensions,
    op.archive_size_mismatch,
    ARCHIVE_SIZE_MISMATCH_KEYS,
    "archive_size_mismatch_",
  );
  assignDefinedEntries(
    dimensions,
    op.archive_connection_attempt,
    ARCHIVE_CONNECTION_ATTEMPT_KEYS,
    "archive_connection_attempt_",
  );
  assignDefinedEntries(
    dimensions,
    op.storage_stage_write,
    STORAGE_STAGE_WRITE_KEYS,
    "storage_stage_",
  );
  return dimensions;
}

const heartbeatBody$ = bodyResultOf(webhookHeartbeatContract.send);
const heartbeat$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await get(heartbeatBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  const auth = getSandboxAuthForRun(body.runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }

  const db = set(writeDb$);
  const heartbeatAt = nowDate();
  // The active row outlives the public status: a run cancelled while running
  // keeps it until the runner reports completion, and its sandbox keeps
  // heartbeating meanwhile. Row existence is the only gate.
  const [run] = await db
    .update(activeAgentRuns)
    .set({ lastHeartbeatAt: heartbeatAt })
    .where(
      and(
        eq(activeAgentRuns.runId, body.runId),
        eq(activeAgentRuns.userId, auth.userId),
      ),
    )
    .returning({
      status: activeAgentRuns.status,
      triggerSource: activeAgentRuns.triggerSource,
      chatThreadId: activeAgentRuns.chatThreadId,
      startedAt: activeAgentRuns.startedAt,
    });
  signal.throwIfAborted();

  if (!run || (run.status !== "pending" && run.status !== "running")) {
    return notFound("Agent run not found");
  }
  if (
    run.chatThreadId &&
    run.startedAt &&
    run.triggerSource &&
    heartbeatAt.getTime() - run.startedAt.getTime() >=
      RUN_TIME_BUDGET_STEER_AT_MS
  ) {
    // A healthy Run should receive its warning even when the fleet cron is late.
    // Eligibility and the deterministic event ID are rechecked by the append.
    waitUntil(
      tapError(
        set(
          steerRunNearTimeBudget$,
          { runId: body.runId, chatThreadId: run.chatThreadId },
          signal,
        ),
        (error) => {
          L.warn("Run heartbeat budget warning failed", {
            runId: body.runId,
            error,
          });
        },
      ),
    );
  }

  return {
    status: 200 as const,
    body: { ok: true },
  };
});

const usageEvent$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await readUsageEventBody(get(request$).raw, signal);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  const auth = getSandboxAuthForRun(body.runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }

  if (
    body.events.some((event) => {
      return "protocol" in event;
    })
  ) {
    const result = await settle(set(ingestXResourceUsage$, body, auth, signal));
    signal.throwIfAborted();
    if (!result.ok) {
      if (result.error instanceof XResourceUsageError) {
        switch (result.error.status) {
          case 400: {
            return badRequestMessage(result.error.message);
          }
          case 404: {
            return notFound(result.error.message);
          }
          case 409: {
            return conflict(result.error.message);
          }
        }
      }
      throw result.error;
    }
    return { status: 200 as const, body: { success: true } };
  }

  await set(
    recordRunnerUsageBatch$,
    { ...auth, runId: body.runId, events: body.events },
    signal,
  );
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: { success: true },
  };
});

type TelemetryBody = zInfer<(typeof webhookTelemetryContract.send)["body"]>;
type TelemetryMetric = NonNullable<TelemetryBody["metrics"]>[number];

interface TelemetryBatch {
  readonly dataset: string;
  readonly events: readonly Record<string, unknown>[];
  readonly includesOomEvidence?: boolean;
}

interface TelemetryBatchResult {
  readonly retryableFailure: boolean;
  readonly oomEvidenceIngested: boolean;
}

function isRetryableAxiomHttpStatus(
  error: unknown,
): error is DirectAxiomIngestError {
  return (
    error instanceof DirectAxiomIngestError &&
    error.reason === "http_status" &&
    (error.status === 502 || error.status === 503 || error.status === 504)
  );
}

async function ingestTelemetryBatch(
  batch: TelemetryBatch,
  signal: AbortSignal,
): Promise<TelemetryBatchResult> {
  let attempt = 1;
  let remainingRetryWaitMs = TELEMETRY_AXIOM_RETRY_WAIT_BUDGET_MS;
  while (true) {
    signal.throwIfAborted();
    const result = await settle(
      ingestAxiomDirect(batch.dataset, batch.events, signal),
      signal,
    );
    if (result.ok) {
      return {
        retryableFailure: false,
        oomEvidenceIngested:
          batch.includesOomEvidence === true && result.value.configured,
      };
    }
    const { error } = result;
    if (
      error instanceof DirectAxiomIngestError &&
      error.reason === "transport_error"
    ) {
      return { retryableFailure: true, oomEvidenceIngested: false };
    }
    if (
      attempt >= TELEMETRY_AXIOM_MAX_ATTEMPTS ||
      !isRetryableAxiomHttpStatus(error)
    ) {
      throw error;
    }
    const waitMs = Math.max(
      TELEMETRY_AXIOM_RETRY_BASE_DELAY_MS * attempt,
      error.retryAfterMs ?? 0,
    );
    if (waitMs > remainingRetryWaitMs) {
      throw error;
    }
    remainingRetryWaitMs -= waitMs;
    await delay(waitMs, { signal });
    signal.throwIfAborted();
    attempt += 1;
  }
}

async function ingestTelemetryBatches(
  batches: readonly TelemetryBatch[],
  signal: AbortSignal,
): Promise<readonly TelemetryBatchResult[]> {
  const [singleBatch] = batches;
  if (batches.length === 1 && singleBatch) {
    return [await ingestTelemetryBatch(singleBatch, signal)];
  }
  const siblingAbort = new AbortController();
  const batchSignal = AbortSignal.any([signal, siblingAbort.signal]);
  let firstFailure: { readonly error: unknown } | undefined;
  const results = await Promise.allSettled(
    batches.map((batch) => {
      return onRejection(ingestTelemetryBatch(batch, batchSignal), (error) => {
        if (!firstFailure) {
          firstFailure = { error };
          siblingAbort.abort();
        }
      });
    }),
  );
  signal.throwIfAborted();
  if (firstFailure) {
    throw firstFailure.error;
  }
  const settled: TelemetryBatchResult[] = [];
  for (const result of results) {
    if (result.status === "rejected") {
      throw result.reason;
    }
    settled.push(result.value);
  }
  return settled;
}

const METRIC_OPTIONAL_KEYS = [
  "memory",
  "cpu_steal_percent",
  "scheduled_lag_ms",
  "control_cpu_usage_usec",
  "control_cpu_nr_throttled",
  "control_cpu_throttled_usec",
  "workload_cpu_usage_usec",
  "workload_cpu_nr_throttled",
  "workload_cpu_throttled_usec",
] as const;

const METRIC_FS_KEYS = [
  "used_bytes",
  "total_bytes",
  "available_bytes",
  "used_inodes",
  "total_inodes",
  "available_inodes",
] as const;

function telemetryMetricEvent(
  metric: TelemetryMetric,
  runId: string,
  userId: string,
): Record<string, unknown> {
  const event: Record<string, TelemetryDimensionValue> = {
    _time: metric.ts,
    runId,
    userId,
    cpu: metric.cpu,
    mem_used: metric.mem_used,
    mem_total: metric.mem_total,
  };
  assignDefinedEntries(event, metric, METRIC_OPTIONAL_KEYS);
  assignDefinedEntries(event, metric.rootfs, METRIC_FS_KEYS, "rootfs_");
  assignDefinedEntries(event, metric.home, METRIC_FS_KEYS, "home_");
  return event;
}

function telemetryOomEvents(
  evidence: NonNullable<TelemetryBody["oomEvidence"]>,
  runId: string,
  userId: string,
  sandboxId: string | undefined,
): Record<string, unknown>[] {
  const identity = {
    runId: runId,
    userId: userId,
    sandboxId: sandboxId,
    operation_id: evidence.operation_id,
    guest_boot_id: evidence.guest_boot_id,
    started_boottime_us: evidence.started_boottime_us,
    kernel_cursor: evidence.kernel_cursor,
    ingested_at: nowDate().toISOString(),
    dropped_incidents: evidence.dropped_incidents,
  };
  return [
    {
      ...identity,
      type: "guest_memory_snapshot",
      _time: evidence.sampled_at,
      sampled_at: evidence.sampled_at,
      kernel_status: evidence.kernel_status,
      groups: evidence.groups,
    },
    ...evidence.incidents.map((incident) => {
      return {
        ...identity,
        type: "guest_oom_incident",
        _time: incident.captured_at,
        incident_id: incident.id,
        captured_at: incident.captured_at,
        reason: incident.reason,
        after_observation: incident.after_observation,
        before_cleanup: incident.before_cleanup,
        kernel_status: incident.kernel_status,
        kernel_events: incident.kernel_events,
        groups: incident.groups,
      };
    }),
  ];
}

type TelemetryNetworkLog = NonNullable<TelemetryBody["networkLogs"]>[number];

function isNonNegativeFiniteNumber(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value) && value >= 0;
}

function clampSafeSum(total: number, delta: number): number {
  return Math.min(Number.MAX_SAFE_INTEGER, total + delta);
}

function modelProviderRequestOperation(
  entry: TelemetryNetworkLog,
  runId: string,
  userId: string,
  sharedDimensions: Readonly<Record<string, string>>,
): SandboxOperationAttrs | null {
  if (
    entry.type !== "http" ||
    typeof entry.firewall_name !== "string" ||
    !entry.firewall_name.startsWith(MODEL_PROVIDER_FIREWALL_PREFIX) ||
    !isNonNegativeFiniteNumber(entry.latency_ms)
  ) {
    return null;
  }

  return {
    actionType: "model_provider_request",
    sandboxType: "runner",
    durationMs: entry.latency_ms,
    success:
      entry.error === undefined &&
      typeof entry.status === "number" &&
      entry.status >= 200 &&
      entry.status < 400,
    runId,
    userId,
    timestamp: entry.timestamp,
    dimensions: {
      ...sharedDimensions,
      firewall_name: entry.firewall_name,
      ...(entry.status === undefined ? {} : { http_status: entry.status }),
      ...(isNonNegativeFiniteNumber(entry.request_size)
        ? { request_size: entry.request_size }
        : {}),
      ...(isNonNegativeFiniteNumber(entry.response_size)
        ? { response_size: entry.response_size }
        : {}),
    },
  };
}

function hasTelemetryOperationSource(body: TelemetryBody): boolean {
  return Boolean(body.sandboxOperations?.length || body.networkLogs?.length);
}

function recordTelemetryNetworkOperations(
  body: TelemetryBody,
  runId: string,
  attribution: SandboxOperationAttribution,
  userId: string,
): void {
  const entries = body.networkLogs;
  if (!entries || entries.length === 0) {
    return;
  }

  const sharedDimensions: Record<string, string> = {
    ...sandboxOperationSourceDimensions(attribution),
    ...(body.runnerHostname ? { runner_hostname: body.runnerHostname } : {}),
    ...(body.runnerVersion ? { runner_version: body.runnerVersion } : {}),
  };

  const operations: SandboxOperationAttrs[] = [];
  let netTxBytes = 0;
  let netRxBytes = 0;
  let maxConnDurationMs = 0;
  let connCount = 0;
  let hasNetworkTraffic = false;

  for (const entry of entries) {
    if (entry.type === "dns") {
      continue;
    }

    if (isNonNegativeFiniteNumber(entry.request_size)) {
      netTxBytes = clampSafeSum(netTxBytes, entry.request_size);
      hasNetworkTraffic = true;
    }
    if (isNonNegativeFiniteNumber(entry.response_size)) {
      netRxBytes = clampSafeSum(netRxBytes, entry.response_size);
      hasNetworkTraffic = true;
    }

    if (entry.type === "http" || entry.type === "tcp") {
      connCount += 1;
      hasNetworkTraffic = true;
      if (isNonNegativeFiniteNumber(entry.latency_ms)) {
        maxConnDurationMs = Math.max(maxConnDurationMs, entry.latency_ms);
      }
    }

    const requestOp = modelProviderRequestOperation(
      entry,
      runId,
      userId,
      sharedDimensions,
    );
    if (requestOp) {
      operations.push(requestOp);
    }
  }

  if (hasNetworkTraffic) {
    operations.push({
      actionType: "sandbox_network_summary",
      sandboxType: "runner",
      durationMs: maxConnDurationMs,
      success: true,
      runId,
      userId,
      dimensions: {
        ...sharedDimensions,
        net_tx_bytes: netTxBytes,
        net_rx_bytes: netRxBytes,
        max_conn_duration_ms: maxConnDurationMs,
        conn_count: connCount,
      },
    });
  }

  recordSandboxOperations(operations);
}

function recordTelemetrySandboxOperations(
  body: TelemetryBody,
  attribution: SandboxOperationAttribution,
  userId?: string,
): void {
  const sourceDimensions = sandboxOperationSourceDimensions(attribution);
  for (const op of body.sandboxOperations ?? []) {
    recordSandboxOperation({
      actionType: op.action_type,
      sandboxType: "runner",
      durationMs: op.duration_ms,
      success: op.success,
      runId: body.runId ?? op.run_id,
      ...(userId === undefined ? {} : { userId }),
      timestamp: op.ts,
      dimensions: sandboxOperationDimensions(op, body, sourceDimensions),
    });
  }
}

function handleRunlessRunnerTelemetry(
  body: TelemetryBody,
  authHeader: string | undefined,
) {
  if (
    body.systemLog !== undefined ||
    body.metrics !== undefined ||
    body.networkLogs !== undefined ||
    body.oomEvidence !== undefined ||
    body.sandboxId !== undefined ||
    !body.sandboxOperations?.length
  ) {
    return badRequestMessage(
      "Runless telemetry accepts sandbox operations only",
    );
  }
  if (!isOfficialRunnerAuthorization(authHeader)) {
    return unauthorizedRunMismatch;
  }
  recordTelemetrySandboxOperations(body, {
    runnerAuthType: "official-runner",
  });
  return { status: 200 as const, body: { success: true } };
}

const telemetryBody$ = bodyResultOf(webhookTelemetryContract.send);
const runOperationAttributionColumns = Object.freeze({
  launchFramework: sql`${activeAgentRuns.launchSnapshot}->>'framework'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  ),
  modelProvider: activeAgentRuns.modelProvider,
});

const telemetry$ = command(async ({ get }, signal: AbortSignal) => {
  const bodyResult = await get(telemetryBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  const runId = body.runId;
  if (runId === undefined) {
    return handleRunlessRunnerTelemetry(body, get(authorization$));
  }
  const authResult = resolveSandboxAuthForRun(runId, get(authorization$));
  if (!authResult.ok) {
    L.warn("Agent telemetry rejected sandbox auth", {
      authFailureReason: authResult.reason,
    });
    return unauthorizedRunMismatch;
  }
  const { auth } = authResult;
  if (
    body.sandboxOperations?.some((op) => {
      return op.run_id !== undefined && op.run_id !== runId;
    })
  ) {
    return unauthorizedRunMismatch;
  }

  let attribution: SandboxOperationAttribution | undefined;
  if (hasTelemetryOperationSource(body)) {
    const [run] = await get(db$)
      .select({ attribution: runOperationAttributionColumns })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.userId, auth.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    // Runner flushes after completion releases the active run. Its signed
    // sandbox token still identifies the framework used for this launch.
    attribution = run?.attribution ?? {
      launchFramework: auth.launchFramework ?? null,
      modelProvider: null,
    };
  }

  const telemetryBatches: TelemetryBatch[] = [];

  if (body.systemLog) {
    telemetryBatches.push({
      dataset: getDatasetName(SANDBOX_TELEMETRY_SYSTEM_DATASET),
      events: [
        {
          _time: nowDate().toISOString(),
          runId: runId,
          userId: auth.userId,
          log: body.systemLog,
        },
      ],
    });
  }

  if (body.metrics && body.metrics.length > 0) {
    telemetryBatches.push({
      dataset: getDatasetName(SANDBOX_TELEMETRY_METRICS_DATASET),
      events: body.metrics.map((metric) => {
        return telemetryMetricEvent(metric, runId, auth.userId);
      }),
    });
  }

  if (body.oomEvidence) {
    telemetryBatches.push({
      includesOomEvidence: true,
      dataset: getDatasetName(SANDBOX_TELEMETRY_METRICS_DATASET),
      events: telemetryOomEvents(
        body.oomEvidence,
        runId,
        auth.userId,
        body.sandboxId,
      ),
    });
  }

  if (body.networkLogs && body.networkLogs.length > 0) {
    telemetryBatches.push({
      dataset: getDatasetName(SANDBOX_TELEMETRY_NETWORK_DATASET),
      events: body.networkLogs.map(({ timestamp, ...rest }) => {
        return { ...rest, _time: timestamp, runId, userId: auth.userId };
      }),
    });
  }

  let oomEvidenceIngested = false;
  if (telemetryBatches.length > 0) {
    const ingestionResults = await ingestTelemetryBatches(
      telemetryBatches,
      signal,
    );
    signal.throwIfAborted();
    if (
      ingestionResults.some((result) => {
        return result.retryableFailure;
      })
    ) {
      return createErrorResponse(
        "INTERNAL_SERVER_ERROR",
        "Internal server error",
      );
    }
    oomEvidenceIngested = ingestionResults.some((result) => {
      return result.oomEvidenceIngested;
    });
  }

  if (attribution !== undefined) {
    recordTelemetrySandboxOperations(body, attribution, auth.userId);
    recordTelemetryNetworkOperations(body, runId, attribution, auth.userId);
  }

  return {
    status: 200 as const,
    body: {
      success: true,
      id: runId,
      ...(oomEvidenceIngested ? { oomEvidenceVersion: 1 as const } : {}),
    },
  };
});

export const webhooksAgentHealthUsageTelemetryRoutes: readonly RouteEntry[] = [
  {
    route: webhookHeartbeatContract.send,
    handler: heartbeat$,
  },
  {
    route: runWebhookContract.usageEvent,
    handler: usageEvent$,
  },
  {
    route: webhookTelemetryContract.send,
    handler: telemetry$,
  },
];
