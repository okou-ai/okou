import { cronCleanupXResourceReadsContract } from "@okouai/api-contracts/contracts/cron-cleanup-x-resource-reads";

import type { RouteEntry } from "../route-entry";
import { cleanupXResourceReads$ } from "../services/cron-cleanup-x-resource-reads.service";
import { cronRoute } from "./cron-auth";

export const cronCleanupXResourceReadsRoutes: readonly RouteEntry[] = [
  {
    route: cronCleanupXResourceReadsContract.cleanup,
    handler: cronRoute(cleanupXResourceReads$, (deleted) => {
      return { deleted };
    }),
  },
];
