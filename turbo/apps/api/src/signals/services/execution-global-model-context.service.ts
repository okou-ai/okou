import { computed, type Computed } from "ccstate";
import { and, eq, inArray, or } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  AUTO_RUN_PRICING_PROVIDER,
  AUTO_SELECTED_MODEL,
  PROACTIVE_RUN_UPSTREAM_MODEL,
} from "@okouai/core/auto-run-model";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { modelRoutes } from "@okouai/db/schema/model-route";
import { array, unknown as zUnknown } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";

import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import {
  catalogFromSnapshot,
  catalogSnapshotFields,
} from "./model-catalog.service";
import { usagePricingByKey } from "./built-in-route-pricing";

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

const keys = Object.freeze({
  id: builtInModelKeys.id,
  vendor: builtInModelKeys.vendor,
});
const pricing = Object.freeze({
  kind: usagePricing.kind,
  provider: usagePricing.provider,
  category: usagePricing.category,
});

const rawDecoder = zodDriverValueDecoder(zUnknown());
const keyRowsSchema = array(contextProjectionSchema(keys));
const pricingRowsSchema = array(contextProjectionSchema(pricing));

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
          eq(usagePricing.provider, PROACTIVE_RUN_UPSTREAM_MODEL),
        ),
      ),
    );
  return {
    keys: contextJsonRows(keyRows).mapWith(rawDecoder),
    pricing: contextJsonRows(prices).mapWith(rawDecoder),
    ...catalogSnapshotFields(),
  };
}

// A rematched member snapshot omits the inherited global rowsets.
type GlobalModelRows = {
  readonly [K in keyof ReturnType<typeof globalModelSnapshotFields>]?: unknown;
};

export function createGlobalModelContext(
  globalRaw$: Computed<Promise<GlobalModelRows>>,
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
    return catalogFromSnapshot(await get(globalRaw$));
  });
  return { managedModelKeys$, modelPricing$, catalog$ };
}
