import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";
import { bodyResultOf } from "../context/request";
import { promoteConnectorCatalog$ } from "../services/connector-catalog-promotion.service";
import { conflict } from "../../lib/error";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { pruneConnectorCatalog$ } from "../services/connector-catalog-retention.service";
import { syncConnectorCatalog$ } from "../services/connector-catalog-sync.service";
import {
  cronBoundedRoute,
  cronRoute,
  cronUnauthorized,
  hasValidCronSecret$,
} from "./cron-auth";

const promote$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const body = await get(bodyResultOf(cronConnectorCatalogContract.promote));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const changed = await set(promoteConnectorCatalog$, body.data, signal);
  return changed
    ? { status: 200 as const, body: { success: true as const } }
    : conflict("Catalog promotion prerequisites were not met");
});

export const cronConnectorCatalogRoutes: readonly RouteEntry[] = [
  { route: cronConnectorCatalogContract.promote, handler: promote$ },
  {
    route: cronConnectorCatalogContract.prune,
    handler: cronBoundedRoute(pruneConnectorCatalog$),
  },
  {
    route: cronConnectorCatalogContract.sync,
    handler: cronRoute(syncConnectorCatalog$, ({ outcome, failureCode }) => {
      return { outcome, failureCode };
    }),
  },
];
