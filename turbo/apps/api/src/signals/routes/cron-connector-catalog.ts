import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { pruneConnectorCatalog$ } from "../services/connector-catalog-retention.service";
import { syncConnectorCatalog$ } from "../services/connector-catalog-sync.service";
import { cronBoundedRoute, cronRoute } from "./cron-auth";

export const cronConnectorCatalogRoutes: readonly RouteEntry[] = [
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
