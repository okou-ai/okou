import { cronProcessUsageEventsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { processStaleUsageEvents$ } from "../services/cron-process-usage-events.service";
import { cronRoute } from "./cron-auth";

export const cronProcessUsageEventsRoutes: readonly RouteEntry[] = [
  {
    route: cronProcessUsageEventsContract.process,
    handler: cronRoute(processStaleUsageEvents$, (processed) => {
      return { success: true as const, processed };
    }),
  },
];
