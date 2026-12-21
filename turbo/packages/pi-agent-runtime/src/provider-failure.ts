import type { KnownRunFailureReason } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { isProviderBalanceErrorBody } from "@okouai/api-contracts/contracts/run-balance-errors";

const PROVIDER_FAILURE_CODES = new Map<string, KnownRunFailureReason>([
  ["invalid_api_key", "invalid_api_key"],
  ["authentication_error", "invalid_credentials"],
  ["context_length_exceeded", "context_window_exceeded"],
  ["context_window_exceeded", "context_window_exceeded"],
  ["prompt_too_long", "context_window_exceeded"],
  ["rate_limit_exceeded", "provider_rate_limited"],
  ["rate_limit_error", "provider_rate_limited"],
  ["overloaded_error", "provider_overloaded"],
  ["server_overloaded", "provider_overloaded"],
  ["server_error", "provider_server_error"],
  ["internal_server_error", "provider_server_error"],
  ["usage_limit_reached", "usage_limit"],
  ["usage_not_included", "usage_limit"],
  ["content_policy_violation", "safety_policy_refusal"],
  ["model_not_found", "unsupported_model"],
  ["unsupported_model", "unsupported_model"],
]);

const PROVIDER_FAILURE_MESSAGES = new Map<string, KnownRunFailureReason>([
  ["downloaded image content cannot exceed 30mb", "provider_image_too_large"],
  // Verification is unavailable, not an entitlement denial. Require the full
  // provider retry instruction at the failed-result boundary.
  [
    "unable to verify model access right now. please retry.",
    "provider_server_error",
  ],
  [
    "our servers are currently overloaded. please try again later.",
    "provider_overloaded",
  ],
  [
    "selected model is at capacity. please try a different model.",
    "provider_overloaded",
  ],
]);

/** A provider-owned error code, never a word extracted from ordinary output. */
function classifyProviderFailureCode(
  code: unknown,
): KnownRunFailureReason | undefined {
  return typeof code === "string"
    ? PROVIDER_FAILURE_CODES.get(code)
    : undefined;
}

/** Only call at a failed model request/result boundary, never on tool or answer text. */
export function classifyProviderFailure(
  message: string,
  httpStatus?: number,
): KnownRunFailureReason | undefined {
  const payload = providerErrorPayload(message);
  const reason = payload && providerErrorReason(payload);
  // Billing requires provider provenance: an observed response or a native API
  // error prefix. A bare JSON fragment in a terminal message is not sufficient.
  if (
    reason === "provider_insufficient_credits" &&
    !hasProviderErrorProvenance(message, httpStatus)
  )
    return undefined;
  if (
    reason &&
    reason !== "provider_server_error" &&
    reason !== "provider_overloaded"
  )
    return reason;

  const error = payload && (object(payload.error) ?? payload);
  const errorMessage = error?.message;
  // A streaming provider can report a status-like code after HTTP 200. Keep
  // semantic terminal evidence ahead of that code, as with an actual HTTP error.
  const providerStatus =
    typeof error?.code === "number" ? error.code : undefined;
  const normalized = (typeof errorMessage === "string" ? errorMessage : message)
    .trim()
    .toLowerCase()
    .replace(/^codex error: /u, "");
  const textReason = providerTextFailureReason(normalized);
  return textReason === "provider_queue_timeout"
    ? textReason
    : (reason ??
        textReason ??
        classifyProviderHttpFailure(providerStatus) ??
        classifyProviderHttpFailure(httpStatus));
}

function providerTextFailureReason(
  normalized: string,
): KnownRunFailureReason | undefined {
  if (
    normalized.replace(
      /^(?:error code )?(?:unknown|server_error|internal_server_error|overloaded_error|server_overloaded|timeout): /u,
      "",
    ) ===
    "we were unable to start processing your request within the 900-second timeout limit. please try again later."
  )
    return "provider_queue_timeout";
  // Responses SDKs prefix code-less stream failures with `unknown:`. Strip
  // only their generic request wrappers before matching an exact provider phrase.
  const semanticMessage = normalized.replace(
    /^(?:error code )?(?:unknown|invalid_request_error): /u,
    "",
  );
  const semanticReason = PROVIDER_FAILURE_MESSAGES.get(semanticMessage);
  if (semanticReason) return semanticReason;
  if (isRequestProcessingFailure(semanticMessage))
    return "provider_server_error";
  if (
    semanticMessage === "provider finish_reason: content_filter" ||
    semanticMessage.startsWith(
      "invalid prompt: your prompt was flagged as potentially violating our usage policy. please try again with a different prompt: ",
    ) ||
    semanticMessage.startsWith(
      "this content was flagged for possible biological risk. if this seems wrong, try rephrasing your request. we are continuously refining our work in detecting biological risk, and you can read more about our approach in our blog post: ",
    ) ||
    isDaybreakCyberSafetyRefusal(semanticMessage)
  )
    return "safety_policy_refusal";
  if (
    /^(?:you(?:'ve| have) hit your (?:chatgpt )?usage limit|you(?:'ve| have) hit your (?:session|weekly) limit)\b/u.test(
      normalized,
    )
  )
    return "usage_limit";
  if (normalized === "terminated" || isUndiciConnectionTermination(normalized))
    return "response_connection_lost";
  if (
    /^codex sse response (?:headers|body) timed out after \d+ms$/u.test(
      normalized,
    )
  ) {
    return "provider_stream_timeout";
  }
  if (
    /^(?:\d{3} )?invalid_api_key\b/u.test(normalized) ||
    normalized.startsWith("incorrect api key provided")
  ) {
    return "invalid_api_key";
  }
  if (
    normalized.startsWith(
      "codex ran out of room in the model's context window.",
    ) &&
    (normalized.includes("start a new thread") ||
      normalized.includes("start a new conversation")) &&
    normalized.includes("clear earlier history") &&
    normalized.includes("before retrying")
  ) {
    return "context_window_exceeded";
  }
  return undefined;
}

/**
 * undici rejects a response body its connection cut off as `terminated`, and
 * Pi's public adapters append the deepest cause and code, e.g.
 * `terminated: other side closed (UND_ERR_SOCKET)`. Match only that complete
 * rendering of a connection cause, never prose that starts with "terminated".
 */
function isUndiciConnectionTermination(message: string): boolean {
  const prefix = "terminated: ";
  if (!message.startsWith(prefix)) return false;
  const detail = message.slice(prefix.length);
  return ["und_err_socket", "und_err_res_content_length_mismatch"].some(
    (code) => {
      const suffix = ` (${code})`;
      return detail.length > suffix.length && detail.endsWith(suffix);
    },
  );
}

function isRequestProcessingFailure(message: string): boolean {
  // Require the provider's complete retry/support instruction, not generic error prose.
  const prefix =
    "an error occurred while processing your request. " +
    "you can retry your request, or contact us through our help center at help.openai.com if the error persists.";
  if (message === prefix) return true;
  const requestPrefix = `${prefix} please include the request id `;
  const suffix = " in your message.";
  if (!message.startsWith(requestPrefix) || !message.endsWith(suffix))
    return false;
  const requestId = message.slice(requestPrefix.length, -suffix.length);
  return requestId.length > 0 && !/\p{White_Space}/u.test(requestId);
}

function isDaybreakCyberSafetyRefusal(message: string): boolean {
  // The link is incidental; require the full provider prose on both sides.
  const prefix =
    "this content was flagged for possible cybersecurity risk. " +
    "if this seems wrong, try rephrasing your request. " +
    "if you’re doing authorized security work that requires more cyber permissive safeguards, apply for daybreak access via ";
  const suffix = " before retrying.";
  if (!message.startsWith(prefix) || !message.endsWith(suffix)) return false;
  const link = message.slice(prefix.length, -suffix.length);
  return link.length > 0 && !/\p{White_Space}/u.test(link);
}

export function classifyProviderHttpFailure(
  status: number | undefined,
): KnownRunFailureReason | undefined {
  if (status === 429) return "provider_rate_limited";
  if (status === 529) return "provider_overloaded";
  if (
    status !== undefined &&
    Number.isInteger(status) &&
    status >= 500 &&
    status <= 599
  ) {
    return "provider_server_error";
  }
  return undefined;
}

function hasProviderErrorProvenance(
  message: string,
  httpStatus: number | undefined,
): boolean {
  return (
    (httpStatus !== undefined &&
      Number.isInteger(httpStatus) &&
      httpStatus >= 100 &&
      httpStatus <= 599) ||
    /^(?:api error: |unexpected status )/iu.test(message.trim())
  );
}

function object(value: unknown): Record<string, unknown> | undefined {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : undefined;
}

function providerErrorPayload(
  message: string,
): Record<string, unknown> | undefined {
  const start = message.indexOf("{");
  if (start < 0) return undefined;
  const prefix = message.slice(0, start).trim().toLowerCase();
  if (!(
    prefix === "" ||
    prefix === "codex error:" ||
    /^\d{3}:$/u.test(prefix) ||
    /^(?:openai|anthropic) api error \(\d{3}\):$/u.test(prefix) ||
    /^(?:api error: |unexpected status |\d{3}(?:\s|$))/u.test(prefix)
  ))
    return undefined;
  try {
    return object(JSON.parse(message.slice(start)) as unknown);
  } catch {
    return undefined;
  }
}

function providerErrorReason(
  payload: Record<string, unknown>,
): KnownRunFailureReason | undefined {
  const error = object(payload.error) ?? payload;
  // Pi synthesizes only this message when a failed choice has no error detail.
  if (
    payload.native_finish_reason === "SAFETY" &&
    error.message === "Provider finish_reason: error" &&
    Object.keys(error).length === 1
  )
    return "safety_policy_refusal";
  if (error.error === "insufficient_credits") return "insufficient_credits";
  if (isProviderBalanceErrorBody({ error })) {
    return "provider_insufficient_credits";
  }
  if (
    (error.error === "TOKEN_REFRESH_FAILED" ||
      error.code === "TOKEN_REFRESH_FAILED") &&
    error.failureReason === "reconnect_required" &&
    Array.isArray(error.connectors) &&
    error.connectors.length === 1 &&
    error.connectors[0] === "codex-oauth-token"
  )
    return "reconnect_required";

  const code = typeof error.code === "string" ? error.code : error.type;
  const reason = classifyProviderFailureCode(code);
  if (reason) return reason;
  if (isProviderModelRestriction(error)) return "provider_model_restricted";
  if (
    code === "invalid_request_error" &&
    typeof error.message === "string" &&
    /^prompt is too long: \d+ tokens? > \d+ maximum$/iu.test(error.message)
  ) {
    return "context_window_exceeded";
  }
  if (isProviderContentPolicyRefusal(error)) return "safety_policy_refusal";
  return undefined;
}

const NUMERIC_403_CONTENT_POLICY_MESSAGES: ReadonlySet<string> = new Set([
  "Output data may contain inappropriate content.",
  "SAFETY",
  "Gemini blocked the request: SAFETY. The prompt is blocked due to safety",
]);

function isProviderContentPolicyRefusal(
  error: Record<string, unknown>,
): boolean {
  if (
    error.type === "invalid_request_error" &&
    error.code === "invalid_request_error" &&
    error.message === "Content Exists Risk"
  ) {
    return true;
  }
  const metadataErrorType = object(error.metadata)?.error_type;
  if (typeof metadataErrorType === "string") {
    return (
      metadataErrorType === "content_policy_violation" ||
      metadataErrorType === "refusal"
    );
  }
  // OpenRouter types `error.metadata` as optional, and pre-rollout Pi runtimes
  // stripped metadata before projecting stream errors. Keep the exact observed
  // numeric-403 refusal messages only when `metadata.error_type` is absent;
  // remove once production confirms `metadata.error_type` coverage and older
  // Pi runtimes have drained.
  return (
    error.code === 403 &&
    typeof error.message === "string" &&
    NUMERIC_403_CONTENT_POLICY_MESSAGES.has(error.message)
  );
}

function isProviderModelRestriction(error: Record<string, unknown>): boolean {
  const metadata = object(error.metadata);
  const inputCount = metadata?.input_endpoint_count;
  const reasons = metadata?.ineligibility_reasons;
  return (
    error.code === 404 &&
    typeof inputCount === "number" &&
    Number.isInteger(inputCount) &&
    inputCount > 0 &&
    Array.isArray(reasons) &&
    reasons.some((item: unknown) => {
      const reason = object(item);
      return (
        reason?.reason === "model-ignored-by-guardrail" &&
        reason.endpoint_count === inputCount
      );
    })
  );
}
