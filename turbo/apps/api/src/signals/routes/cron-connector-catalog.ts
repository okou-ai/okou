import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";
import { bodyResultOf } from "../context/request";
import { transitionConnectorCatalog$ } from "../services/connector-catalog-transition.service";
import { conflict } from "../../lib/error";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { pruneConnectorCatalog$ } from "../services/connector-catalog-retention.service";
import { syncConnectorCatalog$ } from "../services/connector-catalog-sync.service";
import { cronBoundedRoute, cronRoute, cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const transition$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const body = await get(bodyResultOf(cronConnectorCatalogContract.transition));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const changed = await set(transitionConnectorCatalog$, body.data, signal);
  return changed
    ? { status: 200 as const, body: { success: true as const } }
    : conflict("Catalog or account prerequisites changed");
});

export const cronConnectorCatalogRoutes: readonly RouteEntry[] = [
  { route: cronConnectorCatalogContract.transition, handler: transition$ },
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
