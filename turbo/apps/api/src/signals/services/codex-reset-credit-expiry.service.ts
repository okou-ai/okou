import { parseRetryAfterDeadline } from "../../lib/retry-after";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { array, object, string } from "zod";

import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { onRejection, settle, startUntrackedBestEffortCleanup } from "../utils";
import {
  CODEX_RESET_CREDITS_URL,
  codexCliHeaders,
} from "./subscription-usage-cli-requests";

interface Credentials {
  readonly accessToken: string;
  readonly accountId: string;
}

/** The expiry read's part of an account's stored usage snapshot. */
export interface CodexResetCreditExpiryRead {
  readonly nextExpiresAt: Date | null;
  /** The stored expiry answers reads until this deadline. */
  readonly trustedUntilMs?: number;
  /** The provider must not be asked again before this deadline. */
  readonly retryAfterMs?: number;
}

const TTL_MS = 5 * 60_000;
const COOLDOWN_MS = 60_000;
const L = logger("codex-reset-credit-expiry.service");

function retryAfterDeadline(value: string | null): number {
  const current = now();
  const deadline = parseRetryAfterDeadline(value, current);
  return deadline !== undefined && deadline > current
    ? deadline
    : current + COOLDOWN_MS;
}

const detailsSchema = object({
  credits: array(
    object({
      status: string().nullable().optional(),
      expires_at: string().nullable().optional(),
    }),
  )
    .nullable()
    .optional(),
});

function extractEarliestFutureResetCreditExpiry(
  credits:
    | readonly {
        readonly status?: string | null;
        readonly expires_at?: string | null;
      }[]
    | null
    | undefined,
  nowMs: number,
): Date | null {
  let expiresAt: Date | null = null;
  for (const credit of credits ?? []) {
    if (credit.status !== "available" || !credit.expires_at) {
      continue;
    }
    const candidate = new Date(credit.expires_at);
    if (
      !Number.isNaN(candidate.getTime()) &&
      candidate.getTime() > nowMs &&
      (!expiresAt || candidate < expiresAt)
    ) {
      expiresAt = candidate;
    }
  }
  return expiresAt;
}

// Error names and messages can include provider data. Only emit fixed labels.
function readErrorClass(error: unknown) {
  if (error instanceof TypeError) {
    return "TypeError";
  }
  if (error instanceof DOMException) {
    return "DOMException";
  }
  return error instanceof Error ? "Error" : "unknown";
}

function failedDetails(
  failureStage:
    "transport" | "http_status" | "body_read" | "json_parse" | "schema",
  errorClass: string,
  httpStatus?: number,
) {
  return {
    outcome: "unexpected_failure" as const,
    fields: { failureStage, errorClass, httpStatus },
  };
}

async function fetchDetails(args: Credentials, signal: AbortSignal) {
  const response = await onRejection(
    accept(
      fetch(CODEX_RESET_CREDITS_URL, {
        method: "GET",
        signal,
        headers: codexCliHeaders(args),
      }),
      [200, 401, 429, 503],
    ),
    (error) => {
      if (error instanceof HttpStatusError && error.response.body) {
        startUntrackedBestEffortCleanup(error.response.body.cancel());
      }
    },
  );
  if (response.status === 401) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    return {
      outcome: "unauthorized" as const,
      cooldownUntil: now() + COOLDOWN_MS,
    };
  }
  if (response.status === 429) {
    const retryAfter = response.headers.get("retry-after");
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    return {
      outcome: "rate_limited" as const,
      cooldownUntil: retryAfterDeadline(retryAfter),
    };
  }
  if (response.status === 503) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    return {
      outcome: "unavailable" as const,
      cooldownUntil: now() + COOLDOWN_MS,
    };
  }
  const body = await settle(response.json());
  if (!body.ok) {
    return body.error instanceof SyntaxError
      ? failedDetails("json_parse", "SyntaxError", response.status)
      : failedDetails("body_read", readErrorClass(body.error), response.status);
  }
  const parsed = detailsSchema.safeParse(body.value);
  if (!parsed.success) {
    return failedDetails("schema", "ZodError", response.status);
  }
  return {
    outcome: "success" as const,
    expiresAt: extractEarliestFutureResetCreditExpiry(
      parsed.data.credits,
      now(),
    ),
  };
}

function trustedExpiry(
  cache: ModelProviderSubscriptionUsageCache | null,
): Date | null {
  const stored = cache?.subscriptionResetCreditsNextExpiresAt;
  return stored && (cache?.resetCreditExpiryTrustedUntilMs ?? 0) > now()
    ? new Date(stored)
    : null;
}

/**
 * Reuses the account's stored expiry and provider deadline before asking the
 * provider. A connecting account has no row yet and passes `null`. A failed
 * read never fails the usage read it accompanies.
 */
export async function readCodexResetCreditExpiry(
  args: Credentials,
  cache: ModelProviderSubscriptionUsageCache | null,
  signal: AbortSignal,
): Promise<CodexResetCreditExpiryRead> {
  const stored = {
    trustedUntilMs: cache?.resetCreditExpiryTrustedUntilMs,
    retryAfterMs: cache?.resetCreditExpiryRetryAfterMs,
  };
  if (
    (stored.retryAfterMs ?? 0) > now() ||
    (stored.trustedUntilMs ?? 0) > now()
  ) {
    return { ...stored, nextExpiresAt: trustedExpiry(cache) };
  }
  const result = await settle(fetchDetails(args, signal), signal);
  const details = result.ok
    ? result.value
    : result.error instanceof HttpStatusError
      ? failedDetails("http_status", "HttpStatusError", result.error.status)
      : failedDetails("transport", readErrorClass(result.error));
  if (details.outcome === "unexpected_failure") {
    L.warn("failed to read codex reset credit expiry", details.fields);
    return { nextExpiresAt: null };
  }
  L.info("codex reset credit expiry read", { outcome: details.outcome });
  return details.outcome === "success"
    ? {
        nextExpiresAt: details.expiresAt,
        trustedUntilMs: now() + TTL_MS,
      }
    : { nextExpiresAt: null, retryAfterMs: details.cooldownUntil };
}
