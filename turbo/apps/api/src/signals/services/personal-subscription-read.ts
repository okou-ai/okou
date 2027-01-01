import { grokUsageAt } from "@okouai/api-contracts/contracts/grok-usage";
import type { GrokAccount } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { command } from "ccstate";
import type { ModelProviderListResponse } from "@okouai/api-contracts/contracts/model-providers";
import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import { db$ } from "../external/db";
import { now } from "../../lib/time";
import { usageColumns, visibleUsage } from "./subscription-usage-storage";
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
  ): Promise<ModelProviderListResponse & { grokAccounts: GrokAccount[] }> => {
    const rows = await get(db$)
      .select({ account: modelProviderAccounts, shared: usageColumns() })
      .from(modelProviderAccounts)
      .leftJoin(usage, visibleUsage())
      .where(connectedPersonalAccounts(request, request.accountId))
      .orderBy(...personalModelProviderAccountOrder());
    signal.throwIfAborted();
    const nowMs = now();
    return {
      grokAccounts: rows.flatMap(({ account, shared }) => {
        if (account.type !== "grok" || !account.externalAccountId) {
          return [];
        }
        return [
          {
            id: account.id,
            label: account.accountEmail ?? account.externalAccountId,
            isActive: account.isActive,
            needsReconnect: account.needsReconnect,
            planType: shared?.subscriptionUsageCache.planType ?? null,
            ...(shared?.subscriptionUsageCachedAt
              ? grokUsageAt(
                  {
                    period: shared.subscriptionResetPeriod,
                    usedPercent:
                      shared.subscriptionUsageCache.grokUsedPercent ?? null,
                    resetAt: shared.subscriptionNextResetAt,
                    observedAt: shared.subscriptionUsageCachedAt,
                  },
                  nowMs,
                )
              : { subscriptionUsage: null }),
          },
        ];
      }),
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
