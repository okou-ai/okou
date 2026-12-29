import { randomUUID } from "node:crypto";
import { promisify } from "node:util";
import { gzip } from "node:zlib";
import { runnerDispatchResponseSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import { getBuildVersion, normalizeBuildCommitSha } from "../../lib/build-info";
import { env } from "../../lib/env";
import { monotonicNow } from "../../lib/time";
import { safeSync, settleIncludingAbort } from "../utils";
import type { DirectRunTarget } from "../services/direct-run-ownership.service";
import type { DirectRunCandidate } from "../services/runner-reuse-preference";
import { recordSandboxOperation } from "./sandbox-op-log";

type RunnerDispatchEncoding = "identity" | "gzip";

type DispatchObservation =
  "accepted" | "rejected" | "busy" | "homeBusy" | "unknown" | "not-delivered";

// Compress payloads exceeding a single 10-MSS TCP slow-start flight / 16 KiB TLS record.
const gzipMinBodyBytes = 16 * 1024;
// Fit typical compressed dispatches in one output chunk to avoid worker resubmissions.
const gzipOutputChunkBytes = 128 * 1024;
const gzipAsync = promisify(gzip);
export function runnerDispatchEncoding(
  bodyBytes: number,
): RunnerDispatchEncoding {
  return bodyBytes >= gzipMinBodyBytes ? "gzip" : "identity";
}

export async function gzipRunnerDispatchBody(body: string, bodyBytes: number) {
  const startedAt = monotonicNow();
  const compressed = await settleIncludingAbort(() => {
    return gzipAsync(body, { level: 1, chunkSize: gzipOutputChunkBytes });
  });
  return {
    bytes:
      compressed.ok && compressed.value.byteLength < bodyBytes
        ? Uint8Array.from(compressed.value)
        : undefined,
    elapsedMs: monotonicNow() - startedAt,
  };
}

function definitelyNotConnected(error: unknown): boolean {
  if (!(error instanceof Error)) {
    return false;
  }
  if (
    "code" in error &&
    (error.code === "ECONNREFUSED" ||
      error.code === "ENOTFOUND" ||
      error.code === "EAI_AGAIN" ||
      error.code === "UND_ERR_CONNECT_TIMEOUT")
  ) {
    return true;
  }
  if (error instanceof AggregateError && error.errors.length > 0) {
    return error.errors.every(definitelyNotConnected);
  }
  return error.cause instanceof Error && definitelyNotConnected(error.cause);
}

function dispatchRequestOptions(
  serviceToken: string,
  encoding: RunnerDispatchEncoding,
  attemptId: string,
) {
  return {
    method: "POST",
    cache: "no-store" as const,
    headers: {
      authorization: `Bearer ${serviceToken}`,
      "content-type": "application/json",
      "x-okou-dispatch-attempt-id": attemptId,
      ...(encoding === "gzip" ? { "content-encoding": "gzip" } : {}),
    },
  };
}

export type RunnerDispatchOfferEncodeSource =
  "pre_commit" | "post_commit_rebuilt" | "post_commit";

export interface RunnerDispatchPreparationTiming {
  readonly candidateStartedAt: number;
  readonly candidateReadyAt: number;
  readonly contextStartedAt: number;
  readonly contextReadyAt: number;
  readonly ownerWriteMs: number;
  readonly ownerFolded: boolean;
  readonly offerEncodeSource: RunnerDispatchOfferEncodeSource;
  readonly offerEncodeWaitMs: number;
  readonly early: boolean;
  readonly candidateRefreshed: boolean;
}

function dispatchPreparationDimensions(
  timing: RunnerDispatchPreparationTiming | undefined,
  startedAt: number,
) {
  if (!timing) {
    return {};
  }
  return {
    first_candidate_lead_ms: startedAt - timing.candidateReadyAt,
    first_candidate_read_ms:
      timing.candidateReadyAt - timing.candidateStartedAt,
    execution_context_lead_ms: startedAt - timing.contextReadyAt,
    execution_context_prepare_ms:
      timing.contextReadyAt - timing.contextStartedAt,
    first_owner_write_ms: timing.ownerWriteMs,
    first_owner_folded: timing.ownerFolded,
    first_offer_encode_source: timing.offerEncodeSource,
    first_offer_encode_wait_ms: timing.offerEncodeWaitMs,
    early_runner_preparation: timing.early,
    early_runner_candidate_refreshed: timing.candidateRefreshed,
  };
}

interface RunnerDispatchPost {
  readonly target: DirectRunCandidate;
  readonly homeWaitUntil: number | undefined;
  readonly runId: string;
  readonly body: string | Uint8Array<ArrayBuffer>;
  readonly bodyBytes: number;
  readonly gzipEncodeMs: number | undefined;
  readonly serviceToken: string;
  readonly timeoutMs: number;
  readonly firstRankedTarget: boolean;
  readonly preparationTiming: RunnerDispatchPreparationTiming | undefined;
  readonly resolveFirstPostHandoff: (() => void) | undefined;
}

function dispatchPreferenceDimensions({
  target: { reuse },
  homeWaitUntil,
}: RunnerDispatchPost) {
  const preference = reuse.kind === "preference" ? reuse : undefined;
  return {
    runner_preference_decision_kind: reuse.kind,
    runner_preference_no_preference_reason:
      reuse.kind === "noPreference" ? reuse.reason : undefined,
    runner_preference_tier: preference?.tier,
    runner_preference_home_evidence:
      preference?.tier === "predecessorHome"
        ? preference.home.evidence
        : undefined,
    runner_preference_home_hint_sent: homeWaitUntil !== undefined,
    runner_preference_home_wait_until: homeWaitUntil,
  };
}

/** A failed response is never made into evidence against an earlier attempt. */
export async function postRunnerDispatch(
  args: RunnerDispatchPost,
  signal: AbortSignal,
): Promise<DispatchObservation> {
  signal.throwIfAborted();
  const { target, runId, body, bodyBytes, serviceToken, timeoutMs } = args;
  const encoding = typeof body === "string" ? "identity" : "gzip";
  // Keep retries byte-identical for Runner custody while correlating each HTTP attempt.
  const attemptId = randomUUID();
  let responseHeadersMs: number | undefined;
  let httpStatus: number | undefined;
  let observation: DispatchObservation | undefined;
  const startedAt = monotonicNow();
  const url = `https://${target.hostname}/runners/${target.runnerId}/control/runs/${runId}/dispatch`;
  return await (async () => {
    const deadline = AbortSignal.any([
      signal,
      AbortSignal.timeout(Math.max(1, Math.ceil(timeoutMs))),
    ]);
    const fetched = await settleIncludingAbort(() => {
      const response = fetch(url, {
        ...dispatchRequestOptions(serviceToken, encoding, attemptId),
        body,
        signal: deadline,
      });
      args.resolveFirstPostHandoff?.();
      return response;
    });
    if (fetched.ok) {
      httpStatus = fetched.value.status;
      responseHeadersMs = monotonicNow() - startedAt;
    }
    signal.throwIfAborted();
    if (fetched.ok) {
      observation = await observeRunnerDispatch(
        fetched.value,
        target,
        runId,
        signal,
      );
    } else {
      observation = definitelyNotConnected(fetched.error)
        ? "not-delivered"
        : "unknown";
    }
    return observation;
  })().finally(() => {
    const attemptElapsedMs = monotonicNow() - startedAt;
    // Telemetry is optional even after the Runner has taken custody.
    safeSync(() => {
      recordSandboxOperation({
        sandboxType: "runner",
        actionType: "api_dispatch_runner_post",
        runId,
        durationMs: attemptElapsedMs,
        success: observation === "accepted",
        dimensions: {
          dispatch_attempt_id: attemptId,
          runner_id: target.runnerId,
          heartbeat_generation: target.heartbeatGeneration,
          api_version: getBuildVersion(),
          api_commit_sha:
            normalizeBuildCommitSha(env("GIT_COMMIT_SHA")) ?? undefined,
          body_bytes: bodyBytes,
          body_wire_bytes:
            typeof body === "string" ? bodyBytes : body.byteLength,
          body_encoding: encoding,
          api_body_gzip_encode_ms: args.gzipEncodeMs,
          first_ranked_target: args.firstRankedTarget,
          ...dispatchPreferenceDimensions(args),
          ...dispatchPreparationDimensions(args.preparationTiming, startedAt),
          response_headers_ms: responseHeadersMs,
          http_status: httpStatus,
          dispatch_outcome:
            observation ?? (signal.aborted ? "aborted" : "error"),
        },
      });
    });
  });
}

async function observeRunnerDispatch(
  response: Response,
  target: DirectRunTarget,
  runId: string,
  signal: AbortSignal,
): Promise<DispatchObservation> {
  if ([400, 401, 403, 404, 405, 408, 413, 415].includes(response.status)) {
    await response.body?.cancel();
    return "not-delivered";
  }
  if (response.status !== 200 && response.status !== 429) {
    await response.body?.cancel();
    return "unknown";
  }
  const received = await settleIncludingAbort<unknown>(response.json());
  signal.throwIfAborted();
  if (!received.ok) {
    return "unknown";
  }
  const parsed = runnerDispatchResponseSchema.safeParse(received.value);
  if (
    !parsed.success ||
    parsed.data.runnerId !== target.runnerId ||
    parsed.data.heartbeatGeneration !== target.heartbeatGeneration ||
    parsed.data.runId !== runId
  ) {
    return "unknown";
  }
  if (response.status === 429) {
    return parsed.data.disposition === "busy" ||
      parsed.data.disposition === "homeBusy"
      ? parsed.data.disposition
      : "unknown";
  }
  return parsed.data.disposition === "accepted" ||
    parsed.data.disposition === "rejected"
    ? parsed.data.disposition
    : "unknown";
}
