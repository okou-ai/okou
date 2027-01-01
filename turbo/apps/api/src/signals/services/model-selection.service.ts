import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import {
  isPersonalSubscriptionProviderType,
  type PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";
import { formatReplacementSubscriptionRequiredMessage } from "@okouai/api-contracts/contracts/errors";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";
import { badRequestMessage } from "../../lib/error";
import { db$ } from "../external/db";
import { memberModelRouteContextFromAccounts } from "./effective-model-route.service";
import type { ExecutionMemberIdentity } from "./execution-member-metadata.service";
import {
  memberSubscriptionModelRoutesFromCatalog,
  type MemberSubscriptionModelRoute,
} from "./member-subscription-models.service";
import {
  catalogDisplayName,
  catalogSubscriptionUpstreamModel,
  loadModelCatalog$,
  resolveCatalogModel,
  isCatalogModelRunnable,
  type ModelCatalog,
} from "./model-catalog.service";
import {
  catalogModelForSelectedId,
  isCatalogCodexServiceTierSupported,
} from "./model-route-capabilities.service";
export interface ModelRouting {
  readonly catalog: ModelCatalog;
  readonly subscriptions: readonly MemberSubscriptionModelRoute[];
}

/** Only the logical provider is known here. A claim binds the active account. */
export type ModelFirstPin =
  | {
      readonly kind: "auto";
      readonly modelProviderType: "built-in";
      readonly selectedModel: string;
    }
  | {
      readonly kind: "personal";
      readonly modelProviderType: PersonalSubscriptionProviderType;
      readonly selectedModel: string;
      readonly providerId: string;
      readonly serviceTier: string | null;
    }
  | {
      readonly kind: "unavailable";
      readonly modelProviderType: PersonalSubscriptionProviderType;
      readonly selectedModel: string;
      readonly reason: "disabled" | "account";
    };

function autoSelectionPin(selectedModel: string = AUTO_SELECTED_MODEL) {
  return {
    kind: "auto",
    modelProviderType: "built-in",
    selectedModel,
  } as const;
}

/** Direct sends already have these routes in their member snapshot. */
export const loadModelRouting$ = command(
  async (
    { get, set },
    owner: ExecutionMemberIdentity & { readonly model?: string | null },
    signal: AbortSignal,
  ): Promise<ModelRouting> => {
    if (owner.model === null || owner.model === AUTO_SELECTED_MODEL) {
      return {
        catalog: await set(loadModelCatalog$, signal),
        subscriptions: [],
      };
    }
    const [catalog, accounts] = await Promise.all([
      set(loadModelCatalog$, signal),
      get(db$)
        .select({
          type: modelProviderAccounts.type,
          providerId: modelProviderAccounts.modelProviderId,
          isActive: modelProviderAccounts.isActive,
          needsReconnect: modelProviderAccounts.needsReconnect,
        })
        .from(modelProviderAccounts)
        .where(
          and(
            eq(modelProviderAccounts.orgId, owner.orgId),
            eq(modelProviderAccounts.userId, owner.userId),
            isNull(modelProviderAccounts.disconnectedAt),
          ),
        ),
    ]);
    signal.throwIfAborted();
    return {
      catalog,
      subscriptions: memberSubscriptionModelRoutesFromCatalog(
        catalog,
        memberModelRouteContextFromAccounts(accounts),
      ),
    };
  },
);

function canonicalPersonalModel(
  catalog: ModelCatalog,
  selectedId: string,
): string | null {
  const model = catalogModelForSelectedId(catalog, selectedId);
  if (!model || isAutoSelectedModel(model)) {
    return null;
  }
  const resolution = resolveCatalogModel(catalog, model);
  return resolution.kind === "unknown" ? null : resolution.resolvedModel;
}

export function resolveRunSelectionModel(
  catalog: ModelCatalog,
  selectedId: string,
): string | null {
  const model = canonicalPersonalModel(catalog, selectedId);
  return model && isCatalogModelRunnable(catalog, model) ? model : null;
}

export function isReplacedModelSelection(
  catalog: ModelCatalog,
  model: string | null,
): boolean {
  return (
    model !== null && resolveCatalogModel(catalog, model).kind === "replaced"
  );
}

function subscriptionPin(
  personal: MemberSubscriptionModelRoute,
  inherited: boolean,
): ModelFirstPin {
  if (
    inherited &&
    personal.providerType === "grok" &&
    personal.needsReconnect
  ) {
    return {
      kind: "unavailable",
      modelProviderType: personal.providerType,
      selectedModel: personal.model,
      reason: "account",
    };
  }
  return {
    kind: "personal",
    selectedModel: personal.model,
    modelProviderType: personal.providerType,
    providerId: personal.providerId,
    serviceTier: personal.serviceTier,
  };
}

/** Disabled personal routes still identify their owner, but cannot authorize a run. */
export function resolveModelSelectionPin(
  facts: ModelRouting,
  requestedModel: string | null,
  purpose: "configure" | "capture" | "queued" | "default",
): ModelFirstPin | ReturnType<typeof badRequestMessage> {
  if (
    requestedModel === null ||
    requestedModel === AUTO_SELECTED_MODEL ||
    (purpose !== "configure" && isAutoSelectedModel(requestedModel))
  ) {
    // An already captured Auto alias is immutable.
    return autoSelectionPin(
      purpose === "queued" && requestedModel !== null
        ? requestedModel
        : AUTO_SELECTED_MODEL,
    );
  }
  const { catalog, subscriptions } = facts;
  const selectedModel = canonicalPersonalModel(catalog, requestedModel);
  const personal = subscriptions.find((entry) => {
    return entry.model === selectedModel;
  });
  if (personal) {
    return subscriptionPin(personal, purpose === "default");
  }
  if (
    purpose === "configure" &&
    selectedModel &&
    catalogSubscriptionUpstreamModel(catalog, selectedModel, "antigravity") !==
      null
  ) {
    return badRequestMessage(
      "This model requires a connected personal Google AI subscription.",
    );
  }
  const owner =
    selectedModel && purpose !== "configure"
      ? catalog.routes.find((route) => {
          return (
            route.model === selectedModel &&
            route.providerType === route.subscriptionType &&
            route.concreteProviderType === route.subscriptionType
          );
        })?.subscriptionType
      : undefined;
  // Preserve legacy defaults. A lost Grok subscription must never
  // switch to metered Auto without an explicit selection.
  if (purpose === "default" && owner !== "grok") {
    return autoSelectionPin();
  }
  if (selectedModel && isPersonalSubscriptionProviderType(owner)) {
    return {
      kind: "unavailable",
      modelProviderType: owner,
      selectedModel,
      reason: isCatalogModelRunnable(catalog, selectedModel)
        ? "account"
        : "disabled",
    };
  }
  return badRequestMessage(
    "Select Okou or a model from your connected personal subscription",
  );
}

export const SUBSCRIPTION_LABELS = {
  "codex-oauth-token": "Codex",
  "claude-code-oauth-token": "Claude",
  antigravity: "Google AI",
  grok: "Grok",
} as const satisfies Record<PersonalSubscriptionProviderType, string>;
/**
 * A replaced selection whose runnable successor is offered only by a personal
 * subscription the member has not connected. A connected account, including one
 * that needs reconnecting, routes the successor and keeps its own errors.
 */
export function replacementSubscriptionRequired(
  catalog: ModelCatalog,
  selectedId: string,
  pin: ModelFirstPin,
): {
  readonly subscriptionType: string;
  readonly response: ReturnType<typeof badRequestMessage>;
} | null {
  if (
    pin.kind !== "unavailable" ||
    pin.reason !== "account" ||
    !isReplacedModelSelection(catalog, selectedId)
  ) {
    return null;
  }
  const subscriptionType = pin.modelProviderType;
  const label = SUBSCRIPTION_LABELS[subscriptionType];
  return {
    subscriptionType,
    response: badRequestMessage(
      formatReplacementSubscriptionRequiredMessage({
        replacedModelLabel: catalogDisplayName(catalog, selectedId),
        successorLabel: catalogDisplayName(catalog, pin.selectedModel),
        subscriptionLabel: label,
      }),
    ),
  };
}
export function unsupportedCodexServiceTier(tier: CodexServiceTier) {
  return badRequestMessage(
    tier === "fast"
      ? "Fast mode is unavailable for this model route"
      : "Ultrafast is unavailable for this model route",
  );
}

export function pinSupportsServiceTier(
  catalog: ModelCatalog,
  pin: ModelFirstPin,
  tier: CodexServiceTier,
): boolean {
  return isCatalogCodexServiceTierSupported(
    catalog,
    pin.selectedModel,
    tier,
    pin.modelProviderType,
  );
}
