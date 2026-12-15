import { AsyncLocalStorage } from "node:async_hooks";
import { randomUUID } from "node:crypto";
import { channel } from "node:diagnostics_channel";
import { promisify } from "node:util";
import { gzip } from "node:zlib";
import { runnerDispatchResponseSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  OFFICIAL_RUNNER_TOKEN_PREFIX,
  runnerVersionSchema,
} from "@okouai/api-contracts/contracts/runner-primitives";
import { number, object } from "zod";
import { getBuildVersion, normalizeBuildCommitSha } from "../../lib/build-info";
import { env } from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { singleton } from "../../lib/singleton";
import { monotonicNow } from "../../lib/time";
import { safeJsonParse, safeSync, settleIncludingAbort } from "../utils";
import type { DirectRunTarget } from "../services/direct-run-ownership.service";
import type { DirectRunCandidate } from "../services/runner-reuse-preference";
import { recordSandboxOperation } from "./sandbox-op-log";
import {
  currentRunnerDispatchTransport,
  runnerDispatchHeaderTimings,
  runnerDispatchPath,
  runnerDispatchWarmSocketOutcomes,
  type RunnerDispatchEncoding,
  type RunnerDispatchTiming,
  type RunnerDispatchTransport,
  type RunnerDispatchWarmOrigin,
  type TakenRunnerDispatch,
} from "./runner-dispatch-transport";

type DispatchObservation =
  "accepted" | "rejected" | "busy" | "unknown" | "not-delivered";

const dispatchTimingHeader = "x-okou-runner-dispatch-timing";
const gzipMinBodyBytes = 160 * 1024;
// Fit typical compressed dispatches in one output chunk to avoid worker resubmissions.
const gzipOutputChunkBytes = 128 * 1024;
const gzipAsync = promisify(gzip);
const dispatchProcessId = singleton(() => {
  return randomUUID();
});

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
const runnerElapsedMs = number().nonnegative().optional();
const runnerDispatchTimingSchema = object({
  runnerVersion: runnerVersionSchema,
  bodyReadMs: runnerElapsedMs,
  bodyFirstFrameMs: runnerElapsedMs,
  bodyFirstToLastFrameMs: runnerElapsedMs,
  bodyGzipDecodeMs: runnerElapsedMs,
  envelopeParseMs: runnerElapsedMs,
  contextDecodeMs: runnerElapsedMs,
  acceptanceMs: runnerElapsedMs,
});

interface DispatchTransportObservation extends RunnerDispatchTiming {
  readonly origin: string;
  readonly path: string;
  readonly warmCandidate: RunnerDispatchWarmOrigin | undefined;
}

function diagnosticRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object";
}

const dispatchTransport = singleton(() => {
  const scope = new AsyncLocalStorage<DispatchTransportObservation>();
  const requests = new WeakMap<object, DispatchTransportObservation>();
  const sockets = new WeakMap<object, "first_use" | "reused">();

  channel("undici:request:create").subscribe((event) => {
    const active = scope.getStore();
    if (!active || !diagnosticRecord(event)) {
      return;
    }
    const { request } = event;
    if (
      diagnosticRecord(request) &&
      request.method === "POST" &&
      request.origin === active.origin &&
      request.path === active.path
    ) {
      requests.set(request, active);
    }
  });
  channel("undici:client:connected").subscribe((event) => {
    if (diagnosticRecord(event) && diagnosticRecord(event.socket)) {
      sockets.set(event.socket, "first_use");
    }
  });
  channel("undici:client:sendHeaders").subscribe((event) => {
    if (!diagnosticRecord(event) || !diagnosticRecord(event.socket)) {
      return;
    }
    const connection = sockets.get(event.socket);
    if (connection !== "reused") {
      sockets.set(event.socket, "reused");
    }
    const active = diagnosticRecord(event.request)
      ? requests.get(event.request)
      : undefined;
    if (active && ++active.sendCount === 1) {
      active.connection = connection;
      active.sentHeadersAt = monotonicNow();
      if (connection === "first_use") {
        active.warmOriginOutcome = runnerDispatchWarmSocketOutcomes
          .peek()
          ?.get(event.socket);
        const candidate = active.warmCandidate;
        if (active.warmOriginOutcome === "miss_no_entry" && candidate) {
          active.warmCandidateState =
            candidate.origin === active.origin
              ? candidate.state
              : "origin_mismatch";
        }
      }
    }
  });

  return scope;
});

function readRunnerDispatchTiming(response: Response | undefined) {
  const header = response?.headers.get(dispatchTimingHeader);
  if (!header || header.length > 512) {
    return undefined;
  }
  const parsed = runnerDispatchTimingSchema.safeParse(safeJsonParse(header));
  return parsed.success ? parsed.data : undefined;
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
) {
  return {
    method: "POST",
    redirect: "error" as const,
    cache: "no-store" as const,
    headers: {
      authorization: `Bearer ${serviceToken}`,
      "content-type": "application/json",
      ...(encoding === "gzip" ? { "content-encoding": "gzip" } : {}),
    },
  };
}

export function warmRunnerDispatchOrigin(
  hostname: string,
): RunnerDispatchWarmOrigin | undefined {
  const warmOrigin = currentRunnerDispatchTransport()?.warmOrigin;
  if (!warmOrigin) {
    return;
  }
  const warmed = safeSync(() => {
    return warmOrigin(`https://${hostname}`);
  });
  return "ok" in warmed ? warmed.ok : undefined;
}

export function reserveRunnerDispatch(
  target: DirectRunTarget,
  runId: string,
  signal: AbortSignal,
  encoding: RunnerDispatchEncoding = "identity",
  warmCandidate?: RunnerDispatchWarmOrigin,
): void {
  const transport = currentRunnerDispatchTransport();
  if (!transport) {
    return;
  }
  const origin = `https://${target.hostname}`;
  const path = runnerDispatchPath(target.runnerId, runId);
  const serviceToken = `${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`;
  transport.reserve(
    runId,
    origin + path,
    (body, connectionSignal) => {
      const timing: DispatchTransportObservation = {
        origin,
        path,
        warmCandidate,
        sendCount: 0,
        preconnectStartedAt: monotonicNow(),
      };
      const options: RequestInit = {
        ...dispatchRequestOptions(serviceToken, encoding),
        body,
        duplex: "half",
        signal: connectionSignal,
      };
      timing.poolAtStart = observeDispatchPool(transport, origin);
      return {
        response: dispatchTransport().run(timing, () => {
          return transport.request(origin + path, options);
        }),
        timing,
      };
    },
    signal,
    encoding,
  );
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
  readonly warmCandidate: RunnerDispatchWarmOrigin | undefined;
  readonly resolveFirstPostHandoff: (() => void) | undefined;
}

function observeDispatchPool(
  transport: RunnerDispatchTransport | undefined,
  origin: string,
) {
  const snapshot = safeSync(() => {
    return transport?.poolStats?.(origin);
  });
  return "ok" in snapshot ? snapshot.ok : undefined;
}

function dispatchPoolDimensions(
  transport: RunnerDispatchTransport | undefined,
  origin: string,
) {
  const stats = transport?.poolStats?.(origin);
  return (
    stats && {
      api_dispatch_pool: "retained_http1",
      api_dispatch_pool_connected: stats.connected,
      api_dispatch_pool_pending: stats.pending,
    }
  );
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

function dispatchSocketDimensions(timing: RunnerDispatchTiming) {
  if (timing.sendCount !== 1) {
    return { api_socket_use: "unknown" };
  }
  return {
    api_socket_use: timing.connection ?? "unknown",
    ...(timing.warmOriginOutcome !== undefined && {
      api_warm_origin_outcome: timing.warmOriginOutcome,
      api_warm_candidate_state: timing.warmCandidateState,
    }),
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
  let response: Response | undefined;
  let responseHeadersMs: number | undefined;
  let observation: DispatchObservation | undefined;
  const startedAt = monotonicNow();
  const origin = `https://${target.hostname}`;
  const path = runnerDispatchPath(target.runnerId, runId);
  let reserved: TakenRunnerDispatch | undefined;
  const transport: DispatchTransportObservation = {
    origin,
    path,
    warmCandidate: args.warmCandidate,
    sendCount: 0,
  };
  const requestTransport = currentRunnerDispatchTransport();
  return await (async () => {
    const deadline = AbortSignal.any([
      signal,
      AbortSignal.timeout(Math.max(1, Math.ceil(timeoutMs))),
    ]);
    const url = origin + path;
    reserved = requestTransport?.take(url, body, deadline, encoding);
    const dispatch = () => {
      const request = requestTransport?.request ?? fetch;
      transport.poolAtStart = observeDispatchPool(requestTransport, origin);
      return request(url, {
        ...dispatchRequestOptions(serviceToken, encoding),
        body,
        signal: deadline,
      });
    };
    const fetched = await settleIncludingAbort(() => {
      const response =
        reserved?.response ??
        (currentRequestRuntime()
          ? dispatch()
          : dispatchTransport().run(transport, dispatch));
      args.resolveFirstPostHandoff?.();
      return response;
    });
    if (fetched.ok) {
      response = fetched.value;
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
    reserved?.clearDeadline();
    const timing = reserved?.timing ?? transport;
    const attemptElapsedMs = monotonicNow() - startedAt;
    // Telemetry is optional even after the Runner has taken custody.
    safeSync(() => {
      const timings = readRunnerDispatchTiming(response);
      const poolAtStart = timing.poolAtStart;
      recordSandboxOperation({
        sandboxType: "runner",
        actionType: "api_dispatch_runner_post",
        runId,
        durationMs: attemptElapsedMs,
        success: observation === "accepted",
        dimensions: {
          dispatch_attempt_id: randomUUID(),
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
          ...dispatchSocketDimensions(timing),
          ...runnerDispatchHeaderTimings(timing, startedAt),
          api_preconnect_used:
            reserved === undefined ? undefined : timing.sendCount === 1,
          ...dispatchPoolDimensions(requestTransport, origin),
          ...(poolAtStart && {
            api_dispatch_process_id: dispatchProcessId(),
            runner_hostname: target.hostname,
            api_dispatch_pool_connected_at_start: poolAtStart.connected,
            api_dispatch_pool_free_at_start: poolAtStart.free,
            api_dispatch_pool_pending_at_start: poolAtStart.pending,
          }),
          response_headers_ms: responseHeadersMs,
          http_status: response?.status,
          dispatch_outcome:
            observation ?? (signal.aborted ? "aborted" : "error"),
          runner_version: timings?.runnerVersion,
          runner_body_read_ms: timings?.bodyReadMs,
          runner_body_first_frame_ms: timings?.bodyFirstFrameMs,
          runner_body_first_to_last_frame_ms: timings?.bodyFirstToLastFrameMs,
          runner_body_gzip_decode_ms: timings?.bodyGzipDecodeMs,
          runner_envelope_parse_ms: timings?.envelopeParseMs,
          runner_context_decode_ms: timings?.contextDecodeMs,
          runner_acceptance_ms:
            observation === "accepted" ? timings?.acceptanceMs : undefined,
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
    return parsed.data.disposition === "busy" ? "busy" : "unknown";
  }
  return parsed.data.disposition === "accepted" ||
    parsed.data.disposition === "rejected"
    ? parsed.data.disposition
    : "unknown";
}
