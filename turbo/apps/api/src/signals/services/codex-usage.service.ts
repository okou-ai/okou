import {
  onRejection,
  safeJsonParse,
  settle,
  startUntrackedBestEffortCleanup,
} from "../utils";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  boolean,
  number,
  object,
  string,
  union,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import { now } from "../../lib/time";
import {
  readCodexResetCreditExpiry,
  type CodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import type {
  SubscriptionCreditsMetadata,
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import { extractCodexAccountEmailFromIdToken } from "./codex-auth-json-parser";
import {
  CODEX_RESET_CREDITS_CONSUME_URL,
  CODEX_USAGE_URL,
  codexCliHeaders,
} from "./subscription-usage-cli-requests";
import {
  codexResetWindow,
  codexWindowPeriod,
  FIVE_HOUR_SECONDS,
  providerUsageWindow,
  selectLiveWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

const MAX_EPOCH_SECONDS = 253_402_300_799;
const MAX_PLAN_TYPE_BYTES = 64;
const rateLimitWindowSchema = object({
  limit_window_seconds: number().nullable().optional(),
  reset_after_seconds: number().nullable().optional(),
  reset_at: number().nullable().optional(),
  used_percent: number().nullable().optional(),
}).passthrough();

const rateLimitDetailsSchema = object({
  primary_window: rateLimitWindowSchema.nullable().optional(),
  secondary_window: rateLimitWindowSchema.nullable().optional(),
}).passthrough();

const rateLimitResetCreditsSchema = object({
  available_count: number().int().nonnegative().nullable().optional(),
}).passthrough();

const creditStatusSchema = object({
  unlimited: boolean(),
  balance: zUnknown().optional(),
});

const creditBalanceSchema = union([
  number().finite().nonnegative(),
  string()
    .trim()
    .regex(/^\d+(?:\.\d+)?$/u)
    .transform(Number)
    .pipe(number().finite().nonnegative()),
]);

const namedMetadataSchema = object({
  title: string().nullable().optional(),
  name: string().nullable().optional(),
  display_name: string().nullable().optional(),
  displayName: string().nullable().optional(),
}).passthrough();

const codexUsageResponseSchema = object({
  plan_type: string().nullable().optional(),
  account: namedMetadataSchema.nullable().optional(),
  account_name: string().nullable().optional(),
  chatgpt_account_name: string().nullable().optional(),
  chatgpt_organization_name: string().nullable().optional(),
  chatgpt_workspace_display_name: string().nullable().optional(),
  chatgpt_workspace_name: string().nullable().optional(),
  chatgpt_workspace_title: string().nullable().optional(),
  organization: namedMetadataSchema.nullable().optional(),
  organization_name: string().nullable().optional(),
  rate_limit: rateLimitDetailsSchema.nullable().optional(),
  rate_limit_reset_credits: rateLimitResetCreditsSchema.nullable().optional(),
  // Parse this optional metric separately so it cannot discard valid quotas.
  credits: zUnknown().optional(),
  workspace: namedMetadataSchema.nullable().optional(),
  workspace_name: string().nullable().optional(),
}).passthrough();

const codexRateLimitResetCreditConsumeResponseSchema = object({
  code: zEnum(["reset", "nothing_to_reset", "no_credit", "already_redeemed"]),
  windows_reset: number().nullable().optional(),
}).passthrough();

type RateLimitWindow = zInfer<typeof rateLimitWindowSchema>;
type CodexNamedMetadata = zInfer<typeof namedMetadataSchema>;
type CodexUsageResponse = zInfer<typeof codexUsageResponseSchema>;

interface CodexUsageMetadata {
  readonly accountEmail: string | null;
  readonly planType: string | null;
  readonly workspaceName: string | null;
  readonly subscriptionResetPeriod: string | null;
  readonly subscriptionNextResetAt: Date | null;
  readonly subscriptionUsage: SubscriptionUsageMetadata | null;
  readonly subscriptionCredits: SubscriptionCreditsMetadata | null;
  readonly subscriptionResetCredits: number | null;
  readonly subscriptionResetCreditsNextExpiresAt: Date | null;
  readonly resetCreditExpiry: CodexResetCreditExpiryRead;
}

export type CodexRateLimitResetCreditOutcome =
  "reset" | "nothingToReset" | "noCredit" | "alreadyRedeemed";

function subscriptionCreditsFromUsage(
  value: unknown,
): SubscriptionCreditsMetadata | null {
  const status = creditStatusSchema.safeParse(value);
  if (!status.success) {
    return null;
  }
  const balance = creditBalanceSchema.safeParse(status.data.balance);
  return {
    balance: balance.success ? balance.data : null,
    unlimited: status.data.unlimited,
  };
}

/**
 * Typed error thrown when the ChatGPT usage GET answers with a non-2xx status.
 * It carries the HTTP status so best-effort callers can tell an upstream outage
 * apart from an authentication rejection without parsing the message, and
 * without matching an unrelated error that happens to expose a status. Matches
 * the project pattern (Error with `name`-tagged narrowing) from
 * `codex-auth-json-parser.ts`. Not exported — callers narrow via the
 * `isCodexUsageRequestError` type guard.
 */
interface CodexUsageRequestError extends Error {
  readonly name: "CodexUsageRequestError";
  readonly status: number;
  readonly retryAfter: string | null;
}

function createCodexUsageRequestError(
  status: number,
  retryAfter: string | null,
): CodexUsageRequestError {
  const err = new Error(`Codex usage request failed with status ${status}`);
  err.name = "CodexUsageRequestError";
  return Object.assign(err, { status, retryAfter }) as CodexUsageRequestError;
}

export function isCodexUsageRequestError(
  v: unknown,
): v is CodexUsageRequestError {
  return v instanceof Error && v.name === "CodexUsageRequestError";
}

function nonEmptyString(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed && trimmed.length > 0 ? trimmed : null;
}

function normalizePlanType(value: string | null | undefined): string | null {
  const trimmed = nonEmptyString(value);
  if (
    !trimmed ||
    trimmed.toLowerCase() === "unknown" ||
    Buffer.byteLength(trimmed, "utf8") > MAX_PLAN_TYPE_BYTES
  ) {
    return null;
  }
  for (let i = 0; i < trimmed.length; i += 1) {
    const code = trimmed.charCodeAt(i);
    if (code < 0x20 || code > 0x7e) {
      return null;
    }
  }
  return trimmed;
}

function nameFromMetadata(
  metadata: CodexNamedMetadata | null | undefined,
): string | null {
  if (!metadata) {
    return null;
  }
  return (
    nonEmptyString(metadata.title) ??
    nonEmptyString(metadata.name) ??
    nonEmptyString(metadata.display_name) ??
    nonEmptyString(metadata.displayName) ??
    null
  );
}

function workspaceNameFromUsage(usage: CodexUsageResponse): string | null {
  return (
    nameFromMetadata(usage.organization) ??
    nameFromMetadata(usage.workspace) ??
    nonEmptyString(usage.chatgpt_workspace_name) ??
    nonEmptyString(usage.chatgpt_workspace_title) ??
    nonEmptyString(usage.chatgpt_workspace_display_name) ??
    nonEmptyString(usage.chatgpt_organization_name) ??
    nonEmptyString(usage.organization_name) ??
    nonEmptyString(usage.workspace_name) ??
    nameFromMetadata(usage.account) ??
    nonEmptyString(usage.chatgpt_account_name) ??
    nonEmptyString(usage.account_name) ??
    null
  );
}

function dateFromResetWindow(
  window: RateLimitWindow,
  receivedAtMs: number,
): Date | null {
  if (typeof window.reset_at === "number" && Number.isFinite(window.reset_at)) {
    const epochSeconds = Math.trunc(window.reset_at);
    if (epochSeconds >= 0 && epochSeconds <= MAX_EPOCH_SECONDS) {
      return new Date(epochSeconds * 1000);
    }
  }
  if (
    typeof window.reset_after_seconds === "number" &&
    Number.isFinite(window.reset_after_seconds) &&
    window.reset_after_seconds >= 0
  ) {
    const resetAtMs = receivedAtMs + window.reset_after_seconds * 1000;
    if (Number.isFinite(resetAtMs) && resetAtMs <= MAX_EPOCH_SECONDS * 1000) {
      return new Date(resetAtMs);
    }
  }
  return null;
}

function parseCodexWindow(
  window: RateLimitWindow | null | undefined,
  receivedAtMs: number,
) {
  if (!window) {
    return null;
  }
  const windowSeconds =
    typeof window.limit_window_seconds === "number" &&
    Number.isFinite(window.limit_window_seconds) &&
    window.limit_window_seconds > 0
      ? window.limit_window_seconds
      : null;
  return providerUsageWindow({
    usedPercent: window.used_percent,
    resetAt: dateFromResetWindow(window, receivedAtMs),
    windowSeconds,
  });
}

interface ParsedCodexUsageResponse {
  readonly planType: string | null;
  readonly workspaceName: string | null;
  readonly subscriptionResetPeriod: string | null;
  readonly subscriptionNextResetAt: Date | null;
  readonly subscriptionUsage: SubscriptionUsageMetadata | null;
  readonly subscriptionCredits: SubscriptionCreditsMetadata | null;
  readonly subscriptionResetCredits: number | null;
}

function subscriptionUsageFromRateLimit(
  primary: SubscriptionUsageWindowMetadata | null,
  secondary: SubscriptionUsageWindowMetadata | null,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  // Known durations identify their slot regardless of provider order.
  // Other durations and missing durations follow primary/secondary order.
  function forPeriod(
    seconds: number,
    positional: SubscriptionUsageWindowMetadata | null,
  ) {
    const candidates = [primary, secondary].filter(
      (window): window is SubscriptionUsageWindowMetadata => {
        return window !== null && window.windowSeconds === seconds;
      },
    );
    if (
      positional &&
      positional.windowSeconds !== FIVE_HOUR_SECONDS &&
      positional.windowSeconds !== WEEK_SECONDS
    ) {
      candidates.push(positional);
    }
    return selectLiveWindow(candidates, nowMs);
  }
  const fiveHour = forPeriod(FIVE_HOUR_SECONDS, primary);
  const weekly = forPeriod(WEEK_SECONDS, secondary);

  if (!fiveHour && !weekly) {
    return null;
  }
  return { fiveHour, weekly };
}

function extractCodexUsageFields(
  data: CodexUsageResponse,
  receivedAtMs: number,
  windowReferenceMs: number,
): ParsedCodexUsageResponse {
  const primary = parseCodexWindow(
    data.rate_limit?.primary_window,
    receivedAtMs,
  );
  const secondary = parseCodexWindow(
    data.rate_limit?.secondary_window,
    receivedAtMs,
  );
  const subscriptionUsage = subscriptionUsageFromRateLimit(
    primary,
    secondary,
    windowReferenceMs,
  );
  const resetWindow = codexResetWindow(
    subscriptionUsage?.fiveHour ?? null,
    subscriptionUsage?.weekly ?? null,
  );
  return {
    planType: normalizePlanType(data.plan_type),
    workspaceName: workspaceNameFromUsage(data),
    subscriptionResetPeriod: codexWindowPeriod(resetWindow?.windowSeconds),
    subscriptionNextResetAt: resetWindow?.resetAt ?? null,
    subscriptionUsage,
    subscriptionCredits: subscriptionCreditsFromUsage(data.credits),
    subscriptionResetCredits:
      data.rate_limit_reset_credits?.available_count ?? null,
  };
}

export function parseCodexUsageResponseJson(
  rawJson: string,
  observedAtMs: number,
  nowMs: number,
): ParsedCodexUsageResponse | null {
  const raw = safeJsonParse(rawJson);
  const parsed = codexUsageResponseSchema.safeParse(raw);
  if (!parsed.success) {
    return null;
  }
  const fields = extractCodexUsageFields(parsed.data, observedAtMs, nowMs);
  const hasUsableData =
    fields.planType !== null ||
    fields.workspaceName !== null ||
    fields.subscriptionUsage !== null ||
    fields.subscriptionCredits !== null ||
    fields.subscriptionResetCredits !== null;
  return hasUsableData ? fields : null;
}

export async function fetchCodexUsageMetadata(
  args: {
    readonly accessToken: string;
    readonly accountId: string;
    readonly idToken?: string | null;
    /** The account's stored snapshot; null while an account is connecting. */
    readonly usageCache: ModelProviderSubscriptionUsageCache | null;
  },
  signal: AbortSignal,
): Promise<CodexUsageMetadata> {
  const startedAtMs = now();
  const detailsWaiter = new AbortController();
  const detailsSignal = AbortSignal.any([signal, detailsWaiter.signal]);
  const [{ response, receivedAtMs }, resetCreditExpiry] = await Promise.all([
    (async () => {
      const acceptedResponse = await settle(
        accept(
          fetch(CODEX_USAGE_URL, {
            method: "GET",
            signal,
            headers: codexCliHeaders({
              accessToken: args.accessToken,
              accountId: args.accountId,
            }),
          }),
          [200],
        ),
        signal,
      );
      if (!acceptedResponse.ok) {
        const error = acceptedResponse.error;
        if (error instanceof HttpStatusError) {
          const retryAfter = error.response.headers.get("retry-after");
          if (error.response.body) {
            startUntrackedBestEffortCleanup(error.response.body.cancel());
          }
          throw createCodexUsageRequestError(error.status, retryAfter);
        }
        throw error;
      }
      // Relative resets belong to the usage response. Credit details and
      // response body reads can finish after a quota window has reset.
      return { response: acceptedResponse.value, receivedAtMs: now() };
    })(),
    readCodexResetCreditExpiry(args, args.usageCache, detailsSignal),
  ]).finally(() => {
    detailsWaiter.abort(new Error("Codex usage metadata read settled"));
  });

  const parsed = codexUsageResponseSchema.safeParse(await response.json());
  if (!parsed.success) {
    throw new Error("Codex usage response shape unrecognized");
  }

  signal.throwIfAborted();
  const { nextExpiresAt } = resetCreditExpiry;
  const fields = extractCodexUsageFields(
    parsed.data,
    receivedAtMs,
    startedAtMs,
  );
  return {
    accountEmail: extractCodexAccountEmailFromIdToken(args.idToken),
    ...fields,
    // The usage body can arrive after the date has passed.
    subscriptionResetCreditsNextExpiresAt:
      nextExpiresAt && nextExpiresAt.getTime() > now() ? nextExpiresAt : null,
    resetCreditExpiry,
  };
}

function codexResetCreditOutcome(
  code: zInfer<typeof codexRateLimitResetCreditConsumeResponseSchema>["code"],
): CodexRateLimitResetCreditOutcome {
  switch (code) {
    case "reset": {
      return "reset";
    }
    case "nothing_to_reset": {
      return "nothingToReset";
    }
    case "no_credit": {
      return "noCredit";
    }
    case "already_redeemed": {
      return "alreadyRedeemed";
    }
  }
}

export async function consumeCodexRateLimitResetCredit(
  args: {
    readonly accessToken: string;
    readonly accountId: string;
    readonly idempotencyKey: string;
  },
  _signal: AbortSignal,
): Promise<{
  readonly outcome: CodexRateLimitResetCreditOutcome;
}> {
  const response = await onRejection(
    accept(
      fetch(CODEX_RESET_CREDITS_CONSUME_URL, {
        method: "POST",
        headers: codexCliHeaders({
          accessToken: args.accessToken,
          accountId: args.accountId,
          jsonBody: true,
        }),
        body: JSON.stringify({
          redeem_request_id: args.idempotencyKey,
        }),
      }),
      [200],
    ),
    (error) => {
      if (error instanceof HttpStatusError && error.response.body) {
        startUntrackedBestEffortCleanup(error.response.body.cancel());
      }
    },
  );

  const parsed = codexRateLimitResetCreditConsumeResponseSchema.safeParse(
    await response.json(),
  );
  if (!parsed.success) {
    throw new Error("Codex reset credit consume response shape unrecognized");
  }

  return {
    outcome: codexResetCreditOutcome(parsed.data.code),
  };
}
