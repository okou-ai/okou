import { cronRenewGoogleWorkspaceEventSubscriptionsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { renewGoogleWorkspaceEventSubscriptions$ } from "../services/google-meet-automation-event.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronRenewGoogleWorkspaceEventSubscriptionsRoutes: readonly RouteEntry[] =
  [
    {
      route: cronRenewGoogleWorkspaceEventSubscriptionsContract.renew,
      handler: cronSuccessRoute(
        renewGoogleWorkspaceEventSubscriptions$,
        ({ renewed, repaired, failed }) => {
          return { renewed, repaired, failed };
        },
      ),
    },
  ];
