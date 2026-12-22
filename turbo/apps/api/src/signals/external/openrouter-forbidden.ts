import {
  array,
  literal,
  number,
  object,
  string,
  unknown as zUnknown,
} from "zod";
import {
  readBoundedResponseText,
  safeJsonParse,
  settleIncludingAbort,
} from "../utils";

const blockedStage = object({
  type: literal("guardrail"),
  data: object({ action: literal("blocked") }),
});
const envelope = object({
  error: zUnknown(),
  openrouter_metadata: object({
    attempt: number().int().nonnegative().nullish(),
    pipeline: array(zUnknown()).nullish(),
  }).nullish(),
});
const errorDetails = object({
  message: string().nullish(),
  metadata: object({
    error_type: string().nullish(),
    limit_source: string().nullish(),
  }).nullish(),
});

// Only return known categories. Even error metadata can contain user input.
function forbiddenReason(error: unknown) {
  const details = errorDetails.safeParse(error).data;
  const message = typeof error === "string" ? error : details?.message;
  if (message === "Access denied by security policy.") {
    return "security_policy";
  }
  if (
    message &&
    /^This model is not available in your region\.?$/i.test(message)
  ) {
    return "region_restricted";
  }
  switch (details?.metadata?.limit_source) {
    case "openrouter_workspace_budget":
    case "openrouter_guardrail_budget":
    case "openrouter_key_limit": {
      return "budget";
    }
  }
  const type = details?.metadata?.error_type;
  switch (type) {
    case "permission_denied":
    case "content_policy_violation":
    case "refusal": {
      return type;
    }
    default: {
      return "unknown";
    }
  }
}

export async function readForbiddenDiagnostics(
  response: Response,
  signal: AbortSignal,
) {
  const ray = response.headers.get("cf-ray");
  const cf = {
    ...(ray && /^[0-9a-f]{16}(?:-[A-Z]{3})?$/.test(ray) ? { cfRay: ray } : {}),
    cfChallenge: response.headers.get("cf-mitigated") === "challenge",
    cfGeneratedError:
      response.headers.has("cf-error-type") ||
      response.headers.has("cf-error-origin"),
  };
  // Keep an unreadable body from replacing the 403 or stalling an auxiliary request.
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(250)]);
  const body = await settleIncludingAbort(
    readBoundedResponseText(response, 16 * 1024, deadline),
  );
  if (!body.ok || body.value.kind !== "text") {
    return { ...cf, forbiddenReason: body.ok ? "too_large" : "read_failed" };
  }
  const parsed = envelope.safeParse(safeJsonParse(body.value.text)).data;
  const routing = parsed?.openrouter_metadata;
  const blocked = routing?.pipeline?.some((stage) => {
    return blockedStage.safeParse(stage).success;
  });
  return {
    ...cf,
    hasRouterMetadata: !!routing,
    ...(typeof routing?.attempt === "number"
      ? { routerAttempt: routing.attempt }
      : {}),
    forbiddenReason: blocked ? "guardrail" : forbiddenReason(parsed?.error),
  };
}
