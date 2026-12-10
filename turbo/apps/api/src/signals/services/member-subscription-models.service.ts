import {
  reasoningEffortSchema,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { modelRoutes } from "@okouai/db/schema/model-route";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { runModelCatalog } from "@okouai/db/schema/run-model-catalog";
import { command, computed, type Computed } from "ccstate";
import { and, asc, eq, inArray, isNull } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  memberModelRouteContext,
  type MemberModelRouteContext,
  type MemberModelRouteIdentity,
} from "./effective-model-route.service";
import { modelCatalog$, type ModelCatalog } from "./model-catalog.service";
import {
  subscriptionModelVisible,
  subscriptionModelServiceTiers,
} from "./subscription-model-access.service";
export type MemberSubscriptionModel = Readonly<{
  id: string;
  model: string;
  displayName: string;
  efforts: readonly ReasoningEffort[];
  serviceTier: string | null;
  ultrafastAvailable?: boolean;
  providerType: "claude-code-oauth-token" | "codex-oauth-token" | "antigravity";
  providerId: string | null;
  needsReconnect: boolean;
  createdAt: Date;
  updatedAt: Date;
}>;

export type MemberSubscriptionModelRoute = Pick<
  MemberSubscriptionModel,
  "model" | "providerType" | "providerId" | "needsReconnect" | "serviceTier"
>;

/** Routing needs no second catalog query once the request has captured it. */
export function memberSubscriptionModelRoutesFromCatalog(
  catalog: ModelCatalog,
  member: MemberModelRouteContext,
): readonly MemberSubscriptionModelRoute[] {
  return catalog.routes.flatMap((route) => {
    const subscription = member.subscriptions.find((candidate) => {
      return candidate.type === route.subscriptionType;
    });
    const model = catalog.byModel.get(route.model);
    if (
      !subscription ||
      !route.enabled ||
      !model ||
      model.replacedBy !== null
    ) {
      return [];
    }
    return [
      {
        model: route.model,
        providerType: subscription.type,
        providerId: subscription.providerId,
        needsReconnect: subscription.needsReconnect,
        serviceTier: route.serviceTiers.includes("priority")
          ? "priority"
          : null,
      },
    ];
  });
}

/** Membership-scoped catalog: no connected account, no subscription models. */
export function memberSubscriptionModels(
  member$: Computed<Promise<MemberModelRouteContext>>,
  switchContext$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<readonly MemberSubscriptionModel[]>> {
  return computed(async (get): Promise<readonly MemberSubscriptionModel[]> => {
    const member = await get(member$);
    const subscriptions = member.subscriptions;
    if (subscriptions.length === 0) {
      return [];
    }
    const modelAvailabilityEnabled = isFeatureEnabled(
      FeatureSwitchKey.SubscriptionModelAvailability,
      await get(switchContext$),
    );
    const db = get(db$);
    // Personal subscription routes live in the global catalog; replaced
    // models have no routes, and names and ordering come from the model row.
    const rows = await db
      .select({
        id: modelRoutes.id,
        model: modelRoutes.model,
        upstreamModel: modelRoutes.upstreamModel,
        subscriptionType: modelRoutes.subscriptionType,
        displayName: runModelCatalog.displayName,
        efforts: modelRoutes.efforts,
        serviceTiers: modelRoutes.serviceTiers,
        createdAt: modelRoutes.createdAt,
        updatedAt: modelRoutes.updatedAt,
      })
      .from(modelRoutes)
      .innerJoin(runModelCatalog, eq(modelRoutes.model, runModelCatalog.model))
      .where(
        and(
          eq(modelRoutes.enabled, true),
          isNull(runModelCatalog.replacedBy),
          inArray(
            modelRoutes.subscriptionType,
            subscriptions.map((subscription) => {
              return subscription.type;
            }),
          ),
        ),
      )
      .orderBy(asc(runModelCatalog.sortOrder), asc(modelRoutes.model));
    return rows.flatMap((row) => {
      const subscription = subscriptions.find((candidate) => {
        return candidate.type === row.subscriptionType;
      });
      // Retired catalog models are a reachable state; they simply stop listing.
      if (!subscription) {
        return [];
      }
      if (
        modelAvailabilityEnabled &&
        !subscriptionModelVisible(subscription, row.model, row.upstreamModel)
      ) {
        return [];
      }
      const serviceTiers = modelAvailabilityEnabled
        ? subscriptionModelServiceTiers(
            subscription,
            row.model,
            row.upstreamModel,
            row.serviceTiers,
          )
        : row.serviceTiers;
      const serviceTier = serviceTiers.includes("priority") ? "priority" : null;
      // The route row is the product authority for efforts and tiers; only
      // protocol facts are checked: the effort vocabulary, and Fast
      // (`priority`) exists only on the Codex protocol.
      if (
        row.efforts.some((effort) => {
          return !reasoningEffortSchema.safeParse(effort).success;
        }) ||
        (serviceTier === "priority" &&
          subscription.type !== "codex-oauth-token")
      ) {
        throw new Error(
          `Invalid subscription model catalog row ${row.subscriptionType}/${row.model}`,
        );
      }
      return [
        {
          id: row.id,
          model: row.model,
          displayName: row.displayName,
          efforts: row.efforts.map((effort) => {
            return reasoningEffortSchema.parse(effort);
          }),
          serviceTier,
          ultrafastAvailable:
            subscription.type === "codex-oauth-token" &&
            serviceTiers.includes("ultrafast"),
          providerType: subscription.type,
          providerId: subscription.providerId,
          needsReconnect: subscription.needsReconnect,
          createdAt: row.createdAt,
          updatedAt: row.updatedAt,
        },
      ];
    });
  });
}

/**
 * A disconnected subscription stops backing a member's selection. Return that
 * member to Auto when no remaining subscription still offers the saved model.
 */
export function resetDisconnectedMemberModelSelection(
  identity$: Computed<
    MemberModelRouteIdentity | Promise<MemberModelRouteIdentity>
  >,
) {
  const member$ = memberModelRouteContext(identity$);
  const remaining$ = computed(async (get) => {
    const [catalog, member] = await Promise.all([
      get(modelCatalog$),
      get(member$),
    ]);
    return memberSubscriptionModelRoutesFromCatalog(catalog, member);
  });
  const selectedModel$ = computed(async (get) => {
    const { orgId, userId } = await get(identity$);
    const [member] = await get(db$)
      .select({ selectedModel: orgMembersMetadata.selectedModel })
      .from(orgMembersMetadata)
      .where(
        and(
          eq(orgMembersMetadata.orgId, orgId),
          eq(orgMembersMetadata.userId, userId),
        ),
      )
      .limit(1);
    return member?.selectedModel;
  });

  // Finish selection repair after disconnection before the caller's abort check.
  return command(async ({ get, set }): Promise<void> => {
    const { orgId, userId } = await get(identity$);
    const selectedModel = await get(selectedModel$);
    if (!selectedModel) {
      return;
    }
    const remaining = await get(remaining$);
    if (
      remaining.some((entry) => {
        return entry.model === selectedModel;
      })
    ) {
      return;
    }
    await set(writeDb$)
      .update(orgMembersMetadata)
      .set({
        selectedModel: AUTO_SELECTED_MODEL,
        serviceTier: null,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(orgMembersMetadata.orgId, orgId),
          eq(orgMembersMetadata.userId, userId),
          eq(orgMembersMetadata.selectedModel, selectedModel),
        ),
      );
  });
}
