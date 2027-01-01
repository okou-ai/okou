import {
  isBuiltInModelProviderType,
  isPersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";
import {
  modelSettingsSchema,
  type ModelSettings,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  AUTO_SELECTED_MODEL,
  autoRunBillingProvider,
  autoRunPricingLongContextMinTotalInputTokens,
  isAutoRunPreset,
  isAutoSelectedModel,
  AUTO_RUN_PROVIDER,
} from "@okouai/core/auto-run-model";
import { modelRoutes } from "@okouai/db/schema/model-route";
import { runModelCatalog } from "@okouai/db/schema/run-model-catalog";
import { command, computed } from "ccstate";
import { asc, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { array, unknown as zUnknown } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";

/** `usage_pricing.kind` of model token usage (the addon's `MODEL_USAGE_KIND`). */
const MODEL_USAGE_PRICING_KIND = "model";

type CatalogModel = Readonly<{
  model: string;
  displayName: string;
  shortName: string;
  replacedBy: string | null;
  /** Restricted (free) plans may run the model on Built-in routes. */
  builtInOnRestrictedPlans: boolean;
}>;

export type CatalogRoute = Readonly<{
  model: string;
  providerType: string;
  concreteProviderType: string;
  subscriptionType: string | null;
  upstreamModel: string;
  enabled: boolean;
  priority: number;
  serviceTiers: readonly string[];
  defaultServiceTier: string | null;
  efforts: readonly string[];
  defaultEffort: string | null;
  /**
   * `usage_pricing` key that bills usage on this route (Built-in only; NULL on
   * personal subscription routes, which are not platform-billed).
   */
  pricingKind: string | null;
  pricingProvider: string | null;
  /**
   * Inclusive total-input boundary at which usage on this Built-in route bills
   * the `.long_context` categories (`long_context_min_total_input_tokens`).
   * NULL: the route bills a single tier. Always NULL off Built-in routes.
   */
  longContextMinTotalInputTokens: number | null;
}>;

export type ModelCatalog<Model extends CatalogModel = CatalogModel> = Readonly<{
  models: readonly Model[];
  routes: readonly CatalogRoute[];
  systemDefault: Model;
  /** The system default's model ID; it always has a runnable Built-in route. */
  systemDefaultModel: string;
  /** Operator-owned Auto preset; catalog metadata never selects vendors. */
  autoUpstreamModel: string;
  byModel: ReadonlyMap<string, Model>;
  /** Keep disabled previews addressable for admission, but out of client discovery. */
  hiddenModels: ReadonlySet<string>;
}>;

/** Preferences and new threads expose the same defaults. Keep the stored
 * settings intact so a route can be enabled again without losing its effort. */
export function visibleModelSettings(
  catalog: ModelCatalog,
  settings: ModelSettings = {},
): ModelSettings {
  const visible = modelSettingsSchema.parse(settings);
  for (const hidden of catalog.hiddenModels) {
    delete visible[hidden];
  }
  return visible;
}

/** Project an Auto preset without mutating the shared catalog. */
export function modelCatalogWithAutoPreset(
  catalog: ModelCatalog,
  openrouterPreset: string | null | undefined,
): ModelCatalog {
  return {
    ...catalog,
    autoUpstreamModel: openrouterPreset ?? catalog.autoUpstreamModel,
    routes: catalog.routes.map((route) => {
      return route.model === AUTO_SELECTED_MODEL &&
        route.providerType === "built-in" &&
        route.concreteProviderType === "openrouter-codex"
        ? {
            ...route,
            upstreamModel: openrouterPreset ?? route.upstreamModel,
            pricingProvider: openrouterPreset ?? route.upstreamModel,
          }
        : route;
    }),
  };
}

export type CatalogModelResolution =
  | Readonly<{
      kind: "active";
      model: string;
      resolvedModel: string;
      chain: readonly string[];
    }>
  | Readonly<{
      kind: "replaced";
      model: string;
      resolvedModel: string;
      chain: readonly string[];
    }>
  | Readonly<{ kind: "unknown"; model: string }>;

/** A broken catalog is an operator error and must never fall back silently. */
export class ModelCatalogInvariantError extends Error {
  constructor(message: string) {
    super(`Invalid model catalog: ${message}`);
    this.name = "ModelCatalogInvariantError";
  }
}

/**
 * Follow `replaced_by` to the final active model. The schema only admits
 * active direct targets, but lineage chains are allowed; a cycle or dangling
 * target is still re-checked here because silently picking a model is worse
 * than failing the request.
 */
function followReplacementChain(
  byModel: ReadonlyMap<string, CatalogModel>,
  row: CatalogModel,
): readonly string[] {
  const chain = [row.model];
  let current = row;
  while (current.replacedBy !== null) {
    const next = byModel.get(current.replacedBy);
    if (!next) {
      throw new ModelCatalogInvariantError(
        `${current.model} is replaced by missing model ${current.replacedBy}`,
      );
    }
    if (chain.includes(next.model)) {
      throw new ModelCatalogInvariantError(
        `replacement cycle ${[...chain, next.model].join(" -> ")}`,
      );
    }
    chain.push(next.model);
    current = next;
  }
  return chain;
}

function validateModelCatalog<Model extends CatalogModel>(
  models: readonly Model[],
  routes: readonly CatalogRoute[],
): ModelCatalog<Model> {
  const systemDefault = models.find((model) => {
    return model.model === AUTO_SELECTED_MODEL;
  });
  if (!systemDefault || systemDefault.replacedBy !== null) {
    throw new ModelCatalogInvariantError(
      "canonical Auto catalog row is missing or retired",
    );
  }
  // Retained execution consumers still need the physical legacy row/route.
  // Migration 1364 has rebound selected replacement lineage to canonical Auto.
  const currentModels = models.filter((model) => {
    return model.model !== "okou-1.0";
  });
  const currentRoutes = routes.filter((route) => {
    return route.model !== "okou-1.0";
  });
  const autoRoute = currentRoutes.find((route) => {
    return (
      route.model === AUTO_SELECTED_MODEL &&
      route.providerType === "built-in" &&
      route.enabled
    );
  });
  if (!autoRoute || autoRoute.concreteProviderType !== AUTO_RUN_PROVIDER) {
    throw new ModelCatalogInvariantError(
      "canonical Auto route is missing or unsupported",
    );
  }
  const byModel = new Map(
    currentModels.map((row) => {
      return [row.model, row];
    }),
  );
  for (const row of currentModels) {
    followReplacementChain(byModel, row);
  }
  const hiddenModels = new Set<string>();
  for (const route of routes) {
    validateRoutePricingLink(route);
    if (route.providerType !== "grok") {
      continue;
    }
    // A saved choice identifies a model, not a provider. A second route
    // would let a Grok selection move to a different credential source.
    if (
      route.subscriptionType !== "grok" ||
      route.concreteProviderType !== "grok" ||
      route.serviceTiers.length > 0 ||
      route.defaultServiceTier !== null ||
      isAutoSelectedModel(route.model) ||
      byModel.get(route.model)?.replacedBy !== null ||
      routes.some((other) => {
        return other.model === route.model && other !== route;
      })
    ) {
      throw new ModelCatalogInvariantError(
        `Invalid personal Grok route for ${route.model}`,
      );
    }
    if (!route.enabled) {
      hiddenModels.add(route.model);
    }
  }
  return {
    models: currentModels,
    routes: currentRoutes,
    systemDefault,
    systemDefaultModel: systemDefault.model,
    autoUpstreamModel: autoRoute.upstreamModel,
    byModel,
    hiddenModels,
  };
}

/**
 * A Built-in route is billed through its `usage_pricing` link; every other
 * route is not platform-billed and carries none. The schema CHECK states the
 * same rule; it is re-checked here because billing a Built-in run under no or
 * the wrong pricing identity is worse than failing the request.
 */
function validateRoutePricingLink(route: CatalogRoute): void {
  const label = `${route.model} ${route.providerType}/${route.concreteProviderType}`;
  if (isBuiltInModelProviderType(route.providerType)) {
    if (
      route.pricingKind !== MODEL_USAGE_PRICING_KIND ||
      !route.pricingProvider
    ) {
      throw new ModelCatalogInvariantError(
        `Built-in route ${label} has no model pricing link`,
      );
    }
    const threshold = route.longContextMinTotalInputTokens;
    if (
      threshold !== null &&
      (!Number.isSafeInteger(threshold) || threshold <= 0)
    ) {
      throw new ModelCatalogInvariantError(
        `Built-in route ${label} has an invalid long-context threshold`,
      );
    }
    return;
  }
  if (
    route.pricingKind !== null ||
    route.pricingProvider !== null ||
    route.longContextMinTotalInputTokens !== null
  ) {
    throw new ModelCatalogInvariantError(
      `non-Built-in route ${label} must not carry a pricing link`,
    );
  }
}

/**
 * The enabled Built-in route of `model` on the concrete provider a run was
 * assigned, or null when the catalog has no such route. Its pricing link is
 * the `usage_pricing` provider the run's model usage events are reported and
 * billed under.
 */
export function catalogBuiltInRoute(
  catalog: ModelCatalog,
  model: string,
  concreteProviderType: string,
): CatalogRoute | null {
  if (isAutoSelectedModel(model)) {
    return concreteProviderType === AUTO_RUN_PROVIDER
      ? catalogAutoRoute(catalog, model)
      : null;
  }
  return (
    catalogRoutesFor(catalog, model, "built-in").find((candidate) => {
      return candidate.concreteProviderType === concreteProviderType;
    }) ?? null
  );
}

/**
 * Whether an enabled route can be selected. The claim checks installed
 * framework support separately, after binding the member account.
 */
function isCatalogRouteSelectable(
  route: Pick<
    CatalogRoute,
    "enabled" | "providerType" | "concreteProviderType"
  >,
): boolean {
  if (!route.enabled) {
    return false;
  }
  if (isBuiltInModelProviderType(route.providerType)) {
    return route.concreteProviderType === AUTO_RUN_PROVIDER;
  }
  return isPersonalSubscriptionProviderType(route.providerType);
}

/**
 * Resolve a stored selection to its final active model. Unknown models are
 * reported as such; callers decide how to handle them, never by silently
 * substituting the system default.
 */
export function resolveCatalogModel(
  catalog: ModelCatalog,
  model: string,
): CatalogModelResolution {
  if (isAutoSelectedModel(model)) {
    return { kind: "active", model, resolvedModel: model, chain: [model] };
  }
  const row = catalog.byModel.get(model);
  if (!row) {
    return { kind: "unknown", model };
  }
  const chain = followReplacementChain(catalog.byModel, row);
  const resolvedModel = chain[chain.length - 1] ?? model;
  return {
    kind: row.replacedBy === null ? "active" : "replaced",
    model,
    resolvedModel,
    chain,
  };
}

/**
 * The final active model for a stored selection when it is runnable: the
 * catalog resolves it to an active model with a selectable route.
 */
export function resolveCatalogRunModel(
  catalog: ModelCatalog,
  model: string,
): string | null {
  if (isAutoSelectedModel(model)) {
    return model;
  }
  const resolution = resolveCatalogModel(catalog, model);
  if (resolution.kind === "unknown") {
    return null;
  }
  return catalog.routes.some((route) => {
    return (
      route.model === resolution.resolvedModel &&
      isCatalogRouteSelectable(route)
    );
  })
    ? resolution.resolvedModel
    : null;
}

/**
 * Whether the catalog runs the model directly: it is active and has an
 * enabled route. A retired or unknown ID must be resolved before admission.
 */
export function isCatalogModelRunnable(
  catalog: ModelCatalog,
  model: string,
): boolean {
  return resolveCatalogRunModel(catalog, model) === model;
}

/** Platform admission is the single fixed Auto route; null for other models. */
export function catalogAutoRoute(
  catalog: ModelCatalog,
  model: string,
): CatalogRoute | null {
  if (!isAutoSelectedModel(model)) {
    return null;
  }
  const route = catalog.routes.find((candidate) => {
    return (
      candidate.model === AUTO_SELECTED_MODEL &&
      candidate.providerType === "built-in" &&
      candidate.enabled
    );
  });
  if (!route) {
    throw new ModelCatalogInvariantError("canonical Auto route is missing");
  }
  return {
    ...route,
    model,
    upstreamModel: catalog.autoUpstreamModel,
    longContextMinTotalInputTokens:
      autoRunPricingLongContextMinTotalInputTokens(model),
    // Canonical decisions use runtime pricing; retained PR1 captures keep the legacy key.
    pricingProvider: autoRunBillingProvider(model, catalog.autoUpstreamModel),
  };
}

/**
 * Upstream model ID of the model's enabled route for a personal subscription
 * type, or null when the catalog has no such route.
 */
export function catalogSubscriptionUpstreamModel(
  catalog: ModelCatalog,
  model: string,
  subscriptionType: string,
): string | null {
  const [route] = catalogRoutesFor(
    catalog,
    model,
    subscriptionType,
    subscriptionType,
  );
  return route?.upstreamModel ?? null;
}

/** Enabled routes of one model for a selected provider type. */
export function catalogRoutesFor(
  catalog: ModelCatalog,
  model: string,
  providerType: string,
  subscriptionType: string | null = null,
): readonly CatalogRoute[] {
  return catalog.routes.filter((route) => {
    return (
      route.enabled &&
      route.model === model &&
      route.providerType === providerType &&
      route.subscriptionType === subscriptionType
    );
  });
}

/** Whether a model has any enabled built-in route. */
export function catalogHasProviderRoute(
  catalog: ModelCatalog,
  model: string,
): boolean {
  return catalog.routes.some((route) => {
    return (
      route.enabled &&
      route.model === model &&
      route.providerType === "built-in"
    );
  });
}

/** The catalog display name; unknown IDs are shown verbatim. */
export function catalogDisplayName(
  catalog: ModelCatalog,
  model: string,
): string {
  return catalog.byModel.get(model)?.displayName ?? model;
}

/** The catalog short name; unknown IDs are shown verbatim. */
export function catalogShortName(catalog: ModelCatalog, model: string): string {
  return catalog.byModel.get(model)?.shortName ?? model;
}

const HISTORICAL_USAGE_MODEL_PREFIXES = [
  "openai/",
  "anthropic/",
  "google/",
  "deepseek/",
] as const;

function usageIdentifierIndex(
  catalog: ModelCatalog,
): ReadonlyMap<string, ReadonlySet<string>> {
  const byIdentifier = new Map<string, Set<string>>();
  const add = (identifier: string, model: string) => {
    const set = byIdentifier.get(identifier) ?? new Set<string>();
    set.add(model);
    byIdentifier.set(identifier, set);
  };
  for (const route of catalog.routes) {
    add(route.upstreamModel, route.model);
  }
  for (const model of catalog.byModel.keys()) {
    add(model, model);
    // Retired Anthropic routes used dotted minor versions upstream.
    if (model.startsWith("claude-")) {
      add(model.replace(/-(\d+)-(\d+)$/u, "-$1.$2"), model);
    }
  }
  return byIdentifier;
}

/**
 * Resolves a recorded usage ledger provider (model ID, retired model ID,
 * upstream route alias, or Auto preset) to its catalog display name.
 * Never resolves a retired model to its replacement; returns undefined when
 * the identifier is unknown or ambiguous.
 */
export function usageModelDisplayNameResolver(
  catalog: ModelCatalog,
): (rawProvider: string) => string | undefined {
  const index = usageIdentifierIndex(catalog);
  return (rawProvider) => {
    const identifier = rawProvider.trim();
    if (!identifier) {
      return undefined;
    }
    const autoIdentity: boolean =
      isAutoSelectedModel(identifier) || isAutoRunPreset(identifier);
    if (autoIdentity) {
      return catalog.byModel.get(AUTO_SELECTED_MODEL)?.displayName ?? "Okou";
    }
    const direct = catalog.byModel.get(identifier);
    if (direct) {
      return direct.displayName;
    }
    const prefix = HISTORICAL_USAGE_MODEL_PREFIXES.find((value) => {
      return identifier.startsWith(value);
    });
    const historical = prefix ? identifier.slice(prefix.length) : identifier;
    const candidates = new Set([
      ...(index.get(identifier) ?? []),
      ...(index.get(historical) ?? []),
    ]);
    if (candidates.size !== 1) {
      return undefined;
    }
    const [model] = candidates;
    return model !== undefined
      ? catalog.byModel.get(model)?.displayName
      : undefined;
  };
}

export type OrderedModelCatalog = ModelCatalog<
  CatalogModel & { readonly sortOrder: number }
>;

const catalogModelProjection = Object.freeze({
  sortOrder: runModelCatalog.sortOrder,
  model: runModelCatalog.model,
  displayName: runModelCatalog.displayName,
  shortName: runModelCatalog.shortName,
  replacedBy: runModelCatalog.replacedBy,
  builtInOnRestrictedPlans: runModelCatalog.builtInOnRestrictedPlans,
});

const catalogRouteProjection = Object.freeze({
  model: modelRoutes.model,
  providerType: modelRoutes.providerType,
  concreteProviderType: modelRoutes.concreteProviderType,
  subscriptionType: modelRoutes.subscriptionType,
  upstreamModel: modelRoutes.upstreamModel,
  enabled: modelRoutes.enabled,
  priority: modelRoutes.priority,
  serviceTiers: modelRoutes.serviceTiers,
  defaultServiceTier: modelRoutes.defaultServiceTier,
  efforts: modelRoutes.efforts,
  defaultEffort: modelRoutes.defaultEffort,
  pricingKind: modelRoutes.pricingKind,
  pricingProvider: modelRoutes.pricingProvider,
  longContextMinTotalInputTokens: modelRoutes.longContextMinTotalInputTokens,
});

function catalogModelOrderBy() {
  return [asc(runModelCatalog.sortOrder), asc(runModelCatalog.model)] as const;
}

function catalogRouteOrderBy() {
  return [
    asc(modelRoutes.model),
    asc(modelRoutes.providerType),
    sql`${modelRoutes.subscriptionType} asc nulls first`,
    asc(modelRoutes.priority),
  ] as const;
}

const rawDecoder = zodDriverValueDecoder(zUnknown());
const modelRowsSchema = array(contextProjectionSchema(catalogModelProjection));
const routeRowsSchema = array(contextProjectionSchema(catalogRouteProjection));

/** Keep model metadata and its routes in one statement for both selection and claim. */
export function catalogSnapshotFields() {
  const builder = new QueryBuilder();
  const modelRows = builder
    .select({
      payload: contextJsonProjection(catalogModelProjection)
        .mapWith(rawDecoder)
        .as("payload"),
    })
    .from(runModelCatalog)
    .orderBy(...catalogModelOrderBy());
  const routeRows = builder
    .select({
      payload: contextJsonProjection(catalogRouteProjection)
        .mapWith(rawDecoder)
        .as("payload"),
    })
    .from(modelRoutes)
    .orderBy(...catalogRouteOrderBy());
  return {
    models: contextJsonRows(modelRows).mapWith(rawDecoder),
    routes: contextJsonRows(routeRows).mapWith(rawDecoder),
  };
}

export function catalogFromSnapshot(row: {
  readonly models?: unknown;
  readonly routes?: unknown;
}): OrderedModelCatalog {
  return validateModelCatalog(
    modelRowsSchema.parse(row.models),
    routeRowsSchema.parse(row.routes),
  );
}

/** The global model catalog, read at most once per request. */
export const modelCatalog$ = computed(
  async (get): Promise<OrderedModelCatalog> => {
    const [row] = await get(db$)
      .select(catalogSnapshotFields())
      .from(sql`(SELECT 1) AS catalog_snapshot`);
    if (!row) {
      throw new ModelCatalogInvariantError("catalog query returned no row");
    }
    return catalogFromSnapshot(row);
  },
);

/** Capture and pass the returned snapshot. */
export const loadModelCatalog$ = command(
  async ({ get }, signal?: AbortSignal): Promise<OrderedModelCatalog> => {
    const catalog = await get(modelCatalog$);
    signal?.throwIfAborted();
    return catalog;
  },
);
