import {
  PERSONAL_SUBSCRIPTION_PROVIDER_TYPES,
  type PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { computed, type Computed } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";
import { db$ } from "../external/db";

interface PersonalCandidate {
  readonly type: PersonalSubscriptionProviderType;
  readonly providerId: string;
  readonly needsReconnect: boolean;
}

export interface MemberModelRouteContext {
  readonly subscriptions: readonly PersonalCandidate[];
}

export interface MemberModelRouteIdentity {
  readonly orgId: string;
  readonly userId: string;
}

/** Request-local metadata only.
 * Never call account list/capture, decrypt, or probe a provider here. A type is
 * a candidate only while its logical provider has a connected account. */
export function memberModelRouteContext(
  identity$: Computed<
    MemberModelRouteIdentity | Promise<MemberModelRouteIdentity>
  >,
): Computed<Promise<MemberModelRouteContext>> {
  return computed(async (get): Promise<MemberModelRouteContext> => {
    return get(activeMemberModelRoutes(await get(identity$)));
  });
}

export function activeMemberModelRoutes({
  orgId,
  userId,
}: MemberModelRouteIdentity) {
  return computed(async (get) => {
    const accounts = await get(db$)
      .select({
        type: modelProviderAccounts.type,
        providerId: modelProviderAccounts.modelProviderId,
        isActive: modelProviderAccounts.isActive,
        needsReconnect: modelProviderAccounts.needsReconnect,
      })
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.orgId, orgId),
          eq(modelProviderAccounts.userId, userId),
          eq(modelProviderAccounts.isActive, true),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      );
    return memberModelRouteContextFromAccounts(accounts);
  });
}

export function memberModelRouteContextFromAccounts(
  accounts: readonly {
    readonly type: string;
    readonly providerId: string;
    readonly isActive: boolean;
    readonly needsReconnect: boolean;
  }[],
): MemberModelRouteContext {
  return {
    subscriptions: PERSONAL_SUBSCRIPTION_PROVIDER_TYPES.flatMap((type) => {
      const active = accounts.find((account) => {
        return account.type === type && account.isActive;
      });
      return active
        ? [
            {
              type,
              providerId: active.providerId,
              needsReconnect: active.needsReconnect,
            },
          ]
        : [];
    }),
  };
}
