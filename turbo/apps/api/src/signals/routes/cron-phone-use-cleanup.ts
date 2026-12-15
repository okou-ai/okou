import { cronPhoneUseCleanupContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { cleanupPhoneUseOperations$ } from "../services/phone-use-retention.service";
import { cronRoute } from "./cron-auth";

export const cronPhoneUseCleanupRoutes: readonly RouteEntry[] = [
  {
    route: cronPhoneUseCleanupContract.cleanup,
    handler: cronRoute(cleanupPhoneUseOperations$, (cleaned) => {
      return { cleaned };
    }),
  },
];
