import { cronConnectorOauthStateCleanupContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { cleanupConnectorOauthStates$ } from "../services/cron-connector-oauth-state-cleanup.service";
import { cronRoute } from "./cron-auth";

export const cronConnectorOauthStateCleanupRoutes: readonly RouteEntry[] = [
  {
    route: cronConnectorOauthStateCleanupContract.cleanup,
    handler: cronRoute(cleanupConnectorOauthStates$, (deleted) => {
      return { deleted };
    }),
  },
];
