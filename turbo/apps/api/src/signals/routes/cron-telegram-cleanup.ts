import { cronTelegramCleanupContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { cleanupTelegramMessages$ } from "../services/cron-telegram-cleanup.service";
import { cronRoute } from "./cron-auth";

export const cronTelegramCleanupRoutes: readonly RouteEntry[] = [
  {
    route: cronTelegramCleanupContract.cleanup,
    handler: cronRoute(cleanupTelegramMessages$, (deleted) => {
      return { deleted };
    }),
  },
];
