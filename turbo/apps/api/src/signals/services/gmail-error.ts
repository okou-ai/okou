import {
  array,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
  unknown as zUnknown,
} from "zod";

import { parseRetryAfterSeconds } from "../../lib/retry-after";
import { now } from "../../lib/time";
import { readBoundedResponseText, safeJsonParse } from "../utils";

const gmailErrorDetailTypeSchema = zEnum([
  "type.googleapis.com/google.rpc.BadRequest",
  "type.googleapis.com/google.rpc.ErrorInfo",
  "type.googleapis.com/google.rpc.PreconditionFailure",
  "type.googleapis.com/google.rpc.QuotaFailure",
]);
const gmailErrorDetailSchema = object({
  "@type": zUnknown().optional(),
  domain: string().optional(),
  reason: string().optional(),
  location: string().optional(),
  locationType: string().optional(),
});
const gmailErrorResponseSchema = object({
  error: object({
    code: number().optional(),
    status: string().optional(),
    errors: array(gmailErrorDetailSchema).optional(),
    details: array(gmailErrorDetailSchema).optional(),
  }),
});
type GmailError = zInfer<typeof gmailErrorResponseSchema>["error"];
const gmailReconnectResponseSchema = object({
  error: object({
    details: array(
      object({
        domain: string().optional(),
        reason: string().optional(),
      }),
    ).optional(),
  }),
});

const gmailReasonSchema = zEnum([
  "badRequest",
  "failedPrecondition",
  "invalid",
  "required",
  "authError",
  "forbidden",
  "insufficientPermissions",
  "dailyLimitExceeded",
  "domainPolicy",
  "rateLimitExceeded",
  "userRateLimitExceeded",
  "backendError",
  "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
]);

const gmailErrorStatusSchema = zEnum([
  "INVALID_ARGUMENT",
  "FAILED_PRECONDITION",
  "NOT_FOUND",
  "UNAUTHENTICATED",
  "PERMISSION_DENIED",
  "RESOURCE_EXHAUSTED",
  "INTERNAL",
  "UNAVAILABLE",
]);

export class GmailAuthorizationError extends Error {
  constructor() {
    super("Gmail authorization is no longer valid");
    this.name = "GmailAuthorizationError";
  }
}

export class GmailRateLimitError extends Error {
  readonly retryAfterSeconds: number | undefined;

  constructor(retryAfterSeconds?: number) {
    super("Gmail rate-limited the mail operation");
    this.name = "GmailRateLimitError";
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

type GmailHistoryReadFailure =
  | { readonly kind: "stale_cursor" }
  | { readonly kind: "retryable_error" }
  | { readonly kind: "gmail_error"; readonly status: number };

export function classifyGmailHistoryReadError(
  status: number,
  body: string,
): GmailHistoryReadFailure {
  if (status === 404) {
    return { kind: "stale_cursor" };
  }
  if (
    status === 0 ||
    status === 408 ||
    status === 429 ||
    (status >= 500 && status < 600)
  ) {
    return { kind: "retryable_error" };
  }
  if (status === 403) {
    const parsed = gmailErrorResponseSchema.safeParse(safeJsonParse(body));
    if (
      parsed.success &&
      [
        ...(parsed.data.error.errors ?? []),
        ...(parsed.data.error.details ?? []),
      ].some((detail) => {
        return (
          detail.reason === "rateLimitExceeded" ||
          detail.reason === "userRateLimitExceeded"
        );
      })
    ) {
      return { kind: "retryable_error" };
    }
  }
  return { kind: "gmail_error", status };
}

async function readGmailErrorBody(
  response: Response,
  signal?: AbortSignal,
): Promise<unknown> {
  const body = await readBoundedResponseText(response, 16 * 1024, signal);
  if (body.kind === "too_large") {
    return null;
  }
  return safeJsonParse(body.text);
}

function parseGmailError(body: unknown): GmailError | null {
  const parsed = gmailErrorResponseSchema.safeParse(body);
  return parsed.success ? parsed.data.error : null;
}

function requiresReconnect(status: number, body: unknown): boolean {
  if (status === 401) {
    return true;
  }
  if (status !== 403) {
    return false;
  }
  const parsed = gmailReconnectResponseSchema.safeParse(body);
  return (
    parsed.success &&
    parsed.data.error.details?.some((detail) => {
      return (
        detail.domain === "googleapis.com" &&
        detail.reason === "ACCESS_TOKEN_SCOPE_INSUFFICIENT"
      );
    }) === true
  );
}

export async function gmailResponseRequiresReconnect(
  response: Response,
): Promise<boolean> {
  return requiresReconnect(
    response.status,
    response.status === 403 ? await readGmailErrorBody(response) : null,
  );
}

function isGmailRateLimit(status: number, error: GmailError | null): boolean {
  if (status === 429) {
    return true;
  }
  if (status !== 403 || !error) {
    return false;
  }
  return [...(error.errors ?? []), ...(error.details ?? [])].some((detail) => {
    return (
      detail.reason === "rateLimitExceeded" ||
      detail.reason === "userRateLimitExceeded"
    );
  });
}

function isDraftRejection(error: GmailError | null): boolean {
  return (
    error !== null &&
    (error.code === undefined || error.code === 400) &&
    (error.status === undefined || error.status === "INVALID_ARGUMENT") &&
    (error.details === undefined || error.details.length === 0) &&
    error.errors !== undefined &&
    error.errors.length > 0 &&
    error.errors.every((detail) => {
      return (
        detail.domain === "global" &&
        detail.reason === "badRequest" &&
        detail.location === undefined &&
        detail.locationType === undefined
      );
    })
  );
}

export interface GmailDraftRejection {
  readonly kind: "rejected";
  readonly message: string;
}

/**
 * Gmail failed a draft send in a way that a later attempt can succeed.
 * `failedPrecondition` declines the send before Gmail sends anything. After a
 * `backendError`, the email is unsent only if the draft still exists. `error`
 * is the provider failure to report while the outcome stays unknown.
 */
export interface GmailTransientSendFailure {
  readonly kind: "transient";
  readonly confirmedUnsent: boolean;
  readonly error: Error;
}

function hasGmailReason(error: GmailError | null, reason: string): boolean {
  return [...(error?.errors ?? []), ...(error?.details ?? [])].some(
    (detail) => {
      return detail.reason === reason;
    },
  );
}

function transientSendFailure(
  status: number,
  error: GmailError | null,
): GmailTransientSendFailure | null {
  const failedPrecondition =
    status === 400 &&
    (error?.status === "FAILED_PRECONDITION" ||
      hasGmailReason(error, "failedPrecondition"));
  const backendError =
    status >= 500 && status < 600 && hasGmailReason(error, "backendError");
  if (!failedPrecondition && !backendError) {
    return null;
  }
  return {
    kind: "transient",
    confirmedUnsent: failedPrecondition,
    error: gmailRequestError("Gmail rejected the draft send", status, error),
  };
}

export async function handleGmailDraftReadFailure(
  response: Response,
  signal: AbortSignal,
): Promise<never> {
  if (response.status === 401) {
    throw new GmailAuthorizationError();
  }
  if (response.status === 429) {
    throw new GmailRateLimitError(
      parseRetryAfterSeconds(response.headers.get("Retry-After"), now()),
    );
  }
  if (response.status === 403) {
    const body = await readGmailErrorBody(response, signal);
    if (requiresReconnect(response.status, body)) {
      throw new GmailAuthorizationError();
    }
    const error = parseGmailError(body);
    if (isGmailRateLimit(response.status, error)) {
      throw new GmailRateLimitError(
        parseRetryAfterSeconds(response.headers.get("Retry-After"), now()),
      );
    }
    throw new Error(`Failed to read Gmail draft (HTTP ${response.status})`);
  }
  if (response.status === 400) {
    const body = await readGmailErrorBody(response, signal);
    throw gmailRequestError(
      "Failed to read Gmail draft",
      response.status,
      parseGmailError(body),
    );
  }
  throw new Error(`Failed to read Gmail draft (HTTP ${response.status})`);
}

export async function handleGmailSendError(
  response: Response,
): Promise<GmailDraftRejection | GmailTransientSendFailure> {
  // A 401 or 429 is authoritative even if the error body is absent or unreadable.
  if (response.status === 401) {
    throw new GmailAuthorizationError();
  }
  if (response.status === 429) {
    throw new GmailRateLimitError(
      parseRetryAfterSeconds(response.headers.get("Retry-After"), now()),
    );
  }
  const body = await readGmailErrorBody(response);
  if (requiresReconnect(response.status, body)) {
    throw new GmailAuthorizationError();
  }
  const error = parseGmailError(body);
  if (isGmailRateLimit(response.status, error)) {
    throw new GmailRateLimitError(
      parseRetryAfterSeconds(response.headers.get("Retry-After"), now()),
    );
  }
  if (response.status === 400 && isDraftRejection(error)) {
    return {
      kind: "rejected",
      message:
        "Gmail rejected this draft. Open it in Gmail and check its recipients and content before trying again.",
    };
  }
  const transient = transientSendFailure(response.status, error);
  if (transient) {
    return transient;
  }

  throw gmailRequestError(
    "Gmail rejected the draft send",
    response.status,
    error,
  );
}

function gmailRequestError(
  summary: string,
  status: number,
  error: GmailError | null,
): Error {
  // Only allowlisted upstream values are safe to add to the request error log.
  const reasons = new Set(
    [...(error?.errors ?? []), ...(error?.details ?? [])].map((detail) => {
      if (!detail.reason) {
        return "missing";
      }
      const reason = gmailReasonSchema.safeParse(detail.reason);
      return reason.success ? reason.data : "unrecognized";
    }),
  );
  const providerReasons =
    reasons.size > 0 ? [...reasons] : [error ? "missing" : "unavailable"];
  const providerErrorCode = gmailErrorStatusSchema.safeParse(error?.status);
  const providerDetailTypes = [
    ...new Set(
      (error?.details ?? []).flatMap((detail) => {
        const type = gmailErrorDetailTypeSchema.safeParse(detail["@type"]);
        return type.success ? [type.data] : [];
      }),
    ),
  ];
  return Object.assign(
    new Error(
      `${summary} (HTTP ${status}; reason: ${providerReasons.join(", ")})`,
    ),
    {
      providerStatus: status,
      providerReasons,
      ...(providerErrorCode.success
        ? { providerErrorCode: providerErrorCode.data }
        : {}),
      ...(providerDetailTypes.length > 0 ? { providerDetailTypes } : {}),
    },
  );
}
