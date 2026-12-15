import { cronSteerRunTimeBudgetContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { steerRunsNearTimeBudget$ } from "../services/cron-steer-run-time-budget.service";
import { cronRoute } from "./cron-auth";

export const cronSteerRunTimeBudgetRoutes: readonly RouteEntry[] = [
  {
    route: cronSteerRunTimeBudgetContract.steer,
    handler: cronRoute(steerRunsNearTimeBudget$),
  },
];
