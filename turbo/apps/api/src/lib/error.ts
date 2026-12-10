import { requestValidationError } from "@okouai/api-contracts/contracts/request-validation-error";

function httpError<STATUS extends number, CODE extends string>(
  status: STATUS,
  code: CODE,
  message: string,
) {
  return Object.freeze({
    status,
    body: {
      error: {
        message,
        code,
      },
    },
  });
}

export function artifactVisibilityUnavailable() {
  return httpError(
    403,
    "FORBIDDEN",
    "Private artifact creation is unavailable for this request",
  );
}

export function workspaceMemberLimitReached(limit: number | null) {
  return httpError(
    403,
    "INVITATION_LIMIT_REACHED",
    limit === null
      ? "This workspace has reached its member limit. Pending invitations also take up places."
      : `This free workspace has room for ${limit} people, including the owner. Revoke a pending invitation or remove a member to make room.`,
  );
}

export function chatThreadNotFound() {
  return httpError(404, "CHAT_THREAD_NOT_FOUND", "Chat thread not found");
}

export function notFound(message: string) {
  return httpError(404, "NOT_FOUND", message);
}

/**
 * Generic denial for a resource the caller may not write right now. It names no
 * subject, owner or reason, so it cannot be read back as a statement about
 * another account.
 */
export function resourceUnavailable(message: string) {
  return httpError(403, "FORBIDDEN", message);
}

export function conflict(message: string) {
  return httpError(409, "CONFLICT", message);
}

export const AUTONOMY_BUDGET_EXHAUSTED_MESSAGE =
  "Maximum autonomous delegation depth reached. Send a new human message or confirm a permission request to continue.";

export function autonomyBudgetExhausted() {
  return httpError(
    409,
    "AUTONOMY_BUDGET_EXHAUSTED",
    AUTONOMY_BUDGET_EXHAUSTED_MESSAGE,
  );
}

export function runNotCancellable(message: string) {
  return httpError(400, "RUN_NOT_CANCELLABLE", message);
}

export function providerUnavailable(message: string) {
  return httpError(503, "PROVIDER_UNAVAILABLE", message);
}

export function notConfigured(message: string) {
  return httpError(503, "NOT_CONFIGURED", message);
}

export function eventDeliveryUnavailable(message: string) {
  return httpError(503, "EVENT_DELIVERY_UNAVAILABLE", message);
}

export function desktopUpdateUnavailable(message: string) {
  return httpError(503, "DESKTOP_UPDATE_UNAVAILABLE", message);
}

export function insufficientCredits(
  message = "Insufficient credits. Add credits or connect a personal Codex or Claude subscription to continue.",
) {
  return httpError(402, "INSUFFICIENT_CREDITS", message);
}

export function paidPlanRequired(
  modelName = "Claude Sonnet 5.5",
  guidance?: string,
) {
  return httpError(
    402,
    "PRO_REQUIRED",
    guidance
      ? `${modelName} requires a paid plan. ${guidance}`
      : `${modelName} requires a paid plan.`,
  );
}

export function teamRequired(message: string) {
  return httpError(402, "TEAM_REQUIRED", message);
}

export function badRequestMessage(message: string) {
  return httpError(400, "BAD_REQUEST", message);
}

interface ZodLikeIssue {
  readonly path: readonly PropertyKey[];
  readonly message: string;
}

export function badRequest(issue: ZodLikeIssue) {
  return Object.freeze({
    status: 400 as const,
    body: requestValidationError(issue),
  });
}

type HttpResponseLike<S extends number> = {
  readonly status: S;
  readonly body: unknown;
};

function isHttpResponse<S extends number>(
  value: unknown,
  status: S,
): value is HttpResponseLike<S> {
  return (
    typeof value === "object" &&
    value !== null &&
    "status" in value &&
    (value as { status: unknown }).status === status
  );
}

export function isBadRequestResponse(
  value: unknown,
): value is HttpResponseLike<400> {
  return isHttpResponse(value, 400);
}

export function isNotFoundResponse(
  value: unknown,
): value is HttpResponseLike<404> {
  return isHttpResponse(value, 404);
}
