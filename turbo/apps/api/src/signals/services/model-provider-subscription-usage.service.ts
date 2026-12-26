import { command } from "ccstate";
import type { ModelProviderListResponse } from "@okouai/api-contracts/contracts/model-providers";
import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import { and, isNotNull, sql } from "drizzle-orm";

import {
  codexUsageKey,
  unchangedCodexMember,
  usageColumns,
  visibleUsage,
} from "./subscription-usage-storage";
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
import { subscriptionResponse } from "./subscription-usage-snapshot";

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
      .select({ account: modelProviderAccounts, shared: usageColumns() })
      .from(modelProviderAccounts)
      .leftJoin(usage, visibleUsage())
      .where(connectedPersonalAccounts(request, request.accountId))
      .orderBy(...personalModelProviderAccountOrder());
    signal.throwIfAborted();
    const nowMs = now();
    return {
      modelProviders: rows
        .filter(({ account }) => {
          return isPersonalSubscriptionProviderType(account.type);
        })
        .map(({ account, shared }) => {
          return subscriptionResponse(account, shared, nowMs);
        }),
    };
  },
);

type NotFoundResponse = ReturnType<typeof notFound>;

function preservedUsageCacheAfterReset() {
  const cache = usage.subscriptionUsageCache;
  return sql`jsonb_strip_nulls(jsonb_build_object(
    'lastUsageRequestAtMs', ${cache}->'lastUsageRequestAtMs',
    'usageRetryAfterMs', ${cache}->'usageRetryAfterMs',
    'planType', ${cache}->'planType',
    'workspaceName', ${cache}->'workspaceName',
    'profileObservedAtMs', ${cache}->'profileObservedAtMs'
  ))`;
}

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

    // Pin both invalidations to the binding that supplied the credential,
    // even if the caller switches accounts while the provider is responding.
    const key = codexUsageKey(accessTokenResult.account);
    const confirmed =
      accessTokenResult.account.subscriptionUsageCache?.codexWorkspaceConfirmed;
    const invalidateUsage = async () => {
      const invalidatedAt = nowDate();
      const db = set(writeDb$);
      // Fence delayed 401s only for the credential used for this reset.
      // Keep the binding -> usage write order used by Runner reports.
      const binding = db.$with("reset_binding").as(
        db
          .update(modelProviderAccounts)
          .set({ updatedAt: invalidatedAt })
          .where(
            and(
              connectedPersonalAccounts(args, accessTokenResult.account.id),
              unchangedCodexMember(accessTokenResult.account),
            ),
          )
          .returning({ updatedAt: modelProviderAccounts.updatedAt }),
      );
      await db
        .with(binding)
        .insert(usage)
        .values({
          ...key,
          subscriptionUsageCache: {},
          // Still invalidate the original key if the member disconnected in flight.
          invalidatedAt: sql`coalesce((select ${binding.updatedAt} from ${binding}), ${sql.param(invalidatedAt, usage.invalidatedAt)})`,
        })
        .onConflictDoUpdate({
          target: key.bindingId
            ? usage.bindingId
            : [usage.type, usage.externalAccountId, usage.accountEmail],
          targetWhere: key.bindingId
            ? undefined
            : isNotNull(usage.accountEmail),
          set: {
            subscriptionResetPeriod: null,
            subscriptionNextResetAt: null,
            subscriptionUsageCachedAt: null,
            invalidatedAt,
            subscriptionUsageCache: preservedUsageCacheAfterReset(),
          },
        });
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
      // An unconfirmed paste must not let a failed request clear someone
      // else's quota. A successful provider response confirms the request.
      if (confirmed || result.ok) {
        await invalidateUsage();
      }
      return result;
    };
    if (confirmed) {
      await invalidateUsage();
    }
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
