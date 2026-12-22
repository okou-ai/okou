import { parseRetryAfterDeadline } from "../../lib/retry-after";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { createHash } from "node:crypto";
import { array, object, string } from "zod";

import { logger } from "../../lib/log";
import { singleton } from "../../lib/singleton";
import { now } from "../../lib/time";
import {
  awaitWithSignal,
  onRejection,
  settle,
  startUntrackedBestEffortCleanup,
} from "../utils";
import {
  CODEX_RESET_CREDITS_URL,
  codexCliHeaders,
} from "./subscription-usage-cli-requests";

interface CodexExpiryOwner {
  readonly orgId: string;
  readonly userId: string;
}

interface Credentials {
  readonly accessToken: string;
  readonly accountId: string;
}

interface Flight {
  readonly controller: AbortController;
  readonly promise: Promise<void>;
  waiters: number;
}

interface Entry {
  readonly ownerKey: string;
  readonly binding: string | null;
  credentialKey: string | undefined;
  accountKey: string | undefined;
  version: number;
  expiresAt: Date | null;
  trustedUntil: number;
  cooldownUntil: number;
  flight: Flight | undefined;
}

const TTL_MS = 5 * 60_000;
const COOLDOWN_MS = 60_000;
// Best-effort warm-instance LRU, including in-flight entries. Eviction aborts
// owned work and invalidates every outstanding reader; cold instances are independent.
const MAX_ENTRIES = 256;
const entries = singleton(() => {
  return new Map<string, Entry>();
});
const L = logger("codex-reset-credit-expiry.service");
const observation = singleton(() => {
  return {
    since: now(),
    counts: {
      cached: 0,
      coalesced: 0,
      cooldown: 0,
      success: 0,
      unauthorized: 0,
      rate_limited: 0,
      unavailable: 0,
      unexpected_failure: 0,
    },
  };
});

function record(outcome: keyof ReturnType<typeof observation>["counts"]): void {
  const summary = observation();
  summary.counts[outcome] = Math.min(
    Number.MAX_SAFE_INTEGER,
    summary.counts[outcome] + 1,
  );
  if (now() - summary.since >= COOLDOWN_MS) {
    // Demand-driven, at most one aggregate per minute per warm instance. Never
    // include owner keys, account IDs, credentials, or per-waiter log records.
    L.info("codex reset credit expiry outcomes", {
      windowMs: now() - summary.since,
      ...summary.counts,
    });
    observation.reset();
  }
}

function digest(parts: readonly unknown[]): string {
  return createHash("sha256").update(JSON.stringify(parts)).digest("hex");
}

function ownerKey(owner: CodexExpiryOwner): string {
  return digest([owner.orgId, owner.userId]);
}

function retireReaders(entry: Entry): void {
  entry.version += 1;
  const flight = entry.flight;
  entry.flight = undefined;
  // This is owned cache invalidation, not a caller AbortError.
  flight?.controller.abort(new Error("Codex expiry read invalidated"));
}

function invalidate(entry: Entry): void {
  retireReaders(entry);
  entry.expiresAt = null;
  entry.trustedUntil = 0;
  entry.cooldownUntil = 0;
}

export function invalidateCodexResetCreditExpiry(
  expiryOwner: CodexExpiryOwner,
  target: { readonly binding: string | null } | { readonly accountId: string },
): void {
  const owner = ownerKey(expiryOwner);
  const accountKey =
    "accountId" in target ? digest([target.accountId]) : undefined;
  for (const entry of entries().values()) {
    if (entry.ownerKey !== owner) {
      continue;
    }
    const matches =
      "binding" in target
        ? entry.binding === target.binding
        : entry.binding === null ||
          entry.binding === "connect" ||
          entry.accountKey === undefined ||
          entry.accountKey === accountKey;
    if (matches) {
      // Reconnect may replace the legacy slot, but must preserve another
      // concrete account's cached value and retained Retry-After deadline.
      invalidate(entry);
    }
  }
}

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

async function load(
  entry: Entry,
  args: Credentials,
  signal: AbortSignal,
): Promise<void> {
  const version = entry.version;
  const result = await settle(
    awaitWithSignal(fetchDetails(args, signal), signal),
  );
  if (entry.version !== version) {
    return;
  }
  const details = result.ok
    ? result.value
    : result.error instanceof HttpStatusError
      ? failedDetails("http_status", "HttpStatusError", result.error.status)
      : failedDetails("transport", readErrorClass(result.error));
  record(details.outcome);
  if (details.outcome === "success") {
    entry.expiresAt = details.expiresAt;
    entry.trustedUntil = now() + TTL_MS;
  } else if (details.outcome === "unexpected_failure") {
    L.warn("failed to read codex reset credit expiry", details.fields);
  } else {
    entry.cooldownUntil = details.cooldownUntil;
  }
}

/** Capture before credential resolution so invalidation also fences readers
 * still awaiting credentials. The returned accessor rechecks at serialization,
 * after the independent main usage GET/body may have finished much later. */
export function prepareCodexResetCreditExpiryRead(
  expiryOwner: CodexExpiryOwner,
  source:
    | "connect"
    | {
        readonly id: string;
        readonly subscriptionUsageCache: ModelProviderSubscriptionUsageCache | null;
      },
) {
  const binding = source === "connect" ? source : source.id;
  const owner = ownerKey(expiryOwner);
  const key = digest([owner, binding]);
  const cache = entries();
  let entry = cache.get(key);
  if (entry) {
    cache.delete(key);
    if (source !== "connect") {
      // Only the winning account read gets here. Any older reader has lost
      // its claim, even if it is still resolving credentials or fetching details.
      retireReaders(entry);
      const snapshot = source.subscriptionUsageCache;
      // A zero count or reset on any instance can revoke a cached date.
      // Keep the independent Retry-After deadline when discarding it.
      if (
        entry.expiresAt &&
        entry.expiresAt.toISOString() !==
          snapshot?.subscriptionResetCreditsNextExpiresAt
      ) {
        entry.expiresAt = null;
        entry.trustedUntil = 0;
      }
    }
  } else {
    if (cache.size >= MAX_ENTRIES) {
      const oldest = cache.entries().next().value;
      if (oldest) {
        invalidate(oldest[1]);
        cache.delete(oldest[0]);
      }
    }
    entry = {
      ownerKey: owner,
      binding,
      credentialKey: undefined,
      accountKey: undefined,
      version: 0,
      expiresAt: null,
      trustedUntil: 0,
      cooldownUntil: 0,
      flight: undefined,
    };
  }
  cache.set(key, entry);
  return readerForEntry(cache, key, entry);
}

function readerForEntry(cache: Map<string, Entry>, key: string, entry: Entry) {
  let version = entry.version;
  const current = () => {
    return cache.get(key) === entry && entry.version === version;
  };
  const value = () => {
    return current() &&
      entry.trustedUntil > now() &&
      entry.expiresAt &&
      entry.expiresAt.getTime() > now()
      ? entry.expiresAt
      : null;
  };
  return async (args: Credentials, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!current()) {
      return value;
    }
    const credentialKey = digest([args.accountId, args.accessToken]);
    if (entry.credentialKey !== credentialKey) {
      if (entry.credentialKey !== undefined) {
        invalidate(entry);
        version = entry.version;
      }
      entry.credentialKey = credentialKey;
      entry.accountKey = digest([args.accountId]);
    }
    if (entry.cooldownUntil > now()) {
      record("cooldown");
      return value;
    }
    if (entry.trustedUntil > now()) {
      record("cached");
      return value;
    }
    let flight = entry.flight;
    if (flight) {
      record("coalesced");
    } else {
      const controller = new AbortController();
      flight = {
        controller,
        waiters: 0,
        promise: load(entry, args, controller.signal).finally(() => {
          if (entry.flight?.controller === controller) {
            entry.flight = undefined;
          }
        }),
      };
      entry.flight = flight;
    }
    const ownedFlight = flight;
    ownedFlight.waiters += 1;
    const leave = async () => {
      ownedFlight.waiters -= 1;
      if (ownedFlight.waiters === 0 && entry.flight === ownedFlight) {
        invalidate(entry);
        await ownedFlight.promise;
      }
    };
    await onRejection(awaitWithSignal(ownedFlight.promise, signal), leave);
    await leave();
    signal.throwIfAborted();
    return value;
  };
}
