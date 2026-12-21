import { cronRunEstimatesContract } from "@okouai/api-contracts/contracts/cron";

import { getDatasetName, ingestToAxiom } from "../external/axiom";
import type { RouteEntry } from "../route-entry";
import {
  calibrateRunEstimates$,
  reconcileRunEstimates$,
} from "../services/cron-run-estimates.service";
import { safeSync } from "../utils";
import { cronSuccessRoute } from "./cron-auth";

export const cronRunEstimatesRoutes: readonly RouteEntry[] = [
  {
    route: cronRunEstimatesContract.reconcile,
    handler: cronSuccessRoute(reconcileRunEstimates$),
  },
  {
    route: cronRunEstimatesContract.calibrate,
    handler: cronSuccessRoute(calibrateRunEstimates$, (result) => {
      const { day, groups } = result.dailyComplexity;
      // Each batch is a daily snapshot, not a delta. The request logger owns the flush.
      if (groups.length) {
        safeSync(() => {
          return ingestToAxiom(
            getDatasetName("web-logs"),
            groups.map(({ level, ...stats }) => {
              return {
                type: "run_estimate_complexity_daily",
                source: "api",
                day,
                complexity: level ?? "unlabeled",
                ...stats,
              };
            }),
          );
        });
      }
      return result;
    }),
  },
];
