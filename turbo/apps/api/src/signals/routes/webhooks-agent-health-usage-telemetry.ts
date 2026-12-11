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
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { and, eq, inArray, sql } from "drizzle-orm";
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
import { runnerAuth$ } from "../auth/runner-auth";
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

function runnerResourceBudgetDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string> {
  return {
    ...(op.runner_resource_budget_vcpu_utilization_bucket
      ? {
          runner_resource_budget_vcpu_utilization_bucket:
            op.runner_resource_budget_vcpu_utilization_bucket,
        }
      : {}),
    ...(op.runner_resource_budget_memory_utilization_bucket
      ? {
          runner_resource_budget_memory_utilization_bucket:
            op.runner_resource_budget_memory_utilization_bucket,
        }
      : {}),
    ...(op.runner_resource_budget_lease_count_bucket
      ? {
          runner_resource_budget_lease_count_bucket:
            op.runner_resource_budget_lease_count_bucket,
        }
      : {}),
  };
}

function dnsReadinessDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | number | boolean> {
  return {
    ...(op.dns_readiness_attempt !== undefined
      ? { dns_readiness_attempt: op.dns_readiness_attempt }
      : {}),
    ...(op.dns_readiness_final_attempt !== undefined
      ? { dns_readiness_final_attempt: op.dns_readiness_final_attempt }
      : {}),
    ...(op.dns_readiness_guest_duration_ms !== undefined
      ? { dns_readiness_guest_duration_ms: op.dns_readiness_guest_duration_ms }
      : {}),
    ...(op.dns_readiness_host_residual_ms !== undefined
      ? { dns_readiness_host_residual_ms: op.dns_readiness_host_residual_ms }
      : {}),
    ...(op.dns_readiness_timing
      ? { dns_readiness_timing: op.dns_readiness_timing }
      : {}),
  };
}

function storageBatchGuestEvidenceDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | number> {
  return {
    ...(op.storage_batch_guest_timing !== undefined
      ? { storage_batch_guest_timing: op.storage_batch_guest_timing }
      : {}),
    ...(op.storage_batch_resources !== undefined
      ? { storage_batch_resources: op.storage_batch_resources }
      : {}),
    ...(op.storage_batch_guest_request_ownership_us !== undefined
      ? {
          storage_batch_guest_request_ownership_us:
            op.storage_batch_guest_request_ownership_us,
        }
      : {}),
    ...(op.storage_batch_guest_worker_wait_us !== undefined
      ? {
          storage_batch_guest_worker_wait_us:
            op.storage_batch_guest_worker_wait_us,
        }
      : {}),
    ...(op.storage_batch_guest_response_prepare_us !== undefined
      ? {
          storage_batch_guest_response_prepare_us:
            op.storage_batch_guest_response_prepare_us,
        }
      : {}),
    ...(op.storage_batch_containment_wall_us !== undefined
      ? {
          storage_batch_containment_wall_us:
            op.storage_batch_containment_wall_us,
        }
      : {}),
    ...(op.storage_batch_resource_collection_us !== undefined
      ? {
          storage_batch_resource_collection_us:
            op.storage_batch_resource_collection_us,
        }
      : {}),
    ...(op.storage_batch_cpu_usage_us !== undefined
      ? { storage_batch_cpu_usage_us: op.storage_batch_cpu_usage_us }
      : {}),
    ...(op.storage_batch_cpu_throttled_us !== undefined
      ? { storage_batch_cpu_throttled_us: op.storage_batch_cpu_throttled_us }
      : {}),
    ...(op.storage_batch_memory_peak_bytes !== undefined
      ? { storage_batch_memory_peak_bytes: op.storage_batch_memory_peak_bytes }
      : {}),
    ...(op.storage_batch_memory_events_oom !== undefined
      ? { storage_batch_memory_events_oom: op.storage_batch_memory_events_oom }
      : {}),
    ...(op.storage_batch_memory_events_oom_kill !== undefined
      ? {
          storage_batch_memory_events_oom_kill:
            op.storage_batch_memory_events_oom_kill,
        }
      : {}),
    ...(op.storage_batch_memory_events_oom_group_kill !== undefined
      ? {
          storage_batch_memory_events_oom_group_kill:
            op.storage_batch_memory_events_oom_group_kill,
        }
      : {}),
    ...(op.storage_batch_pids_events_max !== undefined
      ? { storage_batch_pids_events_max: op.storage_batch_pids_events_max }
      : {}),
  };
}

function storageBatchDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | number> {
  return {
    ...storageBatchGuestEvidenceDimensions(op),
    ...(op.storage_batch_admission_ms !== undefined
      ? { storage_batch_admission_ms: op.storage_batch_admission_ms }
      : {}),
    ...(op.storage_batch_request_setup_ms !== undefined
      ? { storage_batch_request_setup_ms: op.storage_batch_request_setup_ms }
      : {}),
    ...(op.storage_batch_frame_builder_wait_ms !== undefined
      ? {
          storage_batch_frame_builder_wait_ms:
            op.storage_batch_frame_builder_wait_ms,
        }
      : {}),
    ...(op.storage_batch_frame_encode_ms !== undefined
      ? { storage_batch_frame_encode_ms: op.storage_batch_frame_encode_ms }
      : {}),
    ...(op.storage_batch_writer_wait_ms !== undefined
      ? { storage_batch_writer_wait_ms: op.storage_batch_writer_wait_ms }
      : {}),
    ...(op.storage_batch_frame_write_ms !== undefined
      ? { storage_batch_frame_write_ms: op.storage_batch_frame_write_ms }
      : {}),
    ...(op.storage_batch_response_wait_ms !== undefined
      ? { storage_batch_response_wait_ms: op.storage_batch_response_wait_ms }
      : {}),
    ...(op.storage_batch_result_decode_ms !== undefined
      ? { storage_batch_result_decode_ms: op.storage_batch_result_decode_ms }
      : {}),
    ...(op.storage_batch_resource_log_ms !== undefined
      ? { storage_batch_resource_log_ms: op.storage_batch_resource_log_ms }
      : {}),
    ...(op.storage_batch_host_timing !== undefined
      ? { storage_batch_host_timing: op.storage_batch_host_timing }
      : {}),
    ...(op.storage_batch_payload_size_bucket !== undefined
      ? {
          storage_batch_payload_size_bucket:
            op.storage_batch_payload_size_bucket,
        }
      : {}),
    ...(op.storage_batch_guest_duration_ms !== undefined
      ? { storage_batch_guest_duration_ms: op.storage_batch_guest_duration_ms }
      : {}),
    ...(op.storage_batch_outer_residual_ms !== undefined
      ? { storage_batch_outer_residual_ms: op.storage_batch_outer_residual_ms }
      : {}),
    ...(op.storage_batch_timing
      ? { storage_batch_timing: op.storage_batch_timing }
      : {}),
  };
}

function storageStageWriteDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | number> {
  const stage = op.storage_stage_write;
  if (!stage) {
    return {};
  }
  return {
    storage_stage_file_count: stage.file_count,
    storage_stage_content_bytes: stage.content_bytes,
    storage_stage_host_timing: stage.host_timing,
    ...(stage.lock_wait_us === undefined
      ? {}
      : { storage_stage_lock_wait_us: stage.lock_wait_us }),
    ...(stage.admission_us === undefined
      ? {}
      : { storage_stage_admission_us: stage.admission_us }),
    ...(stage.validation_us === undefined
      ? {}
      : { storage_stage_validation_us: stage.validation_us }),
    ...(stage.path_lock_wait_us === undefined
      ? {}
      : { storage_stage_path_lock_wait_us: stage.path_lock_wait_us }),
    ...(stage.file_gate_wait_us === undefined
      ? {}
      : { storage_stage_file_gate_wait_us: stage.file_gate_wait_us }),
    ...(stage.request_setup_us === undefined
      ? {}
      : { storage_stage_request_setup_us: stage.request_setup_us }),
    ...(stage.frame_builder_wait_us === undefined
      ? {}
      : { storage_stage_frame_builder_wait_us: stage.frame_builder_wait_us }),
    ...(stage.frame_encode_us === undefined
      ? {}
      : { storage_stage_frame_encode_us: stage.frame_encode_us }),
    ...(stage.writer_wait_us === undefined
      ? {}
      : { storage_stage_writer_wait_us: stage.writer_wait_us }),
    ...(stage.frame_write_us === undefined
      ? {}
      : { storage_stage_frame_write_us: stage.frame_write_us }),
    ...(stage.response_wait_us === undefined
      ? {}
      : { storage_stage_response_wait_us: stage.response_wait_us }),
    ...(stage.result_decode_us === undefined
      ? {}
      : { storage_stage_result_decode_us: stage.result_decode_us }),
  };
}

function archiveConnectionAttemptDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, number | boolean> {
  const attempt = op.archive_connection_attempt;
  if (!attempt) {
    return {};
  }
  return {
    archive_connection_attempt_started: attempt.started,
    archive_connection_attempt_succeeded: attempt.succeeded,
    archive_connection_attempt_failed: attempt.failed,
    archive_connection_attempt_dropped: attempt.dropped,
    archive_connection_attempt_active_at_headers: attempt.active_at_headers,
    archive_connection_attempt_terminal_duration_ms:
      attempt.terminal_duration_ms,
    archive_connection_attempt_saturated: attempt.saturated,
  };
}

function homeObservationDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | number | boolean> {
  return {
    ...(op.cache_key === undefined ? {} : { cache_key: op.cache_key }),
    ...(op.profile_name === undefined ? {} : { profile_name: op.profile_name }),
    ...(op.image_generation === undefined
      ? {}
      : { image_generation: op.image_generation }),
    ...(op.allocated_bytes === undefined
      ? {}
      : { allocated_bytes: op.allocated_bytes }),
    ...(op.handoff_path === undefined ? {} : { handoff_path: op.handoff_path }),
    ...(op.runner_id === undefined ? {} : { runner_id: op.runner_id }),
    ...(op.runner_heartbeat_generation === undefined
      ? {}
      : {
          runner_heartbeat_generation: String(op.runner_heartbeat_generation),
        }),
    ...(op.inventory_loaded === undefined
      ? {}
      : { inventory_loaded: op.inventory_loaded }),
    ...(op.inventory_observed_states === undefined
      ? {}
      : { inventory_observed_states: op.inventory_observed_states }),
    ...(op.inventory_output_states === undefined
      ? {}
      : { inventory_output_states: op.inventory_output_states }),
    ...(op.inventory_omitted_states === undefined
      ? {}
      : { inventory_omitted_states: op.inventory_omitted_states }),
  };
}

function sandboxOperationDimensions(
  op: SandboxOperationDimensionInput,
  runner: SandboxRunnerDimensionInput,
  sourceDimensions: Readonly<Record<string, string>>,
): Record<string, string | number | boolean> {
  return {
    ...sourceDimensions,
    ...(runner.runnerHostname
      ? { runner_hostname: runner.runnerHostname }
      : {}),
    ...(runner.runnerVersion ? { runner_version: runner.runnerVersion } : {}),
    ...(op.error ? { error: op.error } : {}),
    ...(op.outcome ? { outcome: op.outcome } : {}),
    ...(op.reason ? { reason: op.reason } : {}),
    ...homeObservationDimensions(op),
    ...(op.archive_size_mismatch
      ? {
          archive_size_mismatch_expected_bytes:
            op.archive_size_mismatch.expected_bytes,
          archive_size_mismatch_response_bytes:
            op.archive_size_mismatch.response_bytes,
          archive_size_mismatch_source_kind:
            op.archive_size_mismatch.source_kind,
          archive_size_mismatch_source_index:
            op.archive_size_mismatch.source_index,
          archive_size_mismatch_content_encoding:
            op.archive_size_mismatch.content_encoding,
        }
      : {}),
    ...archiveConnectionAttemptDimensions(op),
    ...storageStageWriteDimensions(op),
    ...dnsReadinessDimensions(op),
    ...storageBatchDimensions(op),
    ...sandboxStartupContextDimensions(op),
    ...(op.sandbox_reuse_result
      ? { sandbox_reuse_result: op.sandbox_reuse_result }
      : {}),
    ...(op.runner_pre_spawn_concurrency_bucket
      ? {
          runner_pre_spawn_concurrency_bucket:
            op.runner_pre_spawn_concurrency_bucket,
        }
      : {}),
    ...runnerResourceBudgetDimensions(op),
  };
}

function sandboxStartupContextDimensions(
  op: SandboxOperationDimensionInput,
): Record<string, string | boolean> {
  return {
    ...(op.runner_startup_path
      ? { runner_startup_path: op.runner_startup_path }
      : {}),
    ...(op.is_first_run !== undefined ? { is_first_run: op.is_first_run } : {}),
    ...(op.reuse_key !== undefined ? { reuse_key: op.reuse_key } : {}),
    ...(op.home_reuse_result
      ? { home_reuse_result: op.home_reuse_result }
      : {}),
  };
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
  await db
    .update(activeAgentRuns)
    .set({ lastHeartbeatAt: heartbeatAt })
    .where(
      and(
        eq(activeAgentRuns.runId, body.runId),
        eq(activeAgentRuns.userId, auth.userId),
      ),
    );
  signal.throwIfAborted();
  const result = await db
    .select({
      triggerSource: activeAgentRuns.triggerSource,
      chatThreadId: activeAgentRuns.chatThreadId,
      startedAt: activeAgentRuns.startedAt,
    })
    .from(activeAgentRuns)
    .where(
      and(
        eq(activeAgentRuns.runId, body.runId),
        eq(activeAgentRuns.userId, auth.userId),
        inArray(activeAgentRuns.status, ["pending", "running"]),
      ),
    );
  signal.throwIfAborted();

  if (result.length === 0) {
    return notFound("Agent run not found");
  }

  const run = result[0];
  if (
    run?.chatThreadId &&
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

function telemetryMetricEvent(
  metric: TelemetryMetric,
  runId: string,
  userId: string,
): Record<string, unknown> {
  return {
    _time: metric.ts,
    runId,
    userId,
    cpu: metric.cpu,
    ...(metric.memory === undefined ? {} : { memory: metric.memory }),
    ...(metric.cpu_steal_percent === undefined
      ? {}
      : { cpu_steal_percent: metric.cpu_steal_percent }),
    ...(metric.scheduled_lag_ms === undefined
      ? {}
      : { scheduled_lag_ms: metric.scheduled_lag_ms }),
    mem_used: metric.mem_used,
    mem_total: metric.mem_total,
    ...(metric.rootfs === undefined
      ? {}
      : {
          rootfs_used_bytes: metric.rootfs.used_bytes,
          rootfs_total_bytes: metric.rootfs.total_bytes,
          rootfs_available_bytes: metric.rootfs.available_bytes,
          rootfs_used_inodes: metric.rootfs.used_inodes,
          rootfs_total_inodes: metric.rootfs.total_inodes,
          rootfs_available_inodes: metric.rootfs.available_inodes,
        }),
    ...(metric.home === undefined
      ? {}
      : {
          home_used_bytes: metric.home.used_bytes,
          home_total_bytes: metric.home.total_bytes,
          home_available_bytes: metric.home.available_bytes,
          home_used_inodes: metric.home.used_inodes,
          home_total_inodes: metric.home.total_inodes,
          home_available_inodes: metric.home.available_inodes,
        }),
    ...(metric.control_cpu_usage_usec === undefined
      ? {}
      : { control_cpu_usage_usec: metric.control_cpu_usage_usec }),
    ...(metric.control_cpu_nr_throttled === undefined
      ? {}
      : { control_cpu_nr_throttled: metric.control_cpu_nr_throttled }),
    ...(metric.control_cpu_throttled_usec === undefined
      ? {}
      : { control_cpu_throttled_usec: metric.control_cpu_throttled_usec }),
    ...(metric.workload_cpu_usage_usec === undefined
      ? {}
      : { workload_cpu_usage_usec: metric.workload_cpu_usage_usec }),
    ...(metric.workload_cpu_nr_throttled === undefined
      ? {}
      : { workload_cpu_nr_throttled: metric.workload_cpu_nr_throttled }),
    ...(metric.workload_cpu_throttled_usec === undefined
      ? {}
      : { workload_cpu_throttled_usec: metric.workload_cpu_throttled_usec }),
  };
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

const allUserRunnerRunsOwned$ = command(
  async (
    { get },
    args: { readonly userId: string; readonly runIds: readonly string[] },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = get(db$);
    const active = await db
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          inArray(activeAgentRuns.runId, args.runIds),
          eq(activeAgentRuns.userId, args.userId),
        ),
      );
    signal.throwIfAborted();
    const owned = new Set(
      active.map((row) => {
        return row.id;
      }),
    );
    const remaining = args.runIds.filter((id) => {
      return !owned.has(id);
    });
    if (remaining.length > 0) {
      const terminal = await db
        .select({ id: chatEvents.runId })
        .from(chatEvents)
        .where(
          and(
            inArray(chatEvents.runId, remaining),
            eq(chatEvents.userId, args.userId),
            chatEventTerminalPredicate(chatEvents.eventType),
          ),
        );
      signal.throwIfAborted();
      for (const row of terminal) {
        if (row.id) {
          owned.add(row.id);
        }
      }
    }
    return owned.size === args.runIds.length;
  },
);

const runnerTelemetry$ = command(
  async ({ get, set }, body: TelemetryBody, signal: AbortSignal) => {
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
    const runnerAuth = await set(runnerAuth$, get(authorization$), signal);
    signal.throwIfAborted();
    if (!runnerAuth) {
      return unauthorizedRunMismatch;
    }
    if (runnerAuth.type === "user") {
      const runIds = [
        ...new Set(
          body.sandboxOperations.flatMap((op) => {
            return op.run_id === undefined ? [] : [op.run_id];
          }),
        ),
      ];
      if (
        runIds.length > 0 &&
        !(await set(
          allUserRunnerRunsOwned$,
          { userId: runnerAuth.userId, runIds },
          signal,
        ))
      ) {
        return unauthorizedRunMismatch;
      }
    }
    recordTelemetrySandboxOperations(
      body,
      { runnerAuthType: runnerAuth.type },
      runnerAuth.type === "user" ? runnerAuth.userId : undefined,
    );
    return { status: 200 as const, body: { success: true } };
  },
);

function networkTelemetryEvents(
  entries: NonNullable<TelemetryBody["networkLogs"]>,
  runId: string,
  userId: string,
) {
  return entries.map(({ timestamp, ...rest }) => {
    return { ...rest, _time: timestamp, runId, userId };
  });
}

const telemetryBody$ = bodyResultOf(webhookTelemetryContract.send);
const runOperationAttributionColumns = Object.freeze({
  framework: activeAgentRuns.framework,
  launchFramework: sql`${activeAgentRuns.launchSnapshot}->>'framework'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  ),
  modelProvider: activeAgentRuns.modelProvider,
});

const telemetry$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await get(telemetryBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  const runId = body.runId;
  if (runId === undefined) {
    return set(runnerTelemetry$, body, signal);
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
    attribution = run?.attribution ?? {
      framework: null,
      launchFramework: null,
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
      events: networkTelemetryEvents(body.networkLogs, runId, auth.userId),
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
