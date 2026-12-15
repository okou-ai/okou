import { cronRunEstimatesContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import {
  calibrateRunEstimates$,
  reconcileRunEstimates$,
} from "../services/cron-run-estimates.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const reconcileRunEstimatesRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }
    const result = await set(reconcileRunEstimates$, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { success: true as const, ...result },
    };
  },
);

const calibrateRunEstimatesRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }
    const result = await set(calibrateRunEstimates$, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { success: true as const, ...result },
    };
  },
);

export const cronRunEstimatesRoutes: readonly RouteEntry[] = [
  {
    route: cronRunEstimatesContract.reconcile,
    handler: reconcileRunEstimatesRoute$,
  },
  {
    route: cronRunEstimatesContract.calibrate,
    handler: calibrateRunEstimatesRoute$,
  },
];
