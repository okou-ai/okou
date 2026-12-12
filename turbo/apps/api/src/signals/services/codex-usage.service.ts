import { settle } from "../utils";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  boolean,
  number,
  object,
  string,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import { now } from "../../lib/time";
import type { prepareCodexResetCreditExpiryRead } from "./codex-reset-credit-expiry.service";
import type {
  SubscriptionCreditsMetadata,
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import { extractCodexAccountEmailFromIdToken } from "./codex-auth-json-parser";

const CHATGPT_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
const CHATGPT_RESET_CREDITS_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";
const CODEX_ORIGINATOR = "codex_cli_rs";
const CODEX_USER_AGENT = "codex_cli_rs/0.0.0";
const WEEK_SECONDS = 7 * 24 * 60 * 60;
const DAY_SECONDS = 24 * 60 * 60;
const HOUR_SECONDS = 60 * 60;
const FIVE_HOUR_SECONDS = 5 * HOUR_SECONDS;
const MINUTE_SECONDS = 60;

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

const creditBalanceSchema = string()
  .trim()
  .regex(/^\d+(?:\.\d+)?$/u)
  .transform(Number)
  .pipe(number().nonnegative());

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
  readonly resetCreditExpiryTrustedUntilMs?: number;
}

export type CodexRateLimitResetCreditOutcome =
  "reset" | "nothingToReset" | "noCredit" | "alreadyRedeemed";

interface UsageResetWindow {
  readonly period: string | null;
  readonly nextResetAt: Date | null;
  readonly limitWindowSeconds: number | null;
}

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
}

function createCodexUsageRequestError(status: number): CodexUsageRequestError {
  const err = new Error(`Codex usage request failed with status ${status}`);
  err.name = "CodexUsageRequestError";
  return Object.assign(err, { status }) as CodexUsageRequestError;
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

export function codexWindowPeriod(
  seconds: number | null | undefined,
): string | null {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds)) {
    return null;
  }
  if (seconds === WEEK_SECONDS) {
    return "weekly";
  }
  if (seconds === DAY_SECONDS) {
    return "daily";
  }
  if (seconds === HOUR_SECONDS) {
    return "hourly";
  }
  if (seconds % WEEK_SECONDS === 0) {
    return `${seconds / WEEK_SECONDS}-week window`;
  }
  if (seconds % DAY_SECONDS === 0) {
    return `${seconds / DAY_SECONDS}-day window`;
  }
  if (seconds % HOUR_SECONDS === 0) {
    return `${seconds / HOUR_SECONDS}-hour window`;
  }
  if (seconds % MINUTE_SECONDS === 0) {
    return `${seconds / MINUTE_SECONDS}-minute window`;
  }
  return `${seconds}-second window`;
}

function dateFromResetWindow(
  window: RateLimitWindow,
  receivedAtMs: number,
): Date | null {
  if (typeof window.reset_at === "number" && Number.isFinite(window.reset_at)) {
    return new Date(window.reset_at * 1000);
  }
  if (
    typeof window.reset_after_seconds === "number" &&
    Number.isFinite(window.reset_after_seconds)
  ) {
    return new Date(receivedAtMs + window.reset_after_seconds * 1000);
  }
  return null;
}

function parseCodexWindow(
  window: RateLimitWindow | null | undefined,
  receivedAtMs: number,
) {
  if (!window) {
    return { reset: null, usage: null };
  }
  const usedPercent = normalizedPercent(window.used_percent);
  const resetAt = dateFromResetWindow(window, receivedAtMs);
  const windowSeconds = window.limit_window_seconds ?? null;
  const period = codexWindowPeriod(windowSeconds);
  return {
    reset:
      period || resetAt
        ? { period, nextResetAt: resetAt, limitWindowSeconds: windowSeconds }
        : null,
    usage:
      usedPercent !== null || resetAt
        ? {
            usedPercent,
            remainingPercent:
              usedPercent === null ? null : clampPercent(100 - usedPercent),
            resetAt,
            windowSeconds,
          }
        : null,
  };
}

function chooseSubscriptionResetWindow(
  primary: UsageResetWindow | null,
  secondary: UsageResetWindow | null,
): UsageResetWindow | null {
  const windows = [primary, secondary].filter(
    (window): window is UsageResetWindow => {
      return window !== null;
    },
  );

  windows.sort((left, right) => {
    return (
      (right.limitWindowSeconds ?? 0) - (left.limitWindowSeconds ?? 0) ||
      (left.nextResetAt?.getTime() ?? Number.MAX_SAFE_INTEGER) -
        (right.nextResetAt?.getTime() ?? Number.MAX_SAFE_INTEGER)
    );
  });
  return windows[0] ?? null;
}

function clampPercent(value: number): number {
  return Math.min(100, Math.max(0, value));
}

function normalizedPercent(value: number | null | undefined): number | null {
  return typeof value === "number" && Number.isFinite(value)
    ? clampPercent(value)
    : null;
}

function subscriptionUsageFromRateLimit(
  primary: SubscriptionUsageWindowMetadata | null,
  secondary: SubscriptionUsageWindowMetadata | null,
): SubscriptionUsageMetadata | null {
  const windows = [primary, secondary].filter(
    (window): window is SubscriptionUsageWindowMetadata => {
      return window !== null;
    },
  );
  const windowBySeconds = (seconds: number) => {
    return (
      windows.find((window) => {
        return window.windowSeconds === seconds;
      }) ?? null
    );
  };

  const fiveHour =
    windowBySeconds(FIVE_HOUR_SECONDS) ??
    (primary?.windowSeconds === WEEK_SECONDS ? null : primary);
  const weekly =
    windowBySeconds(WEEK_SECONDS) ??
    (secondary?.windowSeconds === FIVE_HOUR_SECONDS ? null : secondary);

  if (!fiveHour && !weekly) {
    return null;
  }
  return {
    fiveHour,
    weekly,
  };
}

export async function fetchCodexUsageMetadata(
  args: {
    readonly accessToken: string;
    readonly accountId: string;
    readonly idToken?: string | null;
    readonly readResetCreditExpiry: ReturnType<
      typeof prepareCodexResetCreditExpiryRead
    >;
  },
  signal: AbortSignal,
): Promise<CodexUsageMetadata> {
  const detailsWaiter = new AbortController();
  const detailsSignal = AbortSignal.any([signal, detailsWaiter.signal]);
  const [{ response, receivedAtMs }, resetCreditExpiry] = await Promise.all([
    (async () => {
      const acceptedResponse = await settle(
        accept(
          fetch(CHATGPT_USAGE_URL, {
            method: "GET",
            signal,
            headers: {
              authorization: `Bearer ${args.accessToken}`,
              "chatgpt-account-id": args.accountId,
              originator: CODEX_ORIGINATOR,
              "user-agent": CODEX_USER_AGENT,
            },
          }),
          [200],
        ),
      );
      if (!acceptedResponse.ok) {
        const error = acceptedResponse.error;
        if (error instanceof HttpStatusError) {
          throw createCodexUsageRequestError(error.status);
        }
        throw error;
      }
      // Relative resets belong to the usage response. Credit details and
      // response body reads can finish after a quota window has reset.
      return { response: acceptedResponse.value, receivedAtMs: now() };
    })(),
    args.readResetCreditExpiry(args, detailsSignal),
  ]).finally(() => {
    detailsWaiter.abort(new Error("Codex usage metadata read settled"));
  });

  const parsed = codexUsageResponseSchema.safeParse(await response.json());
  if (!parsed.success) {
    throw new Error("Codex usage response shape unrecognized");
  }

  signal.throwIfAborted();
  const primary = parseCodexWindow(
    parsed.data.rate_limit?.primary_window,
    receivedAtMs,
  );
  const secondary = parseCodexWindow(
    parsed.data.rate_limit?.secondary_window,
    receivedAtMs,
  );
  const resetWindow = chooseSubscriptionResetWindow(
    primary.reset,
    secondary.reset,
  );
  const expiry = resetCreditExpiry();
  return {
    accountEmail: extractCodexAccountEmailFromIdToken(args.idToken),
    planType: nonEmptyString(parsed.data.plan_type),
    workspaceName: workspaceNameFromUsage(parsed.data),
    subscriptionResetPeriod: resetWindow?.period ?? null,
    subscriptionNextResetAt: resetWindow?.nextResetAt ?? null,
    subscriptionUsage: subscriptionUsageFromRateLimit(
      primary.usage,
      secondary.usage,
    ),
    subscriptionCredits: subscriptionCreditsFromUsage(parsed.data.credits),
    subscriptionResetCredits:
      parsed.data.rate_limit_reset_credits?.available_count ?? null,
    subscriptionResetCreditsNextExpiresAt: expiry?.expiresAt ?? null,
    resetCreditExpiryTrustedUntilMs: expiry?.trustedUntil,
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
  const response = await accept(
    fetch(CHATGPT_RESET_CREDITS_CONSUME_URL, {
      method: "POST",
      headers: {
        authorization: `Bearer ${args.accessToken}`,
        "chatgpt-account-id": args.accountId,
        "content-type": "application/json",
        originator: CODEX_ORIGINATOR,
        "user-agent": CODEX_USER_AGENT,
      },
      body: JSON.stringify({
        redeem_request_id: args.idempotencyKey,
      }),
    }),
    [200],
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
