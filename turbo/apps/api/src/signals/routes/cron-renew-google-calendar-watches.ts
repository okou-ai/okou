import { cronRenewGoogleCalendarWatchesContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { renewGoogleCalendarWatches$ } from "../services/google-calendar-automation-event.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronRenewGoogleCalendarWatchesRoutes: readonly RouteEntry[] = [
  {
    route: cronRenewGoogleCalendarWatchesContract.renew,
    handler: cronSuccessRoute(
      renewGoogleCalendarWatches$,
      ({ renewed, failed }) => {
        return { renewed, failed };
      },
    ),
  },
];
