import { parseRetryAfterDeadline } from "../../lib/retry-after";
import { accept } from "@okouai/connectors/accept";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { createHash } from "node:crypto";
import { array, object, string } from "zod";

import { logger } from "../../lib/log";
import { singleton } from "../../lib/singleton";
import { now } from "../../lib/time";
import { awaitWithSignal, onRejection, safeJsonParse, settle } from "../utils";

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

const DETAILS_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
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

export function parseCodexResetCreditDetailsJson(
  rawJson: string,
  nowMs: number = now(),
):
  | { readonly ok: true; readonly expiresAt: Date | null }
  | { readonly ok: false } {
  const raw = safeJsonParse(rawJson);
  const parsed = detailsSchema.safeParse(raw);
  if (!parsed.success) {
    return { ok: false };
  }
  return {
    ok: true,
    expiresAt: extractEarliestFutureResetCreditExpiry(
      parsed.data.credits,
      nowMs,
    ),
  };
}

async function fetchDetails(args: Credentials, signal: AbortSignal) {
  const response = await accept(
    fetch(DETAILS_URL, {
      method: "GET",
      signal,
      headers: {
        authorization: `Bearer ${args.accessToken}`,
        "chatgpt-account-id": args.accountId,
        originator: "codex_cli_rs",
        "user-agent": "codex_cli_rs/0.0.0",
      },
    }),
    [200, 401, 429, 503],
  );
  if (response.status === 401) {
    return {
      outcome: "unauthorized" as const,
      cooldownUntil: now() + COOLDOWN_MS,
    };
  }
  if (response.status === 429) {
    return {
      outcome: "rate_limited" as const,
      cooldownUntil: retryAfterDeadline(response.headers.get("retry-after")),
    };
  }
  if (response.status === 503) {
    return {
      outcome: "unavailable" as const,
      cooldownUntil: now() + COOLDOWN_MS,
    };
  }
  const parsed = detailsSchema.safeParse(await response.json());
  if (!parsed.success) {
    throw new Error("Codex reset credit details response shape unrecognized");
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
  if (result.ok) {
    record(result.value.outcome);
    if (result.value.outcome === "success") {
      entry.expiresAt = result.value.expiresAt;
      entry.trustedUntil = now() + TTL_MS;
    } else {
      entry.cooldownUntil = result.value.cooldownUntil;
    }
  } else {
    record("unexpected_failure");
    L.warn("failed to read codex reset credit expiry", { error: result.error });
  }
}

function acquireEntry(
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
  return { cache, key, entry };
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
  const { cache, key, entry } = acquireEntry(expiryOwner, source);
  return readerForEntry(cache, key, entry);
}

interface EphemeralResetCreditDetailsObservation {
  readonly status: number | null;
  readonly retryAfterSeconds?: number;
}

interface EphemeralResetCreditAfterDispatchInput {
  readonly excludeDetails: boolean;
  readonly availableCount?: number | null;
  readonly egressObservation?: EphemeralResetCreditDetailsObservation | null;
  readonly detailsObserved?: boolean;
  readonly committedExpiresAt?: string | null;
}

function parseFutureExpiry(value: string | null | undefined): Date | null {
  if (!value) {
    return null;
  }
  const parsed = new Date(value);
  return !Number.isNaN(parsed.getTime()) && parsed.getTime() > now()
    ? parsed
    : null;
}

function applyNonOkDetailsObservation(
  entry: Entry,
  observation: EphemeralResetCreditDetailsObservation,
): boolean {
  if (observation.status === 200) {
    return false;
  }
  if (observation.status === 429) {
    const retryMs =
      observation.retryAfterSeconds !== undefined &&
      observation.retryAfterSeconds > 0
        ? observation.retryAfterSeconds * 1000
        : COOLDOWN_MS;
    entry.cooldownUntil = now() + retryMs;
    record("rate_limited");
    return true;
  }
  if (observation.status === 503 || observation.status === 401) {
    entry.cooldownUntil = now() + COOLDOWN_MS;
    record(observation.status === 503 ? "unavailable" : "unauthorized");
    return true;
  }
  record("unexpected_failure");
  return true;
}

function createEntrySession(
  cache: Map<string, Entry>,
  key: string,
  entry: Entry,
) {
  let version = entry.version;
  const current = () => {
    return cache.get(key) === entry && entry.version === version;
  };
  const cachedValue = () => {
    return current() &&
      entry.trustedUntil > now() &&
      entry.expiresAt &&
      entry.expiresAt.getTime() > now()
      ? entry.expiresAt
      : null;
  };
  const syncCredentials = (args: Credentials) => {
    const credentialKey = digest([args.accountId, args.accessToken]);
    if (entry.credentialKey !== credentialKey) {
      if (entry.credentialKey !== undefined) {
        invalidate(entry);
        version = entry.version;
      }
      entry.credentialKey = credentialKey;
      entry.accountKey = digest([args.accountId]);
    }
  };
  return { current, cachedValue, syncCredentials };
}

/** Coordinate warm-instance reset-credit expiry caching and upstream cooldowns
 * across EphemeralTask launches for one winning DB-claimed Codex account read. */
export function prepareCodexEphemeralResetCreditExpiry(
  expiryOwner: CodexExpiryOwner,
  account: {
    readonly id: string;
    readonly subscriptionUsageCache: ModelProviderSubscriptionUsageCache | null;
  },
) {
  const { cache, key, entry } = acquireEntry(expiryOwner, account);
  const { current, cachedValue, syncCredentials } = createEntrySession(
    cache,
    key,
    entry,
  );

  return {
    beforeDispatch(args: Credentials): { readonly excludeDetails: boolean } {
      if (!current()) {
        return { excludeDetails: true };
      }
      syncCredentials(args);
      const nowMs = now();
      if (entry.cooldownUntil > nowMs) {
        record("cooldown");
        return { excludeDetails: true };
      }
      if (
        entry.trustedUntil > nowMs &&
        (entry.expiresAt === null || entry.expiresAt.getTime() > nowMs)
      ) {
        record("cached");
        return { excludeDetails: true };
      }
      return { excludeDetails: false };
    },

    afterDispatch(input: EphemeralResetCreditAfterDispatchInput): Date | null {
      if (!current()) {
        return null;
      }
      if (input.availableCount === 0) {
        entry.expiresAt = null;
        entry.trustedUntil = 0;
      }
      const observation = input.egressObservation;
      if (observation && applyNonOkDetailsObservation(entry, observation)) {
        return null;
      }
      if (input.availableCount === 0) {
        if (observation?.status === 200) {
          record(input.detailsObserved ? "success" : "unexpected_failure");
        }
        return null;
      }
      if (input.excludeDetails) {
        return cachedValue();
      }
      if (input.detailsObserved) {
        entry.expiresAt = parseFutureExpiry(input.committedExpiresAt);
        entry.trustedUntil = now() + TTL_MS;
        record("success");
        return entry.expiresAt;
      }
      if (observation || (input.availableCount ?? 0) > 0) {
        record("unexpected_failure");
      }
      return null;
    },
  };
}

function readerForEntry(cache: Map<string, Entry>, key: string, entry: Entry) {
  const {
    current,
    cachedValue: value,
    syncCredentials,
  } = createEntrySession(cache, key, entry);
  return async (args: Credentials, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!current()) {
      return value;
    }
    syncCredentials(args);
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
