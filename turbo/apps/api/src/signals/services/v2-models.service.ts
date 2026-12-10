import {
  narrowRouteReasoningEfforts,
  reasoningEffortSchema,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { getModelRunOptions } from "@okouai/api-contracts/contracts/model-run-options";
import {
  subscriptionTypeToV2ModelProvider,
  type V2ModelItem,
  type V2ModelsResponse,
  type V2ModelTier,
} from "@okouai/api-contracts/contracts/models";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isPiExecutionRoute, piCatalogModel } from "@okouai/core/pi-execution";
import { command, type Computed } from "ccstate";

import {
  memberModelRouteContext,
  type MemberModelRouteIdentity,
  type MemberModelRouteContext,
} from "./effective-model-route.service";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import {
  modelCatalog$,
  type OrderedModelCatalog,
} from "./model-catalog.service";
import { loadOrgPlanCapabilities$ } from "./org-plan-entitlement-read.service";
import { userModelPreference } from "./user-data.service";
import {
  subscriptionModelVisible,
  subscriptionModelServiceTiers,
} from "./subscription-model-access.service";

type MemberSubscription = MemberModelRouteContext["subscriptions"][number];

interface SubscriptionProjectionOptions {
  readonly catalog: OrderedModelCatalog;
  readonly personalPlanRestricted: boolean;
  readonly ultrafastEnabled: boolean;
  readonly modelAvailabilityEnabled: boolean;
}

function resolveSubscriptionTiers(
  subscriptionType: MemberSubscription["type"],
  serviceTiers: readonly string[],
  ultrafastEnabled: boolean,
): V2ModelTier[] {
  if (subscriptionType !== "codex-oauth-token") {
    return [];
  }
  const tiers: V2ModelTier[] = [];
  if (serviceTiers.includes("priority")) {
    tiers.push("priority");
  }
  if (ultrafastEnabled && serviceTiers.includes("ultrafast")) {
    tiers.push("ultrafast");
  }
  return tiers;
}

function buildSubscriptionV2Model(
  row: OrderedModelCatalog["models"][number],
  route: OrderedModelCatalog["routes"][number],
  subscription: MemberSubscription,
  options: SubscriptionProjectionOptions,
): V2ModelItem {
  const parsedEfforts = route.efforts.map((effort) => {
    const parsed = reasoningEffortSchema.safeParse(effort);
    if (!parsed.success) {
      throw new Error(
        `Invalid subscription model catalog row ${subscription.type}/${row.model}`,
      );
    }
    return parsed.data;
  });
  if (
    route.serviceTiers.includes("priority") &&
    subscription.type !== "codex-oauth-token"
  ) {
    throw new Error(
      `Invalid subscription model catalog row ${subscription.type}/${row.model}`,
    );
  }

  const piExecution = isPiExecutionRoute({
    catalogModel: piCatalogModel(options.catalog, row.model),
    modelProviderType: route.providerType,
    runtimeProviderType: route.concreteProviderType,
    codexServiceTier: undefined,
  });
  const narrowedEfforts = narrowRouteReasoningEfforts({
    model: row.model,
    efforts: parsedEfforts,
    piExecution,
    runtimeProviderType: route.concreteProviderType,
  });
  const parsedDefaultEffort =
    route.defaultEffort !== null
      ? reasoningEffortSchema.safeParse(route.defaultEffort)
      : null;
  const defaultEffort =
    parsedDefaultEffort?.success &&
    narrowedEfforts.includes(parsedDefaultEffort.data)
      ? parsedDefaultEffort.data
      : undefined;

  const tiers = resolveSubscriptionTiers(
    subscription.type,
    options.modelAvailabilityEnabled
      ? subscriptionModelServiceTiers(
          subscription,
          row.model,
          route.upstreamModel,
          route.serviceTiers,
        )
      : route.serviceTiers,
    options.ultrafastEnabled,
  );
  const fastMultiplier = tiers.includes("priority")
    ? getModelRunOptions(row.model).fast?.chatGptUsageMultiplier
    : undefined;
  const availability = options.personalPlanRestricted
    ? ("plan_restricted" as const)
    : subscription.needsReconnect
      ? ("reconnect_required" as const)
      : undefined;

  return {
    id: row.model,
    name: row.displayName,
    shortName: row.shortName,
    provider: subscriptionTypeToV2ModelProvider(subscription.type),
    ...(availability !== undefined ? { availability } : {}),
    ...(narrowedEfforts.length > 0 ? { efforts: [...narrowedEfforts] } : {}),
    ...(defaultEffort !== undefined ? { defaultEffort } : {}),
    ...(tiers.length > 0 ? { tiers } : {}),
    ...(fastMultiplier !== undefined ? { fastMultiplier } : {}),
  };
}

function buildSubscriptionV2Models(
  subscriptions: readonly MemberSubscription[],
  options: SubscriptionProjectionOptions,
): V2ModelItem[] {
  const subscriptionByType = new Map<string, MemberSubscription>(
    subscriptions.map((subscription) => {
      return [subscription.type, subscription] as const;
    }),
  );

  const items: V2ModelItem[] = [];
  for (const row of options.catalog.models) {
    if (row.model === AUTO_SELECTED_MODEL || row.replacedBy !== null) {
      continue;
    }
    for (const route of options.catalog.routes) {
      if (
        !route.enabled ||
        route.model !== row.model ||
        route.subscriptionType === null
      ) {
        continue;
      }
      const subscription = subscriptionByType.get(route.subscriptionType);
      if (
        !subscription ||
        (options.modelAvailabilityEnabled &&
          !subscriptionModelVisible(
            subscription,
            row.model,
            route.upstreamModel,
          ))
      ) {
        continue;
      }
      items.push(buildSubscriptionV2Model(row, route, subscription, options));
    }
  }
  return items;
}

export function listV2Models(identity$: Computed<MemberModelRouteIdentity>) {
  const switchContext$ = createUserFeatureSwitchContext(identity$);
  const member$ = memberModelRouteContext(identity$);

  return command(
    async ({ get, set }, signal: AbortSignal): Promise<V2ModelsResponse> => {
      const params = get(identity$);
      const [catalog, member, preference] = await Promise.all([
        get(modelCatalog$),
        get(member$),
        get(
          userModelPreference({
            orgId: params.orgId,
            userId: params.userId,
          }),
        ),
      ]);
      signal.throwIfAborted();

      const auto: V2ModelItem = {
        id: AUTO_SELECTED_MODEL,
        name: "Okou",
        shortName: catalog.systemDefault.shortName,
        provider: "built-in",
      };
      const { updatedAt, ...memberPreference } = preference;
      const preferencePayload = {
        ...memberPreference,
        ...(updatedAt !== null ? { updatedAt } : {}),
      };

      if (member.subscriptions.length === 0) {
        return {
          preference: preferencePayload,
          models: [auto],
        };
      }

      const [capabilities, switchContext] = await Promise.all([
        set(loadOrgPlanCapabilities$, params.orgId),
        get(switchContext$),
      ]);
      signal.throwIfAborted();

      const subscriptionModels = buildSubscriptionV2Models(
        member.subscriptions,
        {
          catalog,
          personalPlanRestricted: capabilities?.status !== "active",
          modelAvailabilityEnabled: isFeatureEnabled(
            FeatureSwitchKey.SubscriptionModelAvailability,
            switchContext,
          ),
          ultrafastEnabled: isFeatureEnabled(
            FeatureSwitchKey.CodexSubscriptionUltrafast,
            switchContext,
          ),
        },
      );

      return {
        preference: preferencePayload,
        models: [auto, ...subscriptionModels],
      };
    },
  );
}
