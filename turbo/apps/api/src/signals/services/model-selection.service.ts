import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import type { ModelProviderCredentialScope } from "@okouai/api-contracts/contracts/model-providers";
import {
  isPersonalSubscriptionProviderType,
  type BuiltInModelProviderType,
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
import type {
  ExecutionMemberIdentity,
  ExecutionMemberPreferences,
} from "./execution-member-metadata.service";
import {
  memberSubscriptionModelRoutesFromCatalog,
  type MemberSubscriptionModelRoute,
} from "./member-subscription-models.service";
import {
  catalogDisplayName,
  catalogSubscriptionUpstreamModel,
  loadModelCatalog$,
  resolveCatalogModel,
  resolveCatalogRunModel,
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
export interface ModelFirstPin {
  readonly modelProviderId: string | null;
  readonly modelProviderType:
    BuiltInModelProviderType | PersonalSubscriptionProviderType;
  readonly modelProviderCredentialScope: ModelProviderCredentialScope;
  readonly selectedModel: string;
}
/** A saved personal choice can retain its owner even after losing its route. */
export function isUnavailablePersonalPin(pin: ModelFirstPin): boolean {
  return (
    pin.modelProviderCredentialScope === "member" &&
    pin.modelProviderId === null
  );
}

/** New thread, member, input and Run selections use the canonical Auto ID. */
function autoSelectionPin(): ModelFirstPin {
  return {
    modelProviderId: null,
    modelProviderType: "built-in",
    modelProviderCredentialScope: "org",
    selectedModel: AUTO_SELECTED_MODEL,
  };
}
function subscriptionPin(entry: MemberSubscriptionModelRoute): ModelFirstPin {
  return {
    modelProviderId: entry.providerId,
    modelProviderType: entry.providerType,
    modelProviderCredentialScope: "member",
    selectedModel: entry.model,
  };
}
function unavailablePersonalPin(
  catalog: ModelCatalog,
  selectedModel: string | null,
): ModelFirstPin | null {
  const requestedModel = selectedModel
    ? catalogModelForSelectedId(catalog, selectedModel)
    : null;
  const resolution = requestedModel
    ? resolveCatalogModel(catalog, requestedModel)
    : null;
  const canonicalModel =
    resolution && resolution.kind !== "unknown"
      ? resolution.resolvedModel
      : null;
  for (const route of catalog.routes) {
    if (
      route.model === canonicalModel &&
      route.providerType === route.subscriptionType &&
      route.concreteProviderType === route.subscriptionType &&
      isPersonalSubscriptionProviderType(route.subscriptionType)
    ) {
      return {
        modelProviderId: null,
        modelProviderType: route.subscriptionType,
        modelProviderCredentialScope: "member",
        selectedModel: route.model,
      };
    }
  }
  return null;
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
/**
 * Resolve personal selections; Auto aliases are handled separately and the
 * legacy capture ID remains unavailable as a public selectable model.
 */
export function resolveRunSelectionModel(
  catalog: ModelCatalog,
  selectedId: string,
): string | null {
  if (isAutoSelectedModel(selectedId)) {
    return null;
  }
  const model = catalogModelForSelectedId(catalog, selectedId);
  return model === null || isAutoSelectedModel(model)
    ? null
    : resolveCatalogRunModel(catalog, model);
}
export function isReplacedModelSelection(
  catalog: ModelCatalog,
  model: string | null,
): boolean {
  return (
    model !== null && resolveCatalogModel(catalog, model).kind === "replaced"
  );
}
export function defaultModelFirstPin(
  facts: ModelRouting,
  preference:
    | Pick<ExecutionMemberPreferences, "selectedModel" | "serviceTier">
    | null
    | undefined,
): ModelFirstPin & { readonly codexServiceTier: CodexServiceTier | null } {
  const model = preference?.selectedModel;
  const selectedModel = model
    ? resolveRunSelectionModel(facts.catalog, model)
    : null;
  const personal = facts.subscriptions.find((entry) => {
    return entry.model === selectedModel;
  });
  if (!personal) {
    // Keep the saved Grok choice so admission can report lost access
    // instead of silently starting a metered Auto run.
    const unavailable = model && unavailablePersonalPin(facts.catalog, model);
    if (unavailable && unavailable.modelProviderType === "grok") {
      return { ...unavailable, codexServiceTier: null };
    }
    return { ...autoSelectionPin(), codexServiceTier: null };
  }
  const codexServiceTier =
    preference?.serviceTier === "priority" &&
    personal.serviceTier === "priority"
      ? "fast"
      : null;
  return { ...subscriptionPin(personal), codexServiceTier };
}

export function resolveModelSelectionPin(
  facts: ModelRouting,
  requestedModel: string | null,
  purpose: "configure" | "capture",
): ModelFirstPin | ReturnType<typeof badRequestMessage> {
  // New intents canonicalize; queued snapshots below retain their captured ID.
  if (
    requestedModel === null ||
    requestedModel === AUTO_SELECTED_MODEL ||
    (purpose === "capture" && isAutoSelectedModel(requestedModel))
  ) {
    return autoSelectionPin();
  }
  const selectedModel = resolveRunSelectionModel(facts.catalog, requestedModel);
  const personal = facts.subscriptions.find((entry) => {
    return entry.model === selectedModel;
  });
  if (
    purpose === "configure" &&
    !personal &&
    selectedModel !== null &&
    catalogSubscriptionUpstreamModel(
      facts.catalog,
      selectedModel,
      "antigravity",
    ) !== null
  ) {
    return badRequestMessage(
      "This model requires a connected personal Google AI subscription.",
    );
  }
  if (personal) {
    return subscriptionPin(personal);
  }
  // Canonical personal metadata preserves ownership even when its route is disabled;
  // classification is not permission to execute that route, so the pick rejects it.
  const unavailable =
    purpose === "capture"
      ? unavailablePersonalPin(facts.catalog, requestedModel)
      : null;
  return (
    unavailable ??
    badRequestMessage(
      "Select Okou or a model from your connected personal subscription",
    )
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
  const subscriptionType = pin.modelProviderType;
  const label = isPersonalSubscriptionProviderType(subscriptionType)
    ? SUBSCRIPTION_LABELS[subscriptionType]
    : undefined;
  if (
    label === undefined ||
    !isUnavailablePersonalPin(pin) ||
    !isReplacedModelSelection(catalog, selectedId) ||
    resolveCatalogRunModel(catalog, pin.selectedModel) === null
  ) {
    return null;
  }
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
export function resolveQueuedModelSelectionPinFromSnapshot(params: {
  readonly catalog: ModelCatalog;
  readonly selectedModel: string;
  readonly subscriptionModels: readonly MemberSubscriptionModelRoute[];
  /**
   * The member's logical provider types. A provider is removed with its last
   * account row, so a type here means an account of it exists, including a
   * retained disconnected one, as at capture.
   */
  readonly memberProviderTypes: ReadonlySet<string>;
}): ModelFirstPin | ReturnType<typeof badRequestMessage> {
  // A captured decision is immutable metadata, not a new selection request.
  if (isAutoSelectedModel(params.selectedModel)) {
    return { ...autoSelectionPin(), selectedModel: params.selectedModel };
  }
  const selectedModel = resolveRunSelectionModel(
    params.catalog,
    params.selectedModel,
  );
  const personal = params.subscriptionModels.find((entry) => {
    return entry.model === selectedModel;
  });
  if (personal) {
    return subscriptionPin(personal);
  }
  // Queued inputs can lose route authority after capture. Preserve canonical
  // ownership across disabling and replacement; never settle them against Auto.
  const unavailable = unavailablePersonalPin(
    params.catalog,
    params.selectedModel,
  );
  if (!unavailable) {
    return badRequestMessage(
      "Select Okou or a model from your connected personal subscription",
    );
  }
  // A replaced input of a member without any account of the successor's
  // subscription names the subscription; a retained disconnected account
  // keeps the reconnect error, as at capture.
  const subscriptionRequired = replacementSubscriptionRequired(
    params.catalog,
    params.selectedModel,
    unavailable,
  );
  return subscriptionRequired &&
    !params.memberProviderTypes.has(subscriptionRequired.subscriptionType)
    ? subscriptionRequired.response
    : unavailable;
}
