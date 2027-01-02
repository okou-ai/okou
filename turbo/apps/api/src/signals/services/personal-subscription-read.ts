import { command } from "ccstate";
import {
  isPersonalSubscriptionProviderType,
  type ModelProviderListResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import { db$ } from "../external/db";
import { now } from "../../lib/time";
import type { AuthTokenType } from "../../types/auth";
import { usageColumns, visibleUsage } from "./subscription-usage-storage";
import {
  connectedPersonalAccounts,
  personalModelProviderAccountOrder,
} from "./model-provider-account.service";
import { subscriptionResponse } from "./subscription-usage-snapshot";

// Response compatibility only. Each route authorizes its own operation first.
// Installed session clients still decode a closed set of providers.
export function supportsFullProviderSet(tokenType: AuthTokenType): boolean {
  return tokenType === "agent" || tokenType === "pat" || tokenType === "oauth";
}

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
