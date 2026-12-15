import { cronConnectorCatalogContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { syncConnectorCatalog$ } from "../services/connector-catalog-sync.service";
import { cronRoute } from "./cron-auth";

export const cronConnectorCatalogRoutes: readonly RouteEntry[] = [
  {
    route: cronConnectorCatalogContract.sync,
    handler: cronRoute(syncConnectorCatalog$, ({ outcome, failureCode }) => {
      return { outcome, failureCode };
    }),
  },
];
