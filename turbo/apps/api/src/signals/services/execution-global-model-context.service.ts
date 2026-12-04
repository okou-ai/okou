import { computed, type Computed } from "ccstate";
import { and, asc, eq, inArray, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  AUTO_RUN_PRICING_PROVIDER,
  AUTO_SELECTED_MODEL,
} from "@okouai/core/auto-run-model";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { runModelCatalog } from "@okouai/db/schema/run-model-catalog";
import { modelRoutes } from "@okouai/db/schema/model-route";
import { array, unknown as zUnknown } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { monotonicNow } from "../../lib/time";
import { safeSync } from "../utils";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import { validateModelCatalog } from "./model-catalog.service";
import { usagePricingByKey } from "./built-in-route-pricing";

export type ExecutionSnapshotTimingObserver = (
  dimensions: Readonly<Record<string, number | string>>,
) => void;

function selectAutoPricingProvider(builder: QueryBuilder) {
  return builder
    .select({ provider: modelRoutes.upstreamModel })
    .from(modelRoutes)
    .where(
      and(
        eq(modelRoutes.model, AUTO_SELECTED_MODEL),
        eq(modelRoutes.providerType, "built-in"),
        eq(modelRoutes.enabled, true),
      ),
    );
}

const models = Object.freeze({
  model: runModelCatalog.model,
  displayName: runModelCatalog.displayName,
  replacedBy: runModelCatalog.replacedBy,
  builtInOnRestrictedPlans: runModelCatalog.builtInOnRestrictedPlans,
  piRouteClass: runModelCatalog.piRouteClass,
});

const keys = Object.freeze({
  id: builtInModelKeys.id,
  vendor: builtInModelKeys.vendor,
});
const pricing = Object.freeze({
  kind: usagePricing.kind,
  provider: usagePricing.provider,
  category: usagePricing.category,
});
const routes = Object.freeze({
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

const rawDecoder = zodDriverValueDecoder(zUnknown());
const keyRowsSchema = array(contextProjectionSchema(keys));
const pricingRowsSchema = array(contextProjectionSchema(pricing));
const modelRowsSchema = array(contextProjectionSchema(models));
const routeRowsSchema = array(contextProjectionSchema(routes));

/** Scalar rowsets for the statement that first owns the global model configuration. */
export function globalModelSnapshotFields() {
  const builder = new QueryBuilder();
  const keyRows = builder
    .select({
      payload: contextJsonProjection(keys).mapWith(rawDecoder).as("payload"),
    })
    .from(builtInModelKeys);
  // Auto bills the preset in this snapshot. Legacy Auto keeps its old key.
  const prices = builder
    .select({
      payload: contextJsonProjection(pricing).mapWith(rawDecoder).as("payload"),
    })
    .from(usagePricing)
    .where(
      and(
        eq(usagePricing.kind, "model"),
        or(
          inArray(usagePricing.provider, selectAutoPricingProvider(builder)),
          eq(usagePricing.provider, AUTO_RUN_PRICING_PROVIDER),
        ),
      ),
    );
  const modelRows = builder
    .select({
      payload: contextJsonProjection(models).mapWith(rawDecoder).as("payload"),
    })
    .from(runModelCatalog)
    .orderBy(asc(runModelCatalog.sortOrder), asc(runModelCatalog.model));
  const routeRows = builder
    .select({
      payload: contextJsonProjection(routes).mapWith(rawDecoder).as("payload"),
    })
    .from(modelRoutes)
    .orderBy(
      asc(modelRoutes.model),
      asc(modelRoutes.providerType),
      sql`${modelRoutes.subscriptionType} asc nulls first`,
      asc(modelRoutes.priority),
    );
  return {
    keys: contextJsonRows(keyRows).mapWith(rawDecoder),
    pricing: contextJsonRows(prices).mapWith(rawDecoder),
    models: contextJsonRows(modelRows).mapWith(rawDecoder),
    routes: contextJsonRows(routeRows).mapWith(rawDecoder),
  };
}

// A rematched member snapshot omits the inherited global rowsets.
type GlobalModelRows = {
  readonly [K in keyof ReturnType<typeof globalModelSnapshotFields>]?: unknown;
};

export function createGlobalModelContext(
  globalRaw$: Computed<Promise<GlobalModelRows>>,
  observe?: ExecutionSnapshotTimingObserver,
) {
  const managedModelKeys$ = computed(async (get) => {
    return keyRowsSchema.parse((await get(globalRaw$)).keys);
  });
  const modelPricing$ = computed(async (get) => {
    return usagePricingByKey(
      pricingRowsSchema.parse((await get(globalRaw$)).pricing),
    );
  });
  const catalog$ = computed(async (get) => {
    const row = await get(globalRaw$);
    const startedAt = observe ? monotonicNow() : undefined;
    const catalog = validateModelCatalog(
      modelRowsSchema.parse(row.models),
      routeRowsSchema.parse(row.routes),
    );
    if (observe && startedAt !== undefined) {
      safeSync(() => {
        observe({
          context_model_catalog_decode_validate_ms: monotonicNow() - startedAt,
        });
      });
    }
    return catalog;
  });
  return { managedModelKeys$, modelPricing$, catalog$ };
}
