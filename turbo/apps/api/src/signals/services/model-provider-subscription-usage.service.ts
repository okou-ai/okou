import { command } from "ccstate";
import type { ModelProviderListResponse } from "@okouai/api-contracts/contracts/model-providers";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq, isNull, sql } from "drizzle-orm";

import { notFound } from "../../lib/error";
import { now, nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely$ } from "../external/realtime";
import { settleIncludingAbort } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import {
  consumeCodexRateLimitResetCredit,
  type CodexRateLimitResetCreditOutcome,
} from "./codex-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import {
  connectedPersonalAccounts,
  isPersonalSubscriptionProviderType,
  personalModelProviderAccountOrder,
} from "./model-provider-account.service";
import {
  storedSubscription,
  subscriptionResponse,
} from "./subscription-usage-cache";

export const readPersonalSubscriptions$ = command(
  async (
    { get },
    request: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId?: string;
    },
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    const rows = await get(db$)
      .select()
      .from(modelProviderAccounts)
      .where(connectedPersonalAccounts(request, request.accountId))
      .orderBy(...personalModelProviderAccountOrder());
    signal.throwIfAborted();
    const nowMs = now();
    return {
      modelProviders: rows
        .filter((row) => {
          return isPersonalSubscriptionProviderType(row.type);
        })
        .map((row) => {
          return subscriptionResponse(storedSubscription(row), nowMs);
        }),
    };
  },
);

type NotFoundResponse = ReturnType<typeof notFound>;

export const consumePersonalCodexRateLimitResetCredit$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly idempotencyKey: string;
      readonly modelProviderAccountId?: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly outcome: CodexRateLimitResetCreditOutcome;
      }
    | NotFoundResponse
  > => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const accessTokenResult = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: "codex-oauth-token",
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.userId,
          ...(args.modelProviderAccountId
            ? { sourceId: args.modelProviderAccountId }
            : {}),
          metadataKey: "codex-oauth-token",
        },
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessTokenResult.status === "unavailable") {
      if (!accessTokenResult.reconnectState) {
        return notFound("Resource not found");
      }
      throw new Error(
        "Codex access token unavailable for reset-credit request",
      );
    }

    const accountId = accessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const accessToken = accessTokenResult.values.get("CHATGPT_ACCESS_TOKEN");
    if (!accountId || !accessToken) {
      return notFound("Resource not found");
    }

    // A read can start during consumption. Even if the response is lost,
    // the provider may have reset the quota. Revoke that read and its expiry.
    const invalidateUsage = async () => {
      await set(writeDb$)
        .update(modelProviderAccounts)
        .set({
          subscriptionResetPeriod: null,
          subscriptionNextResetAt: null,
          // Retain automatic read limits from the current row across both updates.
          subscriptionUsageCache: sql`(
            SELECT jsonb_object_agg(key, value)
            FROM jsonb_each(${modelProviderAccounts.subscriptionUsageCache})
            WHERE key IN ('lastUsageRequestAtMs', 'usageRetryAfterMs', 'usageAuthRetryAfterMs')
          )`,
          subscriptionUsageCachedAt: null,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(modelProviderAccounts.orgId, args.orgId),
            eq(modelProviderAccounts.userId, args.userId),
            eq(modelProviderAccounts.type, "codex-oauth-token"),
            isNull(modelProviderAccounts.disconnectedAt),
            ...(args.modelProviderAccountId
              ? [eq(modelProviderAccounts.id, args.modelProviderAccountId)]
              : [eq(modelProviderAccounts.isActive, true)]),
          ),
        );
    };
    // Once sent, the reset is irreversible. Finish its cleanup before
    // propagating cancellation or the provider's error to the caller.
    const consumeAndInvalidate = async () => {
      const result = await settleIncludingAbort(
        consumeCodexRateLimitResetCredit(
          {
            accessToken,
            accountId,
            idempotencyKey: args.idempotencyKey,
          },
          signal,
        ),
      );
      await invalidateUsage();
      return result;
    };
    await invalidateUsage();
    signal.throwIfAborted();
    const result = await consumeAndInvalidate();
    signal.throwIfAborted();
    if (!result.ok) {
      throw result.error;
    }
    await set(publishPersonalModelProvidersChangedSafely$, args);
    signal.throwIfAborted();
    return result.value;
  },
);
