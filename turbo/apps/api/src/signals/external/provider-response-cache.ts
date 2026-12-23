import type { ProviderResponseCacheValue } from "@okouai/db/jsonb-contracts/provider-response-cache";
import { providerResponseCache } from "@okouai/db/schema/provider-response-cache";
import { command } from "ccstate";
import { and, eq, gt, lt, lte } from "drizzle-orm";
import { object, string } from "zod";

import { nowDate } from "../../lib/time";
import {
  decryptSecretValue,
  encryptSecretValue,
} from "../services/crypto.utils";
import { db$, writeDb$ } from "./db";

/** The unexpired provider response stored under `key`; callers validate it. */
export const readProviderResponse$ = command(
  async ({ get }, key: string, signal: AbortSignal): Promise<unknown> => {
    const [row] = await get(db$)
      .select({ value: providerResponseCache.value })
      .from(providerResponseCache)
      .where(
        and(
          eq(providerResponseCache.key, key),
          gt(providerResponseCache.expiresAt, nowDate()),
        ),
      );
    signal.throwIfAborted();
    return row?.value;
  },
);

/** Overlapping requests may each store a response; the longest-lived one stays. */
export const storeProviderResponse$ = command(
  async (
    { set },
    entry: {
      readonly key: string;
      readonly value: ProviderResponseCacheValue;
      readonly expiresAt: Date;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { key, value, expiresAt } = entry;
    await set(writeDb$)
      .insert(providerResponseCache)
      .values({ key, value, expiresAt })
      .onConflictDoUpdate({
        target: providerResponseCache.key,
        set: { value, expiresAt },
        setWhere: lt(providerResponseCache.expiresAt, expiresAt),
      });
    signal.throwIfAborted();
  },
);

/**
 * Tokens shared by the devices of one delivery, so that a fan-out obtains each
 * token once. The delivery creates it and drops it; it never outlives a request.
 */
export type DeliveryTokens = Map<string, Promise<string>>;

export function deliveryToken(
  tokens: DeliveryTokens,
  key: string,
  load: () => Promise<string>,
): Promise<string> {
  const shared = tokens.get(key);
  if (shared) {
    return shared;
  }
  const loading = load();
  tokens.set(key, loading);
  return loading;
}

const storedTokenSchema = object({ encryptedToken: string() });

export const readProviderToken$ = command(
  async (
    { set },
    key: string,
    signal: AbortSignal,
  ): Promise<string | undefined> => {
    const stored = storedTokenSchema.safeParse(
      await set(readProviderResponse$, key, signal),
    );
    return stored.success
      ? decryptSecretValue(stored.data.encryptedToken)
      : undefined;
  },
);

export const storeProviderToken$ = command(
  async (
    { set },
    entry: {
      readonly key: string;
      readonly token: string;
      readonly expiresAt: Date;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      storeProviderResponse$,
      {
        key: entry.key,
        value: { encryptedToken: encryptSecretValue(entry.token) },
        expiresAt: entry.expiresAt,
      },
      signal,
    );
  },
);

/**
 * APNs rate-limits changes of authorization on a connection. Concurrent
 * signers may prepare candidates, but only the first published token may
 * be sent until it expires. A conflicting insert can see a row outside its
 * statement snapshot, so read the winner in a fresh statement.
 */
export const publishApnsToken$ = command(
  async (
    { set },
    entry: {
      readonly key: string;
      readonly token: string;
      readonly expiresAt: Date;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const { key, token, expiresAt } = entry;
    const value = { encryptedToken: encryptSecretValue(token) };
    const [published] = await set(writeDb$)
      .insert(providerResponseCache)
      .values({ key, value, expiresAt })
      .onConflictDoUpdate({
        target: providerResponseCache.key,
        set: { value, expiresAt },
        setWhere: lte(providerResponseCache.expiresAt, nowDate()),
      })
      .returning({ key: providerResponseCache.key });
    signal.throwIfAborted();
    if (published) {
      return token;
    }
    const winner = await set(readProviderToken$, key, signal);
    if (winner === undefined) {
      throw new Error(
        "APNs provider token unavailable after concurrent refresh",
      );
    }
    return winner;
  },
);
