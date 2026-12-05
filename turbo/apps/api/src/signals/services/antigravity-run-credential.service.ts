import { command } from "ccstate";
import { and, eq, inArray, isNull } from "drizzle-orm";
import { literal, number, object, string } from "zod";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";

import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { settle } from "../utils";
import {
  ANTIGRAVITY_TOKEN_URL,
  antigravityOAuthClient,
} from "./antigravity-oauth-client";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  matchingPersonalSubscriptionAccountCiphertexts,
  personalSubscriptionAccountCiphertextsFromRows,
  personalSubscriptionAccountCiphertextsReadPlan,
  personalSubscriptionCredentialValues,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";

type AntigravityAccountUnavailableReason = "reconnect_required" | "missing";

export class AntigravityAccountUnavailable extends Error {
  readonly reason: AntigravityAccountUnavailableReason;
  readonly lastRefreshErrorCode?: string | null;

  constructor(
    reason: AntigravityAccountUnavailableReason,
    lastRefreshErrorCode?: string | null,
  ) {
    super("The Google AI account is unavailable. Connect it again.");
    this.reason = reason;
    this.lastRefreshErrorCode = lastRefreshErrorCode;
  }
}

const REFRESH_TOKEN_SECRET = "ANTIGRAVITY_REFRESH_TOKEN";

const refreshResponseSchema = object({
  access_token: string().min(1),
  expires_in: number().positive(),
});
const rejectedGrantSchema = object({ error: literal("invalid_grant") });

/**
 * Exchange the stored refresh token for a fresh access token. Google keeps the
 * refresh token valid across refreshes, so the stored value is not rotated.
 */
async function refreshAccessToken(refreshToken: string, signal: AbortSignal) {
  const client = antigravityOAuthClient();
  if (!client) {
    throw new Error("Google AI sign-in is not configured");
  }
  const response = await fetch(ANTIGRAVITY_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      client_id: client.clientId,
      client_secret: client.clientSecret,
      grant_type: "refresh_token",
      refresh_token: refreshToken,
    }),
    signal,
  });
  if (!response.ok) {
    if (response.status === 400) {
      const body = await settle(response.json(), signal);
      const rejected = rejectedGrantSchema.safeParse(
        body.ok ? body.value : null,
      );
      if (rejected.success) {
        return { ok: false, errorCode: rejected.data.error } as const;
      }
    }
    throw new Error(
      `Google AI access token refresh failed with status ${response.status}`,
    );
  }
  const parsed = refreshResponseSchema.safeParse(await response.json());
  if (!parsed.success) {
    throw new Error("Google returned an unrecognized token refresh response");
  }
  return { ok: true, data: parsed.data } as const;
}

/**
 * Refresh the member's stored Google AI grant into a fresh access token. The
 * value stays in process memory; callers must not persist it.
 */
export const refreshAntigravityAccessToken$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly prefetchedCiphertexts?: PersonalSubscriptionAccountCiphertexts | null;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly accessToken: string;
    readonly expiry: Date;
  }> => {
    const ciphertexts =
      args.prefetchedCiphertexts !== undefined
        ? matchingPersonalSubscriptionAccountCiphertexts(
            args.prefetchedCiphertexts,
            {
              orgId: args.orgId,
              userId: args.userId,
              type: "antigravity",
              sourceId: args.accountId,
            },
          )
        : await (async () => {
            const plan = personalSubscriptionAccountCiphertextsReadPlan({
              orgId: args.orgId,
              userId: args.userId,
              type: "antigravity",
              sourceId: args.accountId,
            });
            const rows = await get(db$)
              .select(plan.columns)
              .from(plan.from)
              .leftJoin(plan.join.table, plan.join.on)
              .where(plan.where);
            signal.throwIfAborted();
            return personalSubscriptionAccountCiphertextsFromRows(rows);
          })();
    if (ciphertexts?.account.needsReconnect) {
      throw new AntigravityAccountUnavailable(
        "reconnect_required",
        ciphertexts.account.lastRefreshErrorCode,
      );
    }
    const secret = ciphertexts?.secrets.find((row) => {
      return row.name === REFRESH_TOKEN_SECRET;
    });
    if (!ciphertexts || !secret) {
      throw new AntigravityAccountUnavailable("missing");
    }
    const values = await personalSubscriptionCredentialValues(
      [secret],
      args.featureSwitchContext,
    );
    signal.throwIfAborted();
    const refreshToken = values.get(REFRESH_TOKEN_SECRET);
    if (!refreshToken) {
      throw new AntigravityAccountUnavailable("missing");
    }
    const startedAt = nowDate().getTime();
    const refreshed = await refreshAccessToken(refreshToken, signal);
    signal.throwIfAborted();
    if (!refreshed.ok) {
      const db = set(writeDb$);
      // Match the grant that was rejected. Lock the account before its secret,
      // in the same order as reconnect, so usage writes cannot mask a rejection.
      const account = db.$with("rejected_google_grant_account").as(
        db
          .select({ id: modelProviderAccounts.id })
          .from(modelProviderAccounts)
          .where(
            and(
              eq(modelProviderAccounts.id, args.accountId),
              eq(modelProviderAccounts.orgId, args.orgId),
              eq(modelProviderAccounts.userId, args.userId),
              eq(modelProviderAccounts.type, "antigravity"),
              isNull(modelProviderAccounts.disconnectedAt),
            ),
          )
          .for("no key update"),
      );
      const matchingGrant = db
        .select({
          accountId: modelProviderAccountSecrets.modelProviderAccountId,
        })
        .from(modelProviderAccountSecrets)
        .innerJoin(
          account,
          eq(modelProviderAccountSecrets.modelProviderAccountId, account.id),
        )
        .where(
          and(
            eq(modelProviderAccountSecrets.name, secret.name),
            eq(
              modelProviderAccountSecrets.encryptedValue,
              secret.encryptedValue,
            ),
          ),
        )
        .for("share", { of: modelProviderAccountSecrets });
      const [marked] = await db
        .with(account)
        .update(modelProviderAccounts)
        .set({
          needsReconnect: true,
          lastRefreshErrorCode: refreshed.errorCode,
          updatedAt: nowDate(),
        })
        .where(inArray(modelProviderAccounts.id, matchingGrant))
        .returning({ id: modelProviderAccounts.id });
      signal.throwIfAborted();
      if (!marked) {
        throw new Error("The Google AI account changed during token refresh");
      }
      await publishPersonalModelProvidersChangedSafely(args.userId);
      signal.throwIfAborted();
      throw new AntigravityAccountUnavailable(
        "reconnect_required",
        refreshed.errorCode,
      );
    }
    return {
      accessToken: refreshed.data.access_token,
      expiry: new Date(startedAt + refreshed.data.expires_in * 1000),
    };
  },
);
