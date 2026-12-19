import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { Axiom } from "@axiomhq/js";
import { serializeError } from "@okouai/core/log-utils";
import { decodeHTML } from "entities";

import { createAxiomFetch } from "../../lib/axiom-fetch";
import { env, optionalEnv } from "../../lib/env";
import { logger, writeNativeTelemetry } from "../../lib/log";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { singleton } from "../../lib/singleton";
import { now } from "../../lib/time";
import { waitUntil } from "../context/wait-until";
import {
  awaitWithSignal,
  safeJsonParse,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

const AXIOM_API_ORIGIN = "https://api.axiom.co";
const AXIOM_INGEST_FAILURE_DETAIL_LIMIT = 3;
const AXIOM_INGEST_FAILURE_ERROR_MAX_LENGTH = 512;
const AXIOM_ERROR_BODY_MAX_BYTES = 4096;

const L = logger("api:axiom");

function logClientError(error: Error, dataset?: string): void {
  L.error("Axiom client operation failed", {
    client: "telemetry",
    ...(dataset === undefined ? {} : { dataset }),
    failureKind: error.name === "TimeoutError" ? "timeout" : "transport_error",
    api_commit_sha: env("GIT_COMMIT_SHA"),
    error: serializeError(error),
  });
}

const axiomIngestClients = singleton(() => {
  return new Map<string, Axiom>();
});

export function getDatasetName(base: string): string {
  return `vm0-${base}-${env("AXIOM_DATASET_SUFFIX")}`;
}

function axiomIngestClientForDataset(dataset: string): Axiom | null {
  const token = optionalEnv("AXIOM_TOKEN_TELEMETRY");
  if (!token) {
    return null;
  }

  const clients = axiomIngestClients();
  const existing = clients.get(dataset);
  if (existing) {
    return existing;
  }

  const client = new Axiom({
    token,
    fetch: createAxiomFetch(),
    onError: (error) => {
      logClientError(error, dataset);
    },
  });
  clients.set(dataset, client);
  return client;
}

export function ingestToAxiom(
  dataset: string,
  events: readonly Record<string, unknown>[],
): boolean {
  const runtime = currentRequestRuntime();
  if (runtime) {
    if (dataset === getDatasetName("run-context")) {
      // Snapshots contain prompts and belong only in their private store.
      // A Worker cannot share an SDK batch or an in-flight flush across requests.
      waitUntil(writePrivateSnapshots(dataset, events, runtime.signal));
      return true;
    }
    if (
      dataset !== getDatasetName("web-logs") &&
      dataset !== getDatasetName("request-log")
    ) {
      throw new Error("Worker telemetry requires an explicit destination");
    }
    for (const event of events) {
      writeNativeTelemetry(dataset, event);
    }
    return true;
  }
  const client = axiomIngestClientForDataset(dataset);
  if (!client) {
    return false;
  }
  client.ingest(dataset, [...events]);
  return true;
}

interface AxiomIngestFailure {
  readonly timestamp: string;
  readonly error: string;
}

interface AxiomIngestStatus {
  readonly ingested: number;
  readonly failed: number;
  readonly failures?: readonly AxiomIngestFailure[];
  readonly processedBytes: number;
  readonly blocksCreated?: number;
  readonly walLength?: number;
}

type DirectAxiomIngestResult =
  { readonly configured: false } | { readonly configured: true };

interface AxiomHttpErrorResponse {
  readonly upstreamRequestId?: string;
  readonly responseContentType?: string;
  readonly responseBodySummary?: string;
  readonly responseBodyTruncated?: boolean;
}

interface AxiomHttpIngestErrorOptions extends AxiomHttpErrorResponse {
  readonly reason: "http_status";
  readonly dataset: string;
  readonly status: number;
  readonly retryAfterMs?: number;
  readonly eventCount: number;
  readonly requestBytes: number;
  readonly elapsedMs: number;
}

type DirectAxiomIngestErrorOptions =
  | AxiomHttpIngestErrorOptions
  | {
      readonly reason: "invalid_response";
      readonly dataset: string;
    }
  | {
      readonly reason: "partial_ingest";
      readonly dataset: string;
      readonly expected: number;
      readonly ingested: number;
      readonly failed: number;
      readonly failureDetailsReturned: number;
      readonly failureDetails: readonly AxiomIngestFailure[];
      readonly failureDetailsOmitted: number;
    }
  | {
      readonly reason: "transport_error";
      readonly dataset: string;
      readonly eventCount: number;
      readonly requestBytes: number;
      readonly elapsedMs: number;
      readonly cause: unknown;
    };

export class DirectAxiomIngestError extends Error {
  readonly reason:
    "http_status" | "invalid_response" | "partial_ingest" | "transport_error";
  readonly dataset: string;
  readonly status?: number;
  readonly retryAfterMs?: number;
  readonly expected?: number;
  readonly ingested?: number;
  readonly failed?: number;
  readonly failureDetailsReturned?: number;
  readonly failureDetails?: readonly AxiomIngestFailure[];
  readonly failureDetailsOmitted?: number;
  readonly eventCount?: number;
  readonly requestBytes?: number;
  readonly elapsedMs?: number;
  readonly upstreamRequestId?: string;
  readonly responseContentType?: string;
  readonly responseBodySummary?: string;
  readonly responseBodyTruncated?: boolean;

  constructor(message: string, options: DirectAxiomIngestErrorOptions) {
    super(
      message,
      options.reason === "transport_error"
        ? { cause: options.cause }
        : undefined,
    );
    this.name = "DirectAxiomIngestError";
    this.reason = options.reason;
    this.dataset = options.dataset;
    if (options.reason === "http_status") {
      this.status = options.status;
      this.retryAfterMs = options.retryAfterMs;
      this.upstreamRequestId = options.upstreamRequestId;
      this.responseContentType = options.responseContentType;
      this.responseBodySummary = options.responseBodySummary;
      this.responseBodyTruncated = options.responseBodyTruncated;
    }
    if (options.reason === "partial_ingest") {
      this.expected = options.expected;
      this.ingested = options.ingested;
      this.failed = options.failed;
      this.failureDetailsReturned = options.failureDetailsReturned;
      this.failureDetails = options.failureDetails;
      this.failureDetailsOmitted = options.failureDetailsOmitted;
    }
    if (
      options.reason === "http_status" ||
      options.reason === "transport_error"
    ) {
      this.eventCount = options.eventCount;
      this.requestBytes = options.requestBytes;
      this.elapsedMs = options.elapsedMs;
    }
  }
}

function isNonNegativeInteger(value: unknown): value is number {
  return Number.isInteger(value) && typeof value === "number" && value >= 0;
}

function isAxiomIngestFailure(value: unknown): value is AxiomIngestFailure {
  return (
    isRecord(value) &&
    typeof value.timestamp === "string" &&
    typeof value.error === "string"
  );
}

function isAxiomIngestStatus(value: unknown): value is AxiomIngestStatus {
  if (!isRecord(value)) {
    return false;
  }
  return (
    isNonNegativeInteger(value.ingested) &&
    isNonNegativeInteger(value.failed) &&
    isNonNegativeInteger(value.processedBytes) &&
    (value.blocksCreated === undefined ||
      isNonNegativeInteger(value.blocksCreated)) &&
    (value.walLength === undefined || isNonNegativeInteger(value.walLength)) &&
    (value.failures === undefined ||
      (Array.isArray(value.failures) &&
        value.failures.every(isAxiomIngestFailure)))
  );
}

function boundedAxiomIngestFailureError(error: string): string {
  const normalized = error.replace(/\s+/g, " ").trim();
  if (normalized.length <= AXIOM_INGEST_FAILURE_ERROR_MAX_LENGTH) {
    return normalized;
  }
  return `${normalized.slice(0, AXIOM_INGEST_FAILURE_ERROR_MAX_LENGTH - 3)}...`;
}

function axiomIngestUrl(dataset: string): string {
  return new URL(
    `/v1/datasets/${encodeURIComponent(dataset)}/ingest`,
    AXIOM_API_ORIGIN,
  ).toString();
}

interface PreparedAxiomIngest {
  readonly dataset: string;
  readonly token: string;
  readonly body: string;
  readonly eventCount: number;
  readonly requestBytes: number;
}

function prepareAxiomIngest(
  dataset: string,
  events: readonly Record<string, unknown>[],
): PreparedAxiomIngest | null {
  const token = optionalEnv("AXIOM_TOKEN_TELEMETRY");
  if (!token) {
    return null;
  }
  const body = JSON.stringify(events);
  return {
    dataset,
    token,
    body,
    eventCount: events.length,
    requestBytes: Buffer.byteLength(body, "utf8"),
  };
}

function axiomRetryAfterMs(value: string | null): number | undefined {
  if (!value?.trim()) {
    return undefined;
  }
  const text = value.trim();
  const milliseconds = /^\d+(?:\.\d+)?$/u.test(text)
    ? Number(text) * 1000
    : Date.parse(text) - now();
  return Number.isFinite(milliseconds) && milliseconds >= 0
    ? milliseconds
    : undefined;
}

function sanitizedAxiomErrorDetail(
  value: string,
  request: PreparedAxiomIngest,
): string {
  // Remove raw and HTML-escaped request echoes before normalizing their text.
  const decoded = decodeHTML(
    value.replaceAll(request.body, "[redacted telemetry payload]"),
  ).replaceAll(request.body, "[redacted telemetry payload]");
  const normalized = Array.from(
    decoded.replace(/<[^>]*>/gu, " "),
    (character) => {
      const code = character.charCodeAt(0);
      return code <= 31 || code === 127 ? " " : character;
    },
  ).join("");
  const redacted = normalized
    .replaceAll(request.token, "[redacted]")
    .replace(/\b(?:Bearer|Basic)\s+[^\s,;"'<>]+/giu, "[redacted authorization]")
    .replace(
      /\b(api[_ -]?key|access[_ -]?token|refresh[_ -]?token|client[_ -]?secret|authorization|password|secret|token)\b["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s,;<>]+)/giu,
      "$1=[redacted]",
    )
    .replace(/\bhttps?:\/\/[^\s<>"]+/giu, "[url]")
    .replace(/\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b/giu, "[email]");
  return boundedAxiomIngestFailureError(redacted);
}

function axiomErrorResponseMessage(text: string): string | undefined {
  const payload = safeJsonParse(text);
  if (typeof payload === "string") {
    return payload;
  }
  if (isRecord(payload)) {
    if (typeof payload.message === "string") {
      return payload.message;
    }
    if (typeof payload.error === "string") {
      return payload.error;
    }
    if (isRecord(payload.error) && typeof payload.error.message === "string") {
      return payload.error.message;
    }
    return undefined;
  }
  // Proxies can return text/HTML. Do not dump malformed JSON or echoed objects.
  const firstCharacter = text.trimStart()[0];
  return payload === undefined &&
    firstCharacter !== "[" &&
    firstCharacter !== "{"
    ? text
    : undefined;
}

async function axiomErrorResponseBody(
  response: Response,
  request: PreparedAxiomIngest,
  signal: AbortSignal,
): Promise<AxiomHttpErrorResponse> {
  if (!response.body) {
    return {};
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let bytesRead = 0;
  // The HTTP status is already known. Optional diagnostics must not replace it.
  const read = async (): Promise<AxiomHttpErrorResponse> => {
    while (true) {
      const { done, value } = await awaitWithSignal(reader.read(), signal);
      if (done) {
        break;
      }
      bytesRead += value.byteLength;
      if (bytesRead > AXIOM_ERROR_BODY_MAX_BYTES) {
        return { responseBodyTruncated: true };
      }
      chunks.push(value);
    }
    const message = axiomErrorResponseMessage(
      Buffer.concat(chunks).toString("utf8"),
    );
    return {
      responseBodySummary:
        message === undefined
          ? undefined
          : sanitizedAxiomErrorDetail(message, request),
    };
  };
  const result = await settleIncludingAbort(read()).finally(() => {
    startUntrackedBestEffortCleanup(reader.cancel());
    reader.releaseLock();
  });
  return result.ok ? result.value : {};
}

async function axiomHttpErrorDetails(
  response: Response,
  request: PreparedAxiomIngest,
  startedAt: number,
  signal: AbortSignal,
): Promise<AxiomHttpIngestErrorOptions> {
  const details = await axiomErrorResponseBody(response, request, signal);
  const requestId =
    response.headers.get("x-axiom-request-id") ??
    response.headers.get("x-request-id");
  const contentType = response.headers.get("content-type");
  return {
    reason: "http_status",
    dataset: request.dataset,
    status: response.status,
    retryAfterMs: axiomRetryAfterMs(response.headers.get("Retry-After")),
    eventCount: request.eventCount,
    requestBytes: request.requestBytes,
    elapsedMs: Math.max(0, now() - startedAt),
    upstreamRequestId: requestId
      ? sanitizedAxiomErrorDetail(requestId, request).slice(0, 128)
      : undefined,
    responseContentType: contentType
      ? sanitizedAxiomErrorDetail(contentType, request).slice(0, 128)
      : undefined,
    ...details,
  };
}

async function ingestAxiomRequest(
  request: PreparedAxiomIngest,
  signal: AbortSignal,
): Promise<void> {
  signal.throwIfAborted();
  const { dataset, token, body, eventCount, requestBytes } = request;
  const startedAt = now();
  const transportError = (error: unknown): DirectAxiomIngestError => {
    if (signal.aborted) {
      throw error;
    }
    return new DirectAxiomIngestError("Axiom ingest transport failed", {
      reason: "transport_error",
      dataset,
      eventCount,
      requestBytes,
      elapsedMs: Math.max(0, now() - startedAt),
      cause: error,
    });
  };
  const fetchResult = await settleIncludingAbort(
    awaitWithSignal(
      accept(
        fetch(axiomIngestUrl(dataset), {
          method: "POST",
          headers: {
            accept: "application/json",
            authorization: `Bearer ${token}`,
            "content-type": "application/json",
          },
          body,
          signal,
        }),
        [200],
      ),
      signal,
    ),
  );
  if (!fetchResult.ok) {
    if (fetchResult.error instanceof HttpStatusError) {
      const response = fetchResult.error.response;
      const details = await axiomHttpErrorDetails(
        response,
        request,
        startedAt,
        signal,
      );
      signal.throwIfAborted();
      throw new DirectAxiomIngestError(
        `Axiom ingest failed with status ${response.status}`,
        details,
      );
    }
    throw transportError(fetchResult.error);
  }
  const response = fetchResult.value;

  const readResult = await settleIncludingAbort(
    awaitWithSignal(response.json(), signal),
  );
  if (!readResult.ok) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    if (signal.aborted || !(readResult.error instanceof SyntaxError)) {
      throw transportError(readResult.error);
    }
    throw new DirectAxiomIngestError("Axiom ingest returned invalid JSON", {
      reason: "invalid_response",
      dataset,
    });
  }
  signal.throwIfAborted();
  const payload: unknown = readResult.value;
  if (!isAxiomIngestStatus(payload)) {
    throw new DirectAxiomIngestError(
      "Axiom ingest returned an unexpected response shape",
      { reason: "invalid_response", dataset },
    );
  }
  if (
    payload.failed !== 0 ||
    (payload.failures?.length ?? 0) !== 0 ||
    payload.ingested !== eventCount
  ) {
    const returnedFailureDetails = payload.failures ?? [];
    const failureDetails = returnedFailureDetails
      .slice(0, AXIOM_INGEST_FAILURE_DETAIL_LIMIT)
      .map((failure) => {
        return {
          timestamp: failure.timestamp,
          error: boundedAxiomIngestFailureError(failure.error),
        };
      });
    throw new DirectAxiomIngestError(
      `Axiom ingest accepted ${payload.ingested} of ${eventCount} events with ${payload.failed} failed events and ${payload.failures?.length ?? 0} failure details`,
      {
        reason: "partial_ingest",
        dataset,
        expected: eventCount,
        ingested: payload.ingested,
        failed: payload.failed,
        failureDetailsReturned: returnedFailureDetails.length,
        failureDetails,
        failureDetailsOmitted:
          returnedFailureDetails.length - failureDetails.length,
      },
    );
  }
}

/** Send telemetry and verify the ingest receipt. */
export async function ingestAxiomDirect(
  dataset: string,
  events: readonly Record<string, unknown>[],
  signal: AbortSignal,
): Promise<DirectAxiomIngestResult> {
  signal.throwIfAborted();
  const request = prepareAxiomIngest(dataset, events);
  if (!request) {
    return { configured: false };
  }
  await ingestAxiomRequest(request, signal);
  return { configured: true };
}

async function writePrivateSnapshots(
  dataset: string,
  events: readonly Record<string, unknown>[],
  signal: AbortSignal,
): Promise<void> {
  const result = await settleIncludingAbort(
    ingestAxiomDirect(dataset, events, signal),
  );
  if (!result.ok || !result.value.configured) {
    // Never copy a private ingest response into a shared log.
    L.error("Run context delivery failed", {
      dataset,
      eventCount: events.length,
    });
  }
}

export async function flushAxiom(): Promise<void> {
  if (currentRequestRuntime() || !optionalEnv("AXIOM_TOKEN_TELEMETRY")) {
    return;
  }
  const flushes = Array.from(axiomIngestClients(), ([dataset, client]) => {
    return { dataset, promise: client.flush() };
  });
  const results = await Promise.allSettled(
    flushes.map(({ promise }) => {
      return promise;
    }),
  );
  for (const [index, result] of results.entries()) {
    if (result.status === "rejected") {
      L.error("Axiom client flush failed", {
        client: "telemetry",
        dataset: flushes[index]!.dataset,
        api_commit_sha: env("GIT_COMMIT_SHA"),
        error: serializeError(result.reason),
      });
    }
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
