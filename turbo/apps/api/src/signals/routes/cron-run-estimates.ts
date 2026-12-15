import { cronRunEstimatesContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import {
  calibrateRunEstimates$,
  reconcileRunEstimates$,
} from "../services/cron-run-estimates.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronRunEstimatesRoutes: readonly RouteEntry[] = [
  {
    route: cronRunEstimatesContract.reconcile,
    handler: cronSuccessRoute(reconcileRunEstimates$),
  },
  {
    route: cronRunEstimatesContract.calibrate,
    handler: cronSuccessRoute(calibrateRunEstimates$),
  },
];
