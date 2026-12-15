import { cronRenewGmailWatchesContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { renewGmailWatches$ } from "../services/gmail-automation-event.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronRenewGmailWatchesRoutes: readonly RouteEntry[] = [
  {
    route: cronRenewGmailWatchesContract.renew,
    handler: cronSuccessRoute(renewGmailWatches$, ({ renewed, failed }) => {
      return { renewed, failed };
    }),
  },
];
