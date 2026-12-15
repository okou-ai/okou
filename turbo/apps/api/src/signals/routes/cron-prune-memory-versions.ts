import { cronPruneMemoryVersionsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { retireMemoryVersions$ } from "../services/memory-version-retention.service";
import { cronRoute } from "./cron-auth";

export const cronPruneMemoryVersionsRoutes: readonly RouteEntry[] = [
  {
    route: cronPruneMemoryVersionsContract.prune,
    handler: cronRoute(retireMemoryVersions$, (retired) => {
      return { retired };
    }),
  },
];
