import { cronRenewGoogleFormsWatchesContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { renewGoogleFormsWatches$ } from "../services/google-forms-automation-event.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronRenewGoogleFormsWatchesRoutes: readonly RouteEntry[] = [
  {
    route: cronRenewGoogleFormsWatchesContract.renew,
    handler: cronSuccessRoute(
      renewGoogleFormsWatches$,
      ({ renewed, failed }) => {
        return { renewed, failed };
      },
    ),
  },
];
