import { randomUUID } from "node:crypto";
import { normalizeBuildCommitSha } from "../../lib/build-info";
import {
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../../lib/db-instrumentation";
import { env } from "../../lib/env";
import { monotonicNow, now } from "../../lib/time";
import type { AuthTokenType } from "../../types/auth";
import { recordApiOperationTimings } from "../external/sandbox-op-log";
import { observeFulfillment, safeSync, settleIncludingAbort } from "../utils";
import type { ExecutionSnapshotTimingObserver } from "./execution-global-model-context.service";

type EnqueueStage =
  | "route_prelude"
  | "auth"
  | "body"
  | "references"
  | "suggestion_validation"
  | "context_ready"
  | "thread_selection"
  | "followup_validation"
  | "attachments"
  | "model_capture"
  | "publication";

type TimingRecord = Parameters<typeof recordApiOperationTimings>[0][number];
type ContextDependency =
  | "chat_member_snapshot"
  | "authorization"
  | "model_catalog"
  | "model_inputs"
  | "source_run";
type PublicationAdmitPrefetchStart =
  "spare_idle" | "on_acquire" | "post_publication";

/** One HTTP request owns these observations, including sends that create no Run. */
export class ChatEnqueueTimingCollector {
  readonly observationId = randomUUID();
  private readonly records: TimingRecord[] = [];
  private readonly authStartedAt = monotonicNow();
  private authFinished = false;
  private closed = false;
  private kind: "normal" | "recall" | "interrupt" | "unparsed" = "unparsed";
  private authType: AuthTokenType | undefined;
  private threadKind: "new" | "existing" | undefined;
  private outcome: "accepted" | "replayed" = "accepted";
  private attachmentDetails: Record<string, unknown> = {};
  private readonly contextTiming: Record<string, string | number> = {};
  private readonly publicationTiming: Record<string, string | number> = {};
  private readonly dependencyReadyAt: Partial<
    Record<ContextDependency, number>
  > = {};

  constructor(private readonly requestReceivedAt: number) {
    const startedAt = now();
    this.record("route_prelude", startedAt - requestReceivedAt, true, {
      finishedAt: startedAt,
    });
  }

  setKind(kind: typeof this.kind): void {
    this.kind = kind;
  }

  setSendContext(authType: AuthTokenType, hasThread: boolean): void {
    this.authType = authType;
    this.threadKind = hasThread ? "existing" : "new";
  }

  setOutcome(outcome: typeof this.outcome): void {
    this.outcome = outcome;
  }

  observeContextDependency(
    dependency: ContextDependency,
    result: Promise<unknown>,
  ): void {
    // Observe the producer without wrapping the promise consumed by the send.
    observeFulfillment(result, () => {
      this.dependencyReadyAt[dependency] = monotonicNow();
    });
  }

  readonly recordExecutionSnapshotTiming: ExecutionSnapshotTimingObserver = (
    dimensions,
  ) => {
    Object.assign(this.contextTiming, dimensions);
  };

  async observeSourceRunQuery<T>(statement: PromiseLike<T>): Promise<T> {
    const pool: PgPoolAcquisitionCapture = { acquisitions: [] };
    const client: PgQueryExecutionCapture = { executions: [] };
    const startedAt = monotonicNow();
    return await withPgPoolAcquisitionCapture(pool, () => {
      return withPgQueryExecutionCapture(client, async () => {
        return await statement;
      });
    }).finally(() => {
      safeSync(() => {
        const finishedAt = monotonicNow();
        this.dependencyReadyAt.source_run = finishedAt;
        const checkout =
          pool.acquisitions.length === 1 ? pool.acquisitions[0] : undefined;
        const query =
          client.executions.length === 1 ? client.executions[0] : undefined;
        Object.assign(this.contextTiming, {
          context_source_run_query_ms: finishedAt - startedAt,
          context_source_run_pool_acquire_count: pool.acquisitions.length,
          context_source_run_client_call_count: client.executions.length,
          ...(checkout
            ? {
                context_source_run_pool_acquire_ms: checkout.durationMs,
                context_source_run_pool_acquire_path: checkout.path,
              }
            : {}),
          ...(query
            ? { context_source_run_client_call_ms: query.durationMs }
            : {}),
        });
      });
    });
  }

  recordVoiceValidationStarted(): void {
    this.contextTiming.context_voice_validation_entered = 1;
  }

  setPublicationAdmitPrefetchStart(mode: PublicationAdmitPrefetchStart): void {
    this.publicationTiming.publication_admit_prefetch_start = mode;
  }

  async observePublicationQuery<T>(
    execute: () => PromiseLike<T>,
    options?: { readonly onAcquire?: () => void },
  ): Promise<T> {
    const pool: PgPoolAcquisitionCapture = {
      acquisitions: [],
      ...(options?.onAcquire ? { onAcquire: options.onAcquire } : {}),
    };
    const client: PgQueryExecutionCapture = { executions: [] };
    const startedAt = monotonicNow();
    return await withPgPoolAcquisitionCapture(pool, () => {
      return withPgQueryExecutionCapture(client, async () => {
        return await execute();
      });
    }).finally(() => {
      safeSync(() => {
        const durationMs = monotonicNow() - startedAt;
        const checkout =
          pool.acquisitions.length === 1 ? pool.acquisitions[0] : undefined;
        const query =
          client.executions.length === 1 ? client.executions[0] : undefined;
        Object.assign(this.publicationTiming, {
          publication_query_ms: durationMs,
          publication_pool_acquire_count: pool.acquisitions.length,
          publication_client_call_count: client.executions.length,
          ...(checkout
            ? {
                publication_pool_acquire_ms: checkout.durationMs,
                publication_pool_acquire_path: checkout.path,
              }
            : {}),
          ...(query ? { publication_client_call_ms: query.durationMs } : {}),
          ...(checkout && query
            ? {
                // Client wall time includes network and driver parsing.
                publication_query_remainder_ms: Math.max(
                  0,
                  durationMs - checkout.durationMs - query.durationMs,
                ),
              }
            : {}),
        });
      });
    });
  }

  private contextReadyDimensions(
    startedAt: number,
  ): Record<string, string | number> {
    const dimensions = { ...this.contextTiming };
    for (const [dependency, readyAt] of Object.entries(
      this.dependencyReadyAt,
    )) {
      dimensions[`context_${dependency}_ready_offset_ms`] = readyAt - startedAt;
    }
    return dimensions;
  }

  setAttachmentDetails(details: {
    readonly references: number;
    readonly unique: number;
    readonly completedPrivate: number;
    readonly verifiedPrivate: number;
    readonly public: number;
    readonly sqlReads: number;
    readonly head: number;
    readonly list: number;
    readonly contentTypes: readonly string[];
  }): void {
    this.attachmentDetails = {
      attachment_references: details.references,
      attachment_unique_lookups: details.unique,
      attachment_completed_private: details.completedPrivate,
      attachment_verified_private: details.verifiedPrivate,
      attachment_public: details.public,
      attachment_sql_reads: details.sqlReads,
      attachment_storage_head_calls: details.head,
      attachment_storage_list_calls: details.list,
      attachment_content_types: details.contentTypes,
    };
  }

  recordAuth(success: boolean): void {
    if (this.authFinished) {
      return;
    }
    this.authFinished = true;
    this.record("auth", monotonicNow() - this.authStartedAt, success);
  }

  private record(
    stage: EnqueueStage | "request_to_commit" | "request_total",
    durationMs: number,
    success: boolean,
    observation?: {
      readonly finishedAt?: number;
      readonly spanKind?: "parent" | "nested";
      readonly dimensions?: Record<string, string | number>;
    },
  ): void {
    safeSync(() => {
      if (!this.closed) {
        this.records.push({
          actionType: `chat_enqueue_${stage}`,
          durationMs: Math.max(0, durationMs),
          timestamp: new Date(observation?.finishedAt ?? now()).toISOString(),
          success,
          dimensions: {
            span_kind: observation?.spanKind ?? "nested",
            ...(stage === "attachments" ? this.attachmentDetails : {}),
            ...observation?.dimensions,
          },
        });
      }
    });
  }

  committed(finishedAt: number): void {
    this.record(
      "request_to_commit",
      finishedAt - this.requestReceivedAt,
      true,
      { finishedAt, spanKind: "parent" },
    );
  }

  async measure<T>(
    stage: EnqueueStage,
    operation: () => T | Promise<T>,
  ): Promise<T> {
    const startedAt = monotonicNow();
    let success = false;
    return await (async () => {
      const value = await operation();
      success = true;
      return value;
    })().finally(() => {
      this.record(
        stage,
        monotonicNow() - startedAt,
        success,
        stage === "context_ready"
          ? { dimensions: this.contextReadyDimensions(startedAt) }
          : stage === "publication"
            ? { dimensions: { ...this.publicationTiming } }
            : undefined,
      );
    });
  }

  async observeResponse<T extends { readonly status: number }>(
    operation: () => Promise<T>,
    signal: AbortSignal,
  ): Promise<T> {
    // Own cancellation until the terminal batch has been enqueued, then
    // propagate the exact original response or thrown value.
    const response = await settleIncludingAbort(operation);
    await this.flush(
      response.ok ? response.value.status : undefined,
      signal.aborted,
    );
    if (!response.ok) {
      throw response.error;
    }
    return response.value;
  }

  private async flush(
    status: number | undefined,
    cancelled: boolean,
  ): Promise<void> {
    if (this.closed) {
      return;
    }
    this.recordAuth(false);
    const finishedAt = now();
    this.record(
      "request_total",
      finishedAt - this.requestReceivedAt,
      status !== undefined && status < 400 && !cancelled,
      { finishedAt, spanKind: "parent" },
    );
    this.closed = true;
    const records = this.records.splice(0);
    // The sink may throw AbortError independently of the caller's cancellation.
    // It must never replace the original response or original thrown value.
    await settleIncludingAbort(() => {
      const commit = normalizeBuildCommitSha(env("GIT_COMMIT_SHA"));
      recordApiOperationTimings(
        records.map((record) => {
          return {
            ...record,
            dimensions: {
              ...record.dimensions,
              enqueue_observation_id: this.observationId,
              enqueue_kind: this.kind,
              ...(this.authType ? { enqueue_auth_type: this.authType } : {}),
              ...(this.threadKind
                ? { enqueue_thread_kind: this.threadKind }
                : {}),
              enqueue_outcome: cancelled
                ? "cancelled"
                : status === undefined || status >= 500
                  ? "error"
                  : status >= 400
                    ? "rejected"
                    : this.outcome === "replayed"
                      ? "replayed"
                      : "accepted",
              ...(status === undefined ? {} : { http_status: status }),
              ...(commit ? { api_commit_sha: commit } : {}),
            },
          };
        }),
      );
    });
  }
}

export async function measureChatEnqueue<T>(
  timing: ChatEnqueueTimingCollector | undefined,
  stage: EnqueueStage,
  operation: () => T | Promise<T>,
): Promise<T> {
  return timing ? await timing.measure(stage, operation) : await operation();
}
