import { cronCompactUsageEventsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { compactUsageEvents$ } from "../services/cron-compact-usage-events.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronCompactUsageEventsRoutes: readonly RouteEntry[] = [
  {
    route: cronCompactUsageEventsContract.compact,
    handler: cronSuccessRoute(compactUsageEvents$),
  },
];
