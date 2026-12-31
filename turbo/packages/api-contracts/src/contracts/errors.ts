import { literal, object, string, tuple } from "zod";
import {
  formatRunBalanceError,
  MODEL_UNAVAILABLE_MESSAGE,
  PROVIDER_INSUFFICIENT_CREDITS_MESSAGE,
} from "./run-balance-errors";
import type { ModelProviderType } from "./model-providers";
import type { ModelProviderFramework } from "./model-provider-types";
import {
  knownRunFailureReasonSchema,
  normalizeRunFailureReason,
  type KnownRunFailureReason,
  type RunFailureReasonToken,
} from "./run-failure-reasons";

export { requestValidationError } from "./request-validation-error";

/**
 * API error definitions with associated HTTP status codes
 * Used across all API endpoints for consistent error responses
 */
export const ApiError = {
  BAD_REQUEST: { status: 400 as const, code: "BAD_REQUEST" },
  UNAUTHORIZED: { status: 401 as const, code: "UNAUTHORIZED" },
  FORBIDDEN: { status: 403 as const, code: "FORBIDDEN" },
  NOT_FOUND: { status: 404 as const, code: "NOT_FOUND" },
  PROJECT_DESTINATION_UNAVAILABLE: {
    status: 404 as const,
    code: "PROJECT_DESTINATION_UNAVAILABLE",
  },
  CONFLICT: { status: 409 as const, code: "CONFLICT" },
  AUTONOMY_BUDGET_EXHAUSTED: {
    status: 409 as const,
    code: "AUTONOMY_BUDGET_EXHAUSTED",
  },
  /** A computer-use host connection was replaced or lost its authority. */
  HOST_CONNECTION_INVALID: {
    status: 409 as const,
    code: "HOST_CONNECTION_INVALID",
  },
  RUN_NOT_CANCELLABLE: {
    status: 400 as const,
    code: "RUN_NOT_CANCELLABLE",
  },
  INSUFFICIENT_CREDITS: {
    status: 402 as const,
    code: "INSUFFICIENT_CREDITS",
  },
  PRO_REQUIRED: {
    status: 402 as const,
    code: "PRO_REQUIRED",
  },
  PAYLOAD_TOO_LARGE: { status: 413 as const, code: "PAYLOAD_TOO_LARGE" },
  TOO_MANY_REQUESTS: { status: 429 as const, code: "TOO_MANY_REQUESTS" },
  NO_MODEL_PROVIDER: {
    status: 422 as const,
    code: "NO_MODEL_PROVIDER",
  },
  PROVIDER_UNAVAILABLE: {
    status: 503 as const,
    code: "PROVIDER_UNAVAILABLE",
  },
  MODEL_PROVIDER_UNAVAILABLE: {
    status: 503 as const,
    code: "MODEL_PROVIDER_UNAVAILABLE",
  },
  EVENT_DELIVERY_UNAVAILABLE: {
    status: 503 as const,
    code: "EVENT_DELIVERY_UNAVAILABLE",
  },
  PROJECT_ORDER_CHANGED: {
    status: 503 as const,
    code: "PROJECT_ORDER_CHANGED",
  },
  /** A bounded attempt ran out of its own budget and released nothing. */
  REQUEST_DEADLINE_EXCEEDED: {
    status: 503 as const,
    code: "REQUEST_DEADLINE_EXCEEDED",
  },
  GROK_SIGN_IN_DENIED: {
    status: 400 as const,
    code: "GROK_SIGN_IN_DENIED",
  },
  GROK_SIGN_IN_EXPIRED: {
    status: 400 as const,
    code: "GROK_SIGN_IN_EXPIRED",
  },
  CODEX_AUTH_JSON_SHAPE_INVALID: {
    status: 400 as const,
    code: "CODEX_AUTH_JSON_SHAPE_INVALID",
  },
  CODEX_UNSUPPORTED_REGION: {
    status: 400 as const,
    code: "CODEX_UNSUPPORTED_REGION",
  },
  CODEX_FREE_PLAN_REJECTED: {
    status: 400 as const,
    code: "CODEX_FREE_PLAN_REJECTED",
  },
  INTERNAL_SERVER_ERROR: {
    status: 500 as const,
    code: "INTERNAL_SERVER_ERROR",
  },
} as const;

export type ApiErrorKey = keyof typeof ApiError;

/**
 * Helper to create a standardized error response
 * Ensures the correct HTTP status code is always used with the error code
 */
export function createErrorResponse<K extends ApiErrorKey>(
  errorKey: K,
  message: string,
) {
  const { status, code } = ApiError[errorKey];
  return {
    status,
    body: { error: { message, code } },
  };
}

export { apiErrorSchema, type ApiErrorResponse } from "./api-error";

export const PLAN_UPGRADE_RUN_GUIDANCE =
  "Return the plan upgrade link to the user.";
export const PLAN_UPGRADE_CLI_HINT = "okou upgrade pro";

export const COMPUTER_USE_REMOTE_DEVICE_GUIDANCE =
  'Find the target in okou remote list --json. The kind is "desktop" for Okou Desktop and "standalone" for Okou Node. Pass the exact connection ID as --connection-id to okou remote commands. If access is needed, use okou remote request-access <connection-id> --reason <purpose> --callback-prompt "<next step>".';

/**
 * Centralized guidance registry for run error codes.
 * All client surfaces (Web, CLI, Slack, Telegram) use this to render
 * actionable error messages. To add a new error code, add an entry here
 * and create the corresponding factory function in errors.ts.
 */
export const RUN_ERROR_GUIDANCE: Record<
  string,
  { title: string; guidance: string; cliHint?: string }
> = {
  COMPUTER_USE_AUTHORIZATION_REQUIRED: {
    title: "Computer Use authorization required",
    guidance: `Start a new Run to get the Computer Use capability. ${COMPUTER_USE_REMOTE_DEVICE_GUIDANCE} Existing run tokens cannot be upgraded in place.`,
  },
  NO_MODEL_PROVIDER: {
    title: "No model provider is available for this run",
    guidance:
      "Try again shortly, or connect a personal Claude Code or Codex subscription in Settings.",
    cliHint: "okou model ls",
  },
  INSUFFICIENT_CREDITS: {
    title: "Credits depleted",
    guidance:
      "Run credit diagnostics first. Buy credits only when the current plan allows it; otherwise return the plan upgrade link.",
    cliHint: "okou doctor credit",
  },
  GENERATION_OUTPUT_SAFETY_BLOCKED: {
    title: "Generated image blocked",
    guidance:
      "Try again once. If it is blocked again, change the prompt or reference image before retrying.",
  },
  GENERATION_INPUT_SAFETY_REJECTED: {
    title: "Image request blocked",
    guidance:
      "Change the prompt or reference image before trying again. Retrying the unchanged request is unlikely to help.",
  },
  GENERATION_INPUT_MEDIA_UNREACHABLE: {
    title: "Input image unavailable",
    guidance:
      "Use a public URL that returns the image directly without authentication or a browser challenge, then try again.",
  },
  GENERATION_INPUT_MEDIA_INVALID: {
    title: "Input image invalid",
    guidance:
      "Replace or re-encode the image in a supported format, then try again.",
  },
  GENERATION_INVALID_PARAMETERS: {
    title: "Invalid image generation options",
    guidance: "Correct the image generation parameters before trying again.",
  },
  GENERATION_PROVIDER_UNAVAILABLE: {
    title: "Image provider unavailable",
    guidance:
      "The image generation provider is temporarily unavailable. Please try again shortly.",
  },
  GENERATION_FAILED: {
    title: "Image generation failed",
    guidance:
      "Try again once. If it still fails, contact support with the time, model, and error code.",
  },
  PRO_REQUIRED: {
    title: "Paid plan required",
    guidance: "Built-in video generation is unavailable on the current plan.",
  },
  PROVIDER_INCOMPATIBLE: {
    title: "Provider not compatible",
    guidance: "This session was created with a different provider type.",
  },
  PROVIDER_UNAVAILABLE: {
    title: "Provider temporarily unavailable",
    guidance:
      "The model provider is temporarily unavailable. Please try again later.",
  },
  MODEL_PROVIDER_UNAVAILABLE: {
    title: "Model temporarily unavailable",
    guidance:
      "Every built-in model route for this model is temporarily unavailable. Please try again later.",
  },
  TOO_MANY_REQUESTS: {
    title: "All cloud computers are busy",
    guidance: "Wait for a cloud computer to become available, then try again.",
  },
  SOCIAL_TRANSCRIPT_UNAVAILABLE: {
    title: "Transcript unavailable",
    guidance:
      "The provider did not return transcript data for this social video. A missing transcript is not evidence that the video contains no speech.",
  },
  SOCIAL_TRANSCRIPT_AVAILABILITY_UNKNOWN: {
    title: "Transcript availability unknown",
    guidance:
      "The provider did not establish whether the source or its transcript is unavailable. No transcript was returned, and this is not evidence that the video contains no speech.",
  },
  SOCIAL_TRANSCRIPT_ACCESS_DENIED: {
    title: "Transcript access denied",
    guidance:
      "The social data service denied transcript access, possibly because transcripts are disabled. This is not an Okou authentication failure.",
  },
};

export const CHAT_RUN_TRANSIENT_ERROR_MESSAGE =
  "Oops, something went wrong. Please try again later.";

export const CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE =
  "The model provider returned an error. Try again, or switch to another model to continue.";

export const CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE =
  "This run reached its execution time limit.";

export const CHAT_RUN_USAGE_LIMIT_MESSAGE =
  "Your model provider's usage allowance has been reached. Check your provider's usage limits or choose a different model or account.";

export const CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE =
  "The selected model is not available with the configured provider account. Choose a supported model or update the provider configuration.";

export const CHAT_RUN_CODEX_ACCESS_PROGRAM_UNAVAILABLE_MESSAGE =
  "Codex sent an access-program selector that is unavailable for this account. The same conversation may be retried; no entitlement or account-setting change is required.";

/**
 * A provider content-safety rejection is deterministic for the same input, so
 * this copy must not invite a retry. It names the actions the user can take
 * without describing or attributing the rejected content.
 */
export const CHAT_RUN_CONTENT_POLICY_REJECTED_MESSAGE =
  "The model provider rejected this request under its content safety policy. Retrying the same input will fail again. Try rephrasing the request, starting a new conversation, or switching to a different model.";

const AGENT_EXECUTION_TIMEOUT_RUN_ERROR =
  /^Agent execution timed out after [1-9]\d* seconds$/u;

export const CODEX_OAUTH_RECONNECT_REQUIRED_MESSAGE =
  "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.";

export const CLAUDE_CODE_SUBSCRIPTION_RECONNECT_REQUIRED_MESSAGE =
  "Claude Code subscription authentication failed. Reconnect Claude Code in Settings > Models, then retry.";

export const GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE =
  "Google AI session needs reconnection. Reconnect Google AI in Settings > Models, then retry.";

export const CLAUDE_CODE_TERMS_ACCEPTANCE_REQUIRED_MESSAGE =
  "Claude Code requires acceptance of updated Consumer Terms and Privacy Policy. Sign in to https://claude.ai with the Claude account connected in Settings > Models, accept the updated terms and policy, then retry.";

export const CLAUDE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE =
  "Your Claude account can't receive replies right now. Check the Anthropic Verification Portal for the next step.";

// Failed-run notifications include the first 80 characters of this guidance.
const GOOGLE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE =
  "Open Antigravity with the same Google account to verify it, then try again.";

const CLAUDE_PROVIDER_OVERLOADED_FALLBACK_MODEL = "Claude Model";
const GOOGLE_AI_OVERLOADED_FALLBACK_MODEL = "Google AI";
export const CLAUDE_PROVIDER_OVERLOADED_GUIDANCE =
  "is overloaded. Please wait a few minutes and try again, or switch to another model.";
export const CODEX_PROVIDER_OVERLOADED_MESSAGE =
  "Selected model is at capacity. Please try a different model.";

const CLAUDE_CODE_LIMIT_SNIPPETS = [
  "usage limit",
  "usage_limit",
  "usage-limit",
  "rate limit",
  "rate_limit",
  "rate-limit",
  "subscription limit",
  "ai limit reached",
  "code limit reached",
  "5-hour limit",
  "five-hour limit",
] as const;

const codexOAuthReconnectRequiredRunErrorBodySchema = object({
  error: literal("TOKEN_REFRESH_FAILED"),
  connectors: tuple([literal("codex-oauth-token")]),
  failureReason: literal("reconnect_required"),
});

const codexOAuthReconnectRequiredRunErrorEnvelopeSchema = object({
  error: object({
    code: literal("TOKEN_REFRESH_FAILED"),
    connectors: tuple([literal("codex-oauth-token")]),
    failureReason: literal("reconnect_required"),
  }),
});

const codexChatGptAccountUnsupportedModelRunErrorSchema = object({
  type: literal("error"),
  status: literal(400),
  error: object({
    type: literal("invalid_request_error"),
    message: string(),
  }),
});

const CODEX_CHATGPT_ACCOUNT_UNSUPPORTED_MODEL_MESSAGE =
  /^The '([^']+)' model is not supported when using Codex with a ChatGPT account\.$/u;

export const INSUFFICIENT_CREDITS_ASK_ADMIN_MESSAGE =
  "Ask a workspace admin to add credits or upgrade the workspace plan.";

export const ACTIONABLE_RUN_ERROR_SNIPPETS = [
  ...Object.values(RUN_ERROR_GUIDANCE).flatMap((guidance) => {
    return [guidance.title, guidance.guidance];
  }),
  "Cannot continue session",
  "Invalid signature in thinking block",
  "Run cancelled",
  CODEX_PROVIDER_OVERLOADED_MESSAGE,
  // Upstream model usage/quota limits are shown verbatim (the CLI already
  // emits clean, user-friendly copy with reset time and upgrade links).
  // Codex: "You've hit your usage limit …"
  "usage limit",
  "usage_limit",
  "usage-limit",
  "UsageLimit",
  // Claude Code subscription limits:
  //   "You've hit your session limit · resets …"
  //   "You've hit your weekly limit · resets …"
  "session limit",
  "weekly limit",
  CODEX_OAUTH_RECONNECT_REQUIRED_MESSAGE,
  CLAUDE_CODE_SUBSCRIPTION_RECONNECT_REQUIRED_MESSAGE,
  GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE,
  CLAUDE_CODE_TERMS_ACCEPTANCE_REQUIRED_MESSAGE,
  CLAUDE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE,
] as const;

type ClaudeCodeCredentialRecovery = {
  readonly modelProviderType: ModelProviderType | null | undefined;
  readonly modelProvidersUrl: string | undefined;
};

function isWordBoundaryChar(char: string | undefined): boolean {
  return char === undefined || !/[a-z0-9_-]/u.test(char);
}

function startsWithOverloadedWord(value: string): boolean {
  return (
    value.startsWith("overloaded") &&
    isWordBoundaryChar(value["overloaded".length])
  );
}

function containsOverloadedErrorType(value: string): boolean {
  return /(^|[^a-z0-9_])overloaded_error([^a-z0-9_]|$)/u.test(value);
}

function claude529ErrorDetail(value: string): string | undefined {
  const detail = value.trimStart();
  const repeatedMatch = /^repeated\s+529\b/u.exec(detail);
  if (repeatedMatch) {
    return detail.slice(repeatedMatch[0].length).trimStart();
  }

  const statusMatch = /^529\b/u.exec(detail);
  if (!statusMatch) {
    return undefined;
  }
  return detail.slice(statusMatch[0].length).trimStart();
}

function isClaudeProviderOverloadedErrorMessage(message: string): boolean {
  const normalized = message.toLowerCase();
  const marker = "api error:";
  let markerIndex = normalized.indexOf(marker);

  while (markerIndex !== -1) {
    const detail = claude529ErrorDetail(
      normalized.slice(markerIndex + marker.length),
    );
    if (
      detail !== undefined &&
      (startsWithOverloadedWord(detail) || containsOverloadedErrorType(detail))
    ) {
      return true;
    }
    markerIndex = normalized.indexOf(marker, markerIndex + marker.length);
  }

  return false;
}

/**
 * The label is the catalog display name the caller resolved for the run's
 * model; this module has no catalog access and never derives names itself.
 */
function formatClaudeProviderOverloadedMessage(
  selectedModelLabel: string | null | undefined,
): string {
  const modelLabel =
    selectedModelLabel?.trim() || CLAUDE_PROVIDER_OVERLOADED_FALLBACK_MODEL;
  return `${modelLabel} ${CLAUDE_PROVIDER_OVERLOADED_GUIDANCE}`;
}

export function formatClaudeProviderOverloadedRunError(params: {
  readonly message: string;
  readonly selectedModelLabel?: string | null;
}): string | undefined {
  const errorMessage = params.message.trim();
  if (!isClaudeProviderOverloadedErrorMessage(errorMessage)) {
    return undefined;
  }
  return formatClaudeProviderOverloadedMessage(params.selectedModelLabel);
}

function isJsonWhitespace(char: string | undefined): boolean {
  return char === " " || char === "\n" || char === "\r" || char === "\t";
}

function findNextJsonObjectStart(
  errorMessage: string,
  searchStart: number,
): number {
  let bodyStart = errorMessage.indexOf("{", searchStart);
  while (bodyStart !== -1) {
    let nextNonWhitespace = bodyStart + 1;
    while (isJsonWhitespace(errorMessage[nextNonWhitespace])) {
      nextNonWhitespace += 1;
    }

    const firstToken = errorMessage[nextNonWhitespace];
    if (firstToken === '"' || firstToken === "}") {
      return bodyStart;
    }
    bodyStart = errorMessage.indexOf("{", bodyStart + 1);
  }
  return -1;
}

function parseNextJsonObject(
  errorMessage: string,
  searchStart: number,
): { readonly value?: unknown; readonly endIndex: number } | undefined {
  const bodyStart = findNextJsonObjectStart(errorMessage, searchStart);
  if (bodyStart === -1) {
    return undefined;
  }

  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let index = bodyStart; index < errorMessage.length; index += 1) {
    const char = errorMessage[index];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (char === "\\") {
      escaped = inString;
      continue;
    }
    if (char === '"') {
      inString = !inString;
      continue;
    }
    if (inString) {
      continue;
    }
    if (char === "{") {
      depth += 1;
      continue;
    }
    if (char !== "}") {
      continue;
    }

    depth -= 1;
    if (depth !== 0) {
      continue;
    }

    try {
      return {
        value: JSON.parse(errorMessage.slice(bodyStart, index + 1)) as unknown,
        endIndex: index + 1,
      };
    } catch {
      return { endIndex: index + 1 };
    }
  }

  return { endIndex: errorMessage.length };
}

function isCodexOAuthReconnectRequiredRunErrorObject(value: unknown): boolean {
  return (
    codexOAuthReconnectRequiredRunErrorBodySchema.safeParse(value).success ||
    codexOAuthReconnectRequiredRunErrorEnvelopeSchema.safeParse(value).success
  );
}

function codexChatGptAccountUnsupportedModelFromObject(
  value: unknown,
): string | undefined {
  const parsed =
    codexChatGptAccountUnsupportedModelRunErrorSchema.safeParse(value);
  if (!parsed.success) {
    return undefined;
  }
  return CODEX_CHATGPT_ACCOUNT_UNSUPPORTED_MODEL_MESSAGE.exec(
    parsed.data.error.message,
  )?.[1];
}

export function getCodexChatGptAccountUnsupportedModel(
  errorMessage: string,
): string | undefined {
  if (
    !errorMessage.includes(
      "not supported when using Codex with a ChatGPT account",
    )
  ) {
    return undefined;
  }

  let searchStart = 0;
  let parsed = parseNextJsonObject(errorMessage, searchStart);
  while (parsed !== undefined) {
    const model = codexChatGptAccountUnsupportedModelFromObject(parsed.value);
    if (model !== undefined) {
      return model;
    }
    searchStart = parsed.endIndex;
    parsed = parseNextJsonObject(errorMessage, searchStart);
  }
  return undefined;
}

export function isCodexChatGptAccountUnsupportedModelRunError(
  errorMessage: string,
): boolean {
  return getCodexChatGptAccountUnsupportedModel(errorMessage) !== undefined;
}

function isCodexOAuthReconnectRequiredRunError(errorMessage: string): boolean {
  if (
    !errorMessage.includes("TOKEN_REFRESH_FAILED") ||
    !errorMessage.includes("codex-oauth-token") ||
    !errorMessage.includes("reconnect_required")
  ) {
    return false;
  }

  let searchStart = 0;
  let parsed = parseNextJsonObject(errorMessage, searchStart);
  while (parsed !== undefined) {
    if (isCodexOAuthReconnectRequiredRunErrorObject(parsed?.value)) {
      return true;
    }
    searchStart = parsed.endIndex;
    parsed = parseNextJsonObject(errorMessage, searchStart);
  }
  return false;
}

function hasActionableRunErrorSnippet(errorMessage: string): boolean {
  const normalized = errorMessage.toLowerCase();
  return ACTIONABLE_RUN_ERROR_SNIPPETS.some((snippet) => {
    return normalized.includes(snippet.toLowerCase());
  });
}

function isClaudeCodeLimitError(errorMessage: string): boolean {
  const normalized = errorMessage.trim().toLowerCase();
  if (
    normalized.startsWith("you've hit your 5-hour limit · resets ") ||
    normalized.startsWith("you've hit your five-hour limit · resets ")
  ) {
    return true;
  }
  if (!normalized.includes("claude")) {
    return false;
  }

  return CLAUDE_CODE_LIMIT_SNIPPETS.some((snippet) => {
    return normalized.includes(snippet);
  });
}

export function isClaudeCodeAuthenticationCredentialsError(
  errorMessage: string,
): boolean {
  const normalized = errorMessage.toLowerCase();
  return (
    normalized.includes("401") &&
    normalized.includes("invalid authentication credentials")
  );
}

function isClaudeCodeOAuthReconnectRequiredError(
  errorMessage: string,
): boolean {
  const normalized = errorMessage.trim().toLowerCase();
  return (
    normalized ===
      "failed to authenticate: oauth token revoked. please log in again or contact your administrator." ||
    normalized ===
      "failed to authenticate: oauth token revoked. set claude_code_oauth_token to a new token from `claude setup-token`, or unset it and run `claude auth login`." ||
    (normalized.includes("failed to authenticate") &&
      /api error:[\s:.-]*401(?![a-z0-9_-])/u.test(normalized) &&
      normalized.includes("oauth access token") &&
      (normalized.includes("revoked") ||
        /(?:^|[^a-z0-9_-])oauth access token is invalid(?![a-z0-9_-])/u.test(
          normalized,
        )))
  );
}

function isClaudeCodeTermsAcceptanceRequiredError(
  errorMessage: string,
): boolean {
  const normalized = errorMessage.toLowerCase();
  return (
    /api error:[\s:.-]*400(?![a-z0-9_-])/u.test(normalized) &&
    normalized.includes("consumer terms") &&
    normalized.includes("privacy policy") &&
    normalized.includes("accept") &&
    normalized.includes("claude.ai")
  );
}

const REPLACEMENT_SEPARATOR = " was replaced by ";
const REPLACEMENT_SUBSCRIPTION_LABELS = [
  "Codex",
  "Claude",
  "Google AI",
] as const;

type ReplacementSubscriptionLabel =
  (typeof REPLACEMENT_SUBSCRIPTION_LABELS)[number];

function replacementSubscriptionSuffix(
  subscriptionLabel: ReplacementSubscriptionLabel,
): string {
  return `, which requires a ${subscriptionLabel} subscription. Select Okou or connect your ${subscriptionLabel} subscription.`;
}

/** Linear-time match for formatReplacementSubscriptionRequiredMessage output. */
function isReplacementSubscriptionRequiredMessage(message: string): boolean {
  for (const subscriptionLabel of REPLACEMENT_SUBSCRIPTION_LABELS) {
    const suffix = replacementSubscriptionSuffix(subscriptionLabel);
    if (!message.endsWith(suffix)) {
      continue;
    }
    const head = message.slice(0, message.length - suffix.length);
    const separatorIndex = head.indexOf(REPLACEMENT_SEPARATOR);
    return (
      separatorIndex > 0 &&
      separatorIndex + REPLACEMENT_SEPARATOR.length < head.length
    );
  }
  return false;
}

/**
 * A retired model whose successor runs only through a personal subscription
 * the member has not connected. The pick shows it unchanged.
 */
export function formatReplacementSubscriptionRequiredMessage(args: {
  readonly replacedModelLabel: string;
  readonly successorLabel: string;
  readonly subscriptionLabel: ReplacementSubscriptionLabel;
}): string {
  return `${args.replacedModelLabel}${REPLACEMENT_SEPARATOR}${args.successorLabel}${replacementSubscriptionSuffix(args.subscriptionLabel)}`;
}

export function isActionableRunError(errorMessage: string): boolean {
  return (
    errorMessage === "Presentation template not found" ||
    isReplacementSubscriptionRequiredMessage(errorMessage) ||
    errorMessage === "Custom template not found" ||
    errorMessage === CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE ||
    errorMessage === GOOGLE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE ||
    isAgentExecutionTimeoutRunError(errorMessage) ||
    isCodexOAuthReconnectRequiredRunError(errorMessage) ||
    isCodexChatGptAccountUnsupportedModelRunError(errorMessage) ||
    isClaudeCodeLimitError(errorMessage) ||
    isClaudeCodeTermsAcceptanceRequiredError(errorMessage) ||
    hasActionableRunErrorSnippet(errorMessage)
  );
}

export function isAgentExecutionTimeoutRunError(errorMessage: string): boolean {
  const normalized = errorMessage.trim();
  return (
    normalized === CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE ||
    AGENT_EXECUTION_TIMEOUT_RUN_ERROR.test(normalized)
  );
}

function withOptionalActionUrl(
  message: string,
  label: string,
  url: string | undefined,
): string {
  return url ? `${message}\n\n${label}: ${url}` : message;
}

function formatClaudeCodeCredentialRecoveryMessage(
  recovery: ClaudeCodeCredentialRecovery | undefined,
): string | undefined {
  if (recovery?.modelProviderType !== "claude-code-oauth-token") {
    return undefined;
  }
  return withOptionalActionUrl(
    CLAUDE_CODE_SUBSCRIPTION_RECONNECT_REQUIRED_MESSAGE,
    "Reconnect Claude Code",
    recovery.modelProvidersUrl,
  );
}

function formatAntigravityCredentialRecoveryMessage(
  modelProvidersUrl: string | undefined,
): string {
  return withOptionalActionUrl(
    GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE,
    "Reconnect Google AI",
    modelProvidersUrl,
  );
}

export function isGenericRunErrorForDisplay(errorMessage: string): boolean {
  const normalizedErrorMessage = errorMessage.trim() || "Run failed";
  return !isActionableRunError(normalizedErrorMessage);
}

type StructuredRunErrorBehavior =
  | "codex-access-program-unavailable"
  | "content-policy"
  | "credential"
  | "execution-timeout"
  | "generic"
  | "insufficient-credits"
  | "output-token-limit"
  | "provider-balance"
  | "provider-bad-request"
  | "overloaded"
  | "usage-limit"
  | "unsupported-model"
  | "model-restricted"
  | "account-verification"
  | "google-account-verification"
  | "reconnect"
  | "terms";

const STRUCTURED_RUN_ERROR_BEHAVIOR: Record<
  KnownRunFailureReason,
  StructuredRunErrorBehavior
> = {
  unknown: "generic",
  finalization_failed: "generic",
  heartbeat_failed: "generic",
  session_history_limit: "generic",
  guest_root_filesystem_full: "generic",
  guest_home_filesystem_full: "generic",
  guest_memory_oom_killed: "generic",
  sandbox_dns_readiness_failed: "generic",
  execution_timeout: "execution-timeout",
  insufficient_credits: "insufficient-credits",
  provider_insufficient_credits: "provider-balance",
  invalid_api_key: "generic",
  invalid_credentials: "credential",
  terms_acceptance_required: "terms",
  account_verification_required: "account-verification",
  google_account_verification_required: "google-account-verification",
  context_window_exceeded: "generic",
  input_too_large: "generic",
  provider_image_too_large: "generic",
  output_token_limit: "output-token-limit",
  provider_rate_limited: "generic",
  provider_overloaded: "overloaded",
  provider_stream_error: "generic",
  provider_stream_timeout: "generic",
  provider_request_timeout: "generic",
  provider_queue_timeout: "generic",
  provider_server_error: "generic",
  firewall_auth_failed: "generic",
  provider_bad_request: "provider-bad-request",
  response_connection_lost: "generic",
  safety_policy_refusal: "content-policy",
  reconnect_required: "reconnect",
  codex_access_program_unavailable: "codex-access-program-unavailable",
  unsupported_model: "unsupported-model",
  provider_model_restricted: "model-restricted",
  usage_limit: "usage-limit",
};

type RunErrorFramework = ModelProviderFramework | "antigravity";

function formatCredentialRunError(
  recovery: ClaudeCodeCredentialRecovery | undefined,
  modelProviderType: ModelProviderType | null | undefined,
): string {
  const effectiveProviderType =
    recovery?.modelProviderType ?? modelProviderType;
  if (effectiveProviderType === "antigravity") {
    return formatAntigravityCredentialRecoveryMessage(
      recovery?.modelProvidersUrl,
    );
  }
  return (
    formatClaudeCodeCredentialRecoveryMessage(recovery) ??
    CHAT_RUN_TRANSIENT_ERROR_MESSAGE
  );
}

function formatReconnectRunError(
  recovery: ClaudeCodeCredentialRecovery | undefined,
  modelProviderType: ModelProviderType | null | undefined,
): string {
  const effectiveProviderType =
    recovery?.modelProviderType ?? modelProviderType;
  if (effectiveProviderType === "antigravity") {
    return formatAntigravityCredentialRecoveryMessage(
      recovery?.modelProvidersUrl,
    );
  }
  if (recovery?.modelProviderType === "codex-oauth-token") {
    return CODEX_OAUTH_RECONNECT_REQUIRED_MESSAGE;
  }
  if (recovery?.modelProviderType === "claude-code-oauth-token") {
    return (
      formatClaudeCodeCredentialRecoveryMessage(recovery) ??
      CHAT_RUN_TRANSIENT_ERROR_MESSAGE
    );
  }
  return CHAT_RUN_TRANSIENT_ERROR_MESSAGE;
}

function formatOverloadedRunError(
  framework: RunErrorFramework | null | undefined,
  selectedModelLabel: string | null | undefined,
  modelProviderType: ModelProviderType | null | undefined,
): string {
  if (modelProviderType === "antigravity" || framework === "antigravity") {
    const modelLabel =
      selectedModelLabel?.trim() || GOOGLE_AI_OVERLOADED_FALLBACK_MODEL;
    return `${modelLabel} ${CLAUDE_PROVIDER_OVERLOADED_GUIDANCE}`;
  }
  if (framework === "claude-code") {
    return formatClaudeProviderOverloadedMessage(selectedModelLabel);
  }
  if (framework === "codex") {
    return CODEX_PROVIDER_OVERLOADED_MESSAGE;
  }
  return CHAT_RUN_TRANSIENT_ERROR_MESSAGE;
}

function actionableRunErrorOrDefault(
  errorMessage: string,
  defaultMessage: string,
): string {
  return isActionableRunError(errorMessage) ? errorMessage : defaultMessage;
}

function formatStructuredRunError(params: {
  readonly failureReason: RunFailureReasonToken;
  readonly framework?: RunErrorFramework | null;
  readonly selectedModelLabel?: string | null;
  readonly modelProviderType?: ModelProviderType | null;
  readonly claudeCodeCredentialRecovery?: ClaudeCodeCredentialRecovery;
}): string {
  const knownReason = knownRunFailureReasonSchema.safeParse(
    params.failureReason,
  );
  if (!knownReason.success) {
    return CHAT_RUN_TRANSIENT_ERROR_MESSAGE;
  }

  switch (STRUCTURED_RUN_ERROR_BEHAVIOR[knownReason.data]) {
    case "account-verification": {
      return CLAUDE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE;
    }
    case "google-account-verification": {
      return GOOGLE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE;
    }
    case "codex-access-program-unavailable": {
      return CHAT_RUN_CODEX_ACCESS_PROGRAM_UNAVAILABLE_MESSAGE;
    }
    case "execution-timeout": {
      return CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE;
    }
    case "provider-bad-request": {
      return CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE;
    }
    case "content-policy": {
      return CHAT_RUN_CONTENT_POLICY_REJECTED_MESSAGE;
    }
    case "insufficient-credits": {
      return "insufficient_credits";
    }
    case "output-token-limit": {
      return "The model reached its output limit before finishing. Ask it to continue from where it stopped.";
    }
    case "provider-balance": {
      return formatRunBalanceError({
        failureReason: params.failureReason,
        modelProvider: params.modelProviderType,
      })!;
    }
    case "credential": {
      return formatCredentialRunError(
        params.claudeCodeCredentialRecovery,
        params.modelProviderType,
      );
    }
    case "reconnect": {
      return formatReconnectRunError(
        params.claudeCodeCredentialRecovery,
        params.modelProviderType,
      );
    }
    case "terms": {
      return withOptionalActionUrl(
        CLAUDE_CODE_TERMS_ACCEPTANCE_REQUIRED_MESSAGE,
        "Open model settings",
        params.claudeCodeCredentialRecovery?.modelProvidersUrl,
      );
    }
    case "overloaded": {
      return formatOverloadedRunError(
        params.framework,
        params.selectedModelLabel,
        params.modelProviderType,
      );
    }
    case "usage-limit": {
      return CHAT_RUN_USAGE_LIMIT_MESSAGE;
    }
    case "unsupported-model": {
      return CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE;
    }
    case "model-restricted": {
      return MODEL_UNAVAILABLE_MESSAGE;
    }
    case "generic": {
      return CHAT_RUN_TRANSIENT_ERROR_MESSAGE;
    }
  }
}

/** Run presentation accepts structured facts, never provider diagnostic text. */
export function formatRunFailureForExternalSurface(params: {
  readonly failureReason?: RunFailureReasonToken | null;
  readonly framework?: RunErrorFramework | null;
  readonly selectedModelLabel?: string | null;
  readonly modelProviderType?: ModelProviderType | null;
  readonly claudeCodeCredentialRecovery?: ClaudeCodeCredentialRecovery;
}): string {
  return formatStructuredRunError({
    ...params,
    failureReason: normalizeRunFailureReason(params.failureReason),
  });
}

/** Public event reasons already omit platform-owned provider balance failures. */
export function formatChatRunFailure(
  failureReason: RunFailureReasonToken | null | undefined,
): string {
  return failureReason === "provider_insufficient_credits"
    ? PROVIDER_INSUFFICIENT_CREDITS_MESSAGE
    : formatRunFailureForExternalSurface({ failureReason });
}

/**
 * Pre-Run integration errors retain their separate text contract.
 * Run failures use formatRunFailureForExternalSurface instead.
 * Web may wrap generic failures with its report-link affordance after this
 * shared classification step.
 */
export function formatRunErrorForExternalSurface(params: {
  readonly code: string;
  readonly message: string;
  readonly failureReason?: RunFailureReasonToken;
  readonly framework?: RunErrorFramework | null;
  /** Catalog display name of the run's model, resolved by the caller. */
  readonly selectedModelLabel?: string | null;
  readonly modelProviderType?: ModelProviderType | null;
  readonly claudeCodeCredentialRecovery?: ClaudeCodeCredentialRecovery;
  readonly insufficientCredits?:
    | {
        readonly canManageBilling: boolean;
        readonly addCreditsUrl: string;
        readonly comparePlansUrl?: string;
      }
    | {
        readonly canManageBilling: boolean;
        readonly comparePlansUrl: string;
        readonly addCreditsUrl?: string;
      };
}): string {
  const errorMessage = params.message.trim() || "Run failed";
  const modelProviderType = params.modelProviderType;
  if (params.failureReason !== undefined) {
    const structured = formatStructuredRunError({
      failureReason: params.failureReason,
      framework: params.framework,
      selectedModelLabel: params.selectedModelLabel,
      modelProviderType,
      claudeCodeCredentialRecovery: params.claudeCodeCredentialRecovery,
    });
    return params.failureReason === "usage_limit" ||
      params.failureReason === "unsupported_model"
      ? actionableRunErrorOrDefault(errorMessage, structured)
      : structured;
  }

  if (isAgentExecutionTimeoutRunError(errorMessage)) {
    return CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE;
  }

  const claudeOverloadedMessage = formatClaudeProviderOverloadedRunError({
    message: errorMessage,
    selectedModelLabel: params.selectedModelLabel,
  });
  if (claudeOverloadedMessage !== undefined) {
    return claudeOverloadedMessage;
  }

  if (isClaudeCodeTermsAcceptanceRequiredError(errorMessage)) {
    return withOptionalActionUrl(
      CLAUDE_CODE_TERMS_ACCEPTANCE_REQUIRED_MESSAGE,
      "Open model settings",
      params.claudeCodeCredentialRecovery?.modelProvidersUrl,
    );
  }

  if (
    params.claudeCodeCredentialRecovery !== undefined &&
    (isClaudeCodeAuthenticationCredentialsError(errorMessage) ||
      (params.claudeCodeCredentialRecovery.modelProviderType ===
        "claude-code-oauth-token" &&
        isClaudeCodeOAuthReconnectRequiredError(errorMessage)))
  ) {
    const recoveryMessage = formatClaudeCodeCredentialRecoveryMessage(
      params.claudeCodeCredentialRecovery,
    );
    if (recoveryMessage !== undefined) {
      return recoveryMessage;
    }
  }

  if (
    params.code === "INSUFFICIENT_CREDITS" &&
    params.insufficientCredits !== undefined
  ) {
    if (!params.insufficientCredits.canManageBilling) {
      return INSUFFICIENT_CREDITS_ASK_ADMIN_MESSAGE;
    }
    if (params.insufficientCredits.addCreditsUrl !== undefined) {
      return `${errorMessage}\n\nAdd credits: ${params.insufficientCredits.addCreditsUrl}`;
    }
    return `${errorMessage}\n\nCompare plans: ${params.insufficientCredits.comparePlansUrl}`;
  }

  if (isCodexOAuthReconnectRequiredRunError(errorMessage)) {
    return CODEX_OAUTH_RECONNECT_REQUIRED_MESSAGE;
  }

  return isActionableRunError(errorMessage)
    ? errorMessage
    : CHAT_RUN_TRANSIENT_ERROR_MESSAGE;
}

/** Subscription limits belong to the captured personal account, not Okou billing. */
export function formatPersonalSubscriptionUsageLimitForExternalSurface(params: {
  readonly failureReason?: RunFailureReasonToken | null;
  readonly modelProviderType: ModelProviderType | null | undefined;
  readonly modelProvidersUrl: string;
}): string | undefined {
  const subscription =
    params.modelProviderType === "codex-oauth-token"
      ? "ChatGPT (Codex)"
      : params.modelProviderType === "claude-code-oauth-token"
        ? "Claude"
        : params.modelProviderType === "antigravity"
          ? "Google AI"
          : undefined;
  if (subscription === undefined) {
    return undefined;
  }
  if (params.failureReason !== "usage_limit") {
    return undefined;
  }
  return [
    `Your ${subscription} subscription has reached its usage limit.`,
    "Wait for your subscription allowance to reset, or switch to an available subscription account.",
    `Manage subscriptions: ${params.modelProvidersUrl}`,
    'After switching accounts or once the allowance resets, reply "continue" here.',
  ].join("\n\n");
}
